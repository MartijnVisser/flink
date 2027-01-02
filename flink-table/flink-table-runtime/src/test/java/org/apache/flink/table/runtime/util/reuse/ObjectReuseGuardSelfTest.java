/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.flink.table.runtime.util.reuse;

import org.apache.flink.api.common.state.MapState;
import org.apache.flink.api.common.state.MapStateDescriptor;
import org.apache.flink.api.common.state.ValueState;
import org.apache.flink.api.common.state.ValueStateDescriptor;
import org.apache.flink.api.common.typeinfo.Types;
import org.apache.flink.api.connector.sink2.SinkWriter;
import org.apache.flink.api.java.functions.KeySelector;
import org.apache.flink.core.memory.MemorySegment;
import org.apache.flink.core.memory.MemorySegmentFactory;
import org.apache.flink.streaming.api.environment.StreamExecutionEnvironment;
import org.apache.flink.streaming.api.functions.KeyedProcessFunction;
import org.apache.flink.streaming.api.operators.AbstractStreamOperator;
import org.apache.flink.streaming.api.operators.KeyedProcessOperator;
import org.apache.flink.streaming.api.operators.OneInputStreamOperator;
import org.apache.flink.streaming.runtime.streamrecord.StreamRecord;
import org.apache.flink.streaming.util.KeyedOneInputStreamOperatorTestHarness;
import org.apache.flink.table.connector.source.lookup.cache.DefaultLookupCache;
import org.apache.flink.table.data.BoxedWrapperRowData;
import org.apache.flink.table.data.GenericRowData;
import org.apache.flink.table.data.RowData;
import org.apache.flink.table.data.StringData;
import org.apache.flink.table.data.binary.BinaryArrayData;
import org.apache.flink.table.data.binary.BinaryRawValueData;
import org.apache.flink.table.data.binary.BinaryRowData;
import org.apache.flink.table.data.writer.BinaryArrayWriter;
import org.apache.flink.table.data.writer.BinaryRowWriter;
import org.apache.flink.table.functions.FunctionContext;
import org.apache.flink.table.functions.LookupFunction;
import org.apache.flink.table.runtime.functions.table.lookup.CachingLookupFunction;
import org.apache.flink.table.runtime.functions.table.lookup.LookupCacheManager;
import org.apache.flink.table.runtime.typeutils.InternalTypeInfo;
import org.apache.flink.table.runtime.util.reuse.ReuseTraceRecorder.GuardMode;
import org.apache.flink.table.types.logical.IntType;
import org.apache.flink.table.types.logical.RowType;
import org.apache.flink.table.types.logical.VarCharType;
import org.apache.flink.types.RowKind;
import org.apache.flink.util.Collector;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Self-tests for {@link ObjectReuseGuard}, {@link GuardedReuseOutput}, {@link GuardedStateBackend},
 * {@link GuardedLookupCache}, and {@link SinkReuseTestHarness}.
 */
class ObjectReuseGuardSelfTest {

    private static final RowType TEST_ROW_TYPE = RowType.of(new IntType(), VarCharType.STRING_TYPE);

    @AfterEach
    void tearDown() {
        LookupCacheManager.getInstance().clear();
        GuardedReuseOutput.clearArena();
    }

    @Test
    void testFreedMemorySegmentHookCatchesSwallowedAndEmptyArrayReads() {
        ReuseTraceRecorder recorder = new ReuseTraceRecorder(GuardMode.ENFORCE, null);
        try (ObjectReuseGuard ignored = ObjectReuseGuard.install(recorder, true)) {
            MemorySegment seg =
                    MemorySegmentFactory.allocateUnpooledSegment(64, "SwallowedReaderOp");
            BinaryArrayData emptyArray = new BinaryArrayData();
            BinaryArrayWriter writer = new BinaryArrayWriter(emptyArray, 0, 4);
            writer.complete();
            MemorySegment arraySeg =
                    MemorySegmentFactory.allocateUnpooledSegment(
                            emptyArray.getSizeInBytes(), "EmptyArrayOp");
            arraySeg.put(0, emptyArray.getSegments()[0].getArray(), 0, emptyArray.getSizeInBytes());
            emptyArray.pointTo(arraySeg, 0, emptyArray.getSizeInBytes());

            seg.free();
            arraySeg.free();

            // 1. Swallowed exception (like TRY_CAST) still records KEEP_ROW via MemorySegment hook
            try {
                seg.getInt(0);
            } catch (Throwable swallowed) {
                // Intentionally swallowed
            }
            // 2. Empty array toIntArray() calls copyToUnsafe(offset, ..., numBytes=0)
            try {
                emptyArray.toIntArray();
            } catch (Throwable swallowed) {
                // Intentionally swallowed
            }

            assertThat(recorder.getViolations())
                    .extracting(ReuseTraceRecorder.ViolationRecord::getOperatorKey)
                    .contains("SwallowedReaderOp", "EmptyArrayOp");
        }
    }

    @Test
    void testOperatorChainHookCatchesMidCollectTemporaryRowKindMutationAndTimestampMutation() {
        ReuseTraceRecorder recorder = new ReuseTraceRecorder(GuardMode.ENFORCE, null);
        try (ObjectReuseGuard ignored = ObjectReuseGuard.install(recorder, false)) {
            StreamExecutionEnvironment env = StreamExecutionEnvironment.getExecutionEnvironment();
            env.setParallelism(1);
            env.getConfig().enableObjectReuse();

            assertThatThrownBy(
                            () -> {
                                env.fromData(1, 2)
                                        .transform(
                                                "producer",
                                                InternalTypeInfo.of(TEST_ROW_TYPE),
                                                new ReusingProducerOperator())
                                        .transform(
                                                "temp-mutator",
                                                InternalTypeInfo.of(TEST_ROW_TYPE),
                                                new MidCollectRowKindMutatorOperator())
                                        .transform(
                                                "noop-consumer",
                                                InternalTypeInfo.of(TEST_ROW_TYPE),
                                                new LegitReusingWrapperOperator())
                                        .sinkTo(
                                                new org.apache.flink.streaming.api.functions.sink.v2
                                                        .DiscardingSink<>());
                                env.execute();
                            })
                    .hasRootCauseInstanceOf(ObjectReuseViolationException.class)
                    .hasRootCauseMessage(
                            "[CHANGE_ROW] MidCollectRowKindMutatorOperator#in1: Mutated incoming RowKind (child-collect->LegitReusingWrapperOperator#in1)");

            StreamExecutionEnvironment tsEnv = StreamExecutionEnvironment.getExecutionEnvironment();
            tsEnv.setParallelism(1);
            tsEnv.getConfig().enableObjectReuse();
            assertThatThrownBy(
                            () -> {
                                tsEnv.fromData(1, 2)
                                        .transform(
                                                "producer",
                                                InternalTypeInfo.of(TEST_ROW_TYPE),
                                                new ReusingProducerOperator())
                                        .transform(
                                                "ts-mutator",
                                                InternalTypeInfo.of(TEST_ROW_TYPE),
                                                new TimestampMutatorOperator())
                                        .sinkTo(
                                                new org.apache.flink.streaming.api.functions.sink.v2
                                                        .DiscardingSink<>());
                                tsEnv.execute();
                            })
                    .hasRootCauseInstanceOf(ObjectReuseViolationException.class)
                    .rootCause()
                    .hasMessageContaining("Mutated incoming StreamRecord timestamp");
        }
    }

    @Test
    void testOperatorChainHookAllowsLegitimateOutputReuseWithoutFalsePositives() throws Exception {
        ReuseTraceRecorder recorder = new ReuseTraceRecorder(GuardMode.ENFORCE, null);
        try (ObjectReuseGuard ignored = ObjectReuseGuard.install(recorder, false)) {
            StreamExecutionEnvironment env = StreamExecutionEnvironment.getExecutionEnvironment();
            env.setParallelism(1);
            env.getConfig().enableObjectReuse();

            env.fromData(1, 2, 3)
                    .transform(
                            "producer",
                            InternalTypeInfo.of(TEST_ROW_TYPE),
                            new ReusingProducerOperator())
                    .transform(
                            "legit-calc",
                            InternalTypeInfo.of(TEST_ROW_TYPE),
                            new LegitReusingWrapperOperator())
                    .sinkTo(
                            new org.apache.flink.streaming.api.functions.sink.v2
                                    .DiscardingSink<>());
            env.execute();

            assertThat(recorder.getViolations()).isEmpty();
            assertThat(
                            recorder.getExerciseByKey()
                                    .get("LegitReusingWrapperOperator#in1")
                                    .getReusedRecordsSeen())
                    .isGreaterThanOrEqualTo(2L);
        }
    }

    @Test
    void testStateBackendHookCatchesUncopiedInputAndPostStoreMutationAndAllowsMapEntrySetValue()
            throws Exception {
        // 1. Post-update RowKind mutation on HeapValueState (DeduplicateFunctionHelper pattern)
        ReuseTraceRecorder recorder1 = new ReuseTraceRecorder(GuardMode.ENFORCE, null);
        try (ObjectReuseGuard ignored = ObjectReuseGuard.install(recorder1, false)) {
            KeyedProcessOperator<Integer, RowData, RowData> op =
                    new KeyedProcessOperator<>(new PostUpdateMutatingKeyedFunction());
            try (KeyedOneInputStreamOperatorTestHarness<Integer, RowData, RowData> harness =
                    new KeyedOneInputStreamOperatorTestHarness<>(
                            op, (KeySelector<RowData, Integer>) r -> r.getInt(0), Types.INT)) {
                harness.open();
                assertThatThrownBy(
                                () -> {
                                    harness.processElement(
                                            GenericRowData.of(1, StringData.fromString("a")), 1L);
                                    harness.processElement(
                                            GenericRowData.of(1, StringData.fromString("b")), 2L);
                                    harness.processElement(
                                            GenericRowData.of(1, StringData.fromString("b")), 3L);
                                })
                        .isInstanceOf(ObjectReuseViolationException.class)
                        .hasMessageContaining("OVERWRITE_AFTER_RETURN");
            }
        }

        // 2. MapState entry.setValue (TimeIntervalJoin pattern) triggers no false positives,
        //    while mutating a shared List inside BinaryRawValueData (FLINK-40735) is caught.
        ReuseTraceRecorder recorder2 = new ReuseTraceRecorder(GuardMode.ENFORCE, null);
        try (ObjectReuseGuard ignored = ObjectReuseGuard.install(recorder2, false)) {
            KeyedProcessOperator<Integer, RowData, RowData> safeMapOp =
                    new KeyedProcessOperator<>(new SafeMapEntrySetValueFunction());
            try (KeyedOneInputStreamOperatorTestHarness<Integer, RowData, RowData> harness =
                    new KeyedOneInputStreamOperatorTestHarness<>(
                            safeMapOp,
                            (KeySelector<RowData, Integer>) r -> r.getInt(0),
                            Types.INT)) {
                harness.open();
                harness.processElement(GenericRowData.of(1, StringData.fromString("a")), 1L);
                harness.processElement(GenericRowData.of(1, StringData.fromString("b")), 2L);
            }
            assertThat(recorder2.getViolations()).isEmpty();

            KeyedProcessOperator<Integer, RowData, RowData> rawListOp =
                    new KeyedProcessOperator<>(new RawAccumulatorSharingFunction());
            try (KeyedOneInputStreamOperatorTestHarness<Integer, RowData, RowData> harness =
                    new KeyedOneInputStreamOperatorTestHarness<>(
                            rawListOp,
                            (KeySelector<RowData, Integer>) r -> r.getInt(0),
                            Types.INT)) {
                harness.open();
                assertThatThrownBy(
                                () -> {
                                    harness.processElement(
                                            GenericRowData.of(1, StringData.fromString("a")), 1L);
                                    harness.processElement(
                                            GenericRowData.of(1, StringData.fromString("b")), 2L);
                                    harness.snapshot(1L, 10L);
                                })
                        .hasRootCauseInstanceOf(ObjectReuseViolationException.class)
                        .rootCause()
                        .hasMessageContaining("OVERWRITE_AFTER_RETURN");
            }
        }
    }

    @Test
    void testLookupCacheHookCatchesInPlaceCachedValueMutationAndSiblingAliasing() throws Exception {
        ReuseTraceRecorder recorder = new ReuseTraceRecorder(GuardMode.ENFORCE, null);
        try (ObjectReuseGuard ignored = ObjectReuseGuard.install(recorder, false)) {
            DefaultLookupCache rawCache =
                    DefaultLookupCache.newBuilder()
                            .maximumSize(100)
                            .expireAfterWrite(Duration.ofMinutes(10))
                            .build();
            CachingLookupFunction cachingFn =
                    new CachingLookupFunction(rawCache, new StaticTestLookupFunction());
            cachingFn.open(new FunctionContext(null));
            try {
                Collection<RowData> first = cachingFn.lookup(GenericRowData.of(1));
                GenericRowData cachedRow = (GenericRowData) first.iterator().next();
                // Simulate downstream Calc mutating the uncopied cached row in place
                cachedRow.setField(1, StringData.fromString("corrupted"));

                assertThatThrownBy(() -> cachingFn.lookup(GenericRowData.of(1)))
                        .isInstanceOf(ObjectReuseViolationException.class)
                        .hasMessageContaining("OVERWRITE_AFTER_RETURN");
            } finally {
                try {
                    cachingFn.close();
                } catch (ObjectReuseViolationException expectedOnClose) {
                    // Already verified
                }
            }
        }
    }

    @Test
    void testSinkReuseTestHarnessCatchesBufferingSinkAndPassesCopyingSink() throws Exception {
        List<RowData> rows =
                Arrays.asList(
                        GenericRowData.of(1, StringData.fromString("alpha")),
                        GenericRowData.of(2, StringData.fromString("bravo")));

        // Buffering sink without serializer.copy() fails deterministically
        SinkWriter<RowData> unsafeBufferingWriter =
                new SinkWriter<RowData>() {
                    private final List<RowData> buffer = new ArrayList<>();

                    @Override
                    public void write(RowData element, Context context) {
                        buffer.add(element);
                    }

                    @Override
                    public void flush(boolean endOfInput) {
                        for (RowData r : buffer) {
                            r.getString(1).toBytes();
                        }
                    }

                    @Override
                    public void close() {}
                };

        assertThatThrownBy(
                        () ->
                                SinkReuseTestHarness.verifySinkWriter(
                                        "UnsafeBufferingSink",
                                        TEST_ROW_TYPE,
                                        rows,
                                        unsafeBufferingWriter,
                                        null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("segment has been freed");

        org.apache.flink.table.runtime.typeutils.RowDataSerializer copySer =
                new org.apache.flink.table.runtime.typeutils.RowDataSerializer(TEST_ROW_TYPE);
        List<BinaryRowData> copiedOut = new ArrayList<>();
        SinkWriter<RowData> safeCopyingWriter =
                new SinkWriter<RowData>() {
                    private final List<BinaryRowData> buffer = new ArrayList<>();

                    @Override
                    public void write(RowData element, Context context) {
                        buffer.add(copySer.toBinaryRow(element).copy());
                    }

                    @Override
                    public void flush(boolean endOfInput) {
                        copiedOut.addAll(buffer);
                        buffer.clear();
                    }

                    @Override
                    public void close() {}
                };
        SinkReuseTestHarness.verifySinkWriter(
                "SafeCopyingSink", TEST_ROW_TYPE, rows, safeCopyingWriter, null);
        assertThat(copiedOut).hasSize(4);
    }

    // -------------------------------------------------------------------------
    // Helper test operators and functions
    // -------------------------------------------------------------------------

    private static final class ReusingProducerOperator extends AbstractStreamOperator<RowData>
            implements OneInputStreamOperator<Integer, RowData> {
        private static final long serialVersionUID = 1L;
        private transient BinaryRowData reuseRow;
        private transient BinaryRowWriter writer;
        private transient StreamRecord<RowData> reuseRecord;

        ReusingProducerOperator() {}

        @Override
        public void open() throws Exception {
            super.open();
            reuseRow = new BinaryRowData(2);
            writer = new BinaryRowWriter(reuseRow);
            reuseRecord = new StreamRecord<>(null);
        }

        @Override
        public void processElement(StreamRecord<Integer> element) {
            writer.reset();
            writer.writeInt(0, element.getValue());
            writer.writeString(1, StringData.fromString("v" + element.getValue()));
            writer.complete();
            output.collect(reuseRecord.replace(reuseRow, 100L + element.getValue()));
        }
    }

    private static final class MidCollectRowKindMutatorOperator
            extends AbstractStreamOperator<RowData>
            implements OneInputStreamOperator<RowData, RowData> {
        private static final long serialVersionUID = 1L;

        MidCollectRowKindMutatorOperator() {}

        @Override
        public void processElement(StreamRecord<RowData> element) {
            RowData in = element.getValue();
            RowKind orig = in.getRowKind();
            in.setRowKind(RowKind.DELETE);
            try {
                output.collect(element);
            } finally {
                in.setRowKind(orig);
            }
        }
    }

    private static final class TimestampMutatorOperator extends AbstractStreamOperator<RowData>
            implements OneInputStreamOperator<RowData, RowData> {
        private static final long serialVersionUID = 1L;

        @Override
        public void processElement(StreamRecord<RowData> element) {
            element.setTimestamp(element.getTimestamp() + 999L);
            output.collect(element);
        }
    }

    private static final class LegitReusingWrapperOperator extends AbstractStreamOperator<RowData>
            implements OneInputStreamOperator<RowData, RowData> {
        private static final long serialVersionUID = 1L;
        private transient BoxedWrapperRowData outRow;
        private transient StreamRecord<RowData> outRecord;

        LegitReusingWrapperOperator() {}

        @Override
        public void open() throws Exception {
            super.open();
            outRow = new BoxedWrapperRowData(2);
            outRecord = new StreamRecord<>(null);
        }

        @Override
        public void processElement(StreamRecord<RowData> element) {
            RowData in = element.getValue();
            outRow.setRowKind(in.getRowKind());
            outRow.setInt(0, in.getInt(0) * 10);
            outRow.setNonPrimitiveValue(1, StringData.fromString(in.getString(1).toString()));
            output.collect(outRecord.replace(outRow));
        }
    }

    private static final class PostUpdateMutatingKeyedFunction
            extends KeyedProcessFunction<Integer, RowData, RowData> {
        private static final long serialVersionUID = 1L;
        private transient ValueState<RowData> state;

        @Override
        public void open(org.apache.flink.api.common.functions.OpenContext openContext) {
            state =
                    getRuntimeContext()
                            .getState(
                                    new ValueStateDescriptor<>(
                                            "lastRow", InternalTypeInfo.of(TEST_ROW_TYPE)));
        }

        @Override
        public void processElement(RowData value, Context ctx, Collector<RowData> out)
                throws IOException {
            RowData copy = GenericRowData.of(value.getInt(0), StringData.fromString("copy"));
            RowData prev = state.value();
            state.update(copy);
            if (prev != null) {
                // Bug pattern from DeduplicateFunctionHelper.processLastRowOnProcTime:62,80
                copy.setRowKind(RowKind.UPDATE_AFTER);
            }
            out.collect(copy);
        }
    }

    private static final class SafeMapEntrySetValueFunction
            extends KeyedProcessFunction<Integer, RowData, RowData> {
        private static final long serialVersionUID = 1L;
        private transient MapState<Long, List<String>> mapState;

        @Override
        public void open(org.apache.flink.api.common.functions.OpenContext openContext) {
            mapState =
                    getRuntimeContext()
                            .getMapState(
                                    new MapStateDescriptor<>(
                                            "tsMap", Types.LONG, Types.LIST(Types.STRING)));
        }

        @Override
        public void processElement(RowData value, Context ctx, Collector<RowData> out)
                throws Exception {
            if (mapState.isEmpty()) {
                mapState.put(1L, new ArrayList<>(Collections.singletonList("first")));
            } else {
                Iterator<Map.Entry<Long, List<String>>> it = mapState.entries().iterator();
                while (it.hasNext()) {
                    Map.Entry<Long, List<String>> entry = it.next();
                    List<String> list = entry.getValue();
                    list.add("second");
                    entry.setValue(list);
                }
            }
        }
    }

    private static final class StaticTestLookupFunction extends LookupFunction {
        private static final long serialVersionUID = 1L;

        @Override
        public Collection<RowData> lookup(RowData keyRow) {
            return Collections.singletonList(
                    GenericRowData.of(keyRow.getInt(0), StringData.fromString("val")));
        }
    }

    private static final class RawAccumulatorSharingFunction
            extends KeyedProcessFunction<Integer, RowData, RowData> {
        private static final long serialVersionUID = 1L;
        private transient MapState<Integer, GenericRowData> accMap;
        private final List<String> sharedList = new ArrayList<>();

        @Override
        public void open(org.apache.flink.api.common.functions.OpenContext openContext) {
            accMap =
                    getRuntimeContext()
                            .getMapState(
                                    new MapStateDescriptor<>(
                                            "accMap",
                                            Types.INT,
                                            org.apache.flink.api.common.typeinfo.TypeInformation.of(
                                                    GenericRowData.class)));
        }

        @Override
        public void processElement(RowData value, Context ctx, Collector<RowData> out)
                throws Exception {
            sharedList.add(value.getString(1).toString());
            GenericRowData acc = GenericRowData.of(BinaryRawValueData.fromObject(sharedList));
            accMap.put(sharedList.size(), acc);
        }
    }
}
