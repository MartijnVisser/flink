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

import org.apache.flink.api.common.eventtime.WatermarkGenerator;
import org.apache.flink.api.common.typeutils.TypeSerializer;
import org.apache.flink.core.memory.MemorySegment;
import org.apache.flink.runtime.state.CheckpointableKeyedStateBackend;
import org.apache.flink.runtime.state.OperatorStateBackend;
import org.apache.flink.streaming.api.operators.Output;
import org.apache.flink.streaming.api.operators.StreamTaskStateInitializerImpl;
import org.apache.flink.streaming.api.operators.sort.SortingDataInput;
import org.apache.flink.streaming.api.operators.source.SourceOutputWithWatermarks;
import org.apache.flink.streaming.runtime.io.PushingAsyncDataInput;
import org.apache.flink.streaming.runtime.io.RecordProcessorUtils;
import org.apache.flink.streaming.runtime.streamrecord.StreamRecord;
import org.apache.flink.streaming.runtime.tasks.OperatorChain;
import org.apache.flink.streaming.runtime.tasks.OutputWithChainingCheck;
import org.apache.flink.streaming.runtime.tasks.WatermarkGaugeExposingOutput;
import org.apache.flink.table.data.RowData;
import org.apache.flink.table.runtime.functions.table.lookup.CachingLookupFunction;
import org.apache.flink.table.runtime.operators.join.lookup.LookupJoinRunner;
import org.apache.flink.table.runtime.operators.multipleinput.MultipleInputStreamOperatorBase;
import org.apache.flink.table.runtime.util.reuse.GuardedReuseOutput.GuardedBroadcastingOutput;
import org.apache.flink.table.runtime.util.reuse.ObjectReuseViolationException.ViolationType;
import org.apache.flink.util.function.ThrowingConsumer;

import javax.annotation.Nullable;

/**
 * Installs and uninstalls all construction-time and cold-path object-reuse guard hooks across
 * {@code flink-core}, {@code flink-runtime}, and {@code flink-table-runtime}.
 */
public final class ObjectReuseGuard implements AutoCloseable {

    private final ReuseTraceRecorder recorder;

    private ObjectReuseGuard(ReuseTraceRecorder recorder) {
        this.recorder = recorder;
    }

    public static ObjectReuseGuard install(ReuseTraceRecorder recorder, boolean trapFreedSegments) {
        GuardedReuseOutput.clearArena();

        MemorySegment.setFreedAccessListener(
                seg -> {
                    if (!GuardedReuseOutput.markFreedSegmentReported(seg)) {
                        return;
                    }
                    StackTraceElement[] trace = new Throwable().getStackTrace();
                    String culpritKey = GuardedReuseOutput.resolveFreedSegmentCulprit(seg, trace);
                    String location = extractFirstUserFrame(trace);
                    // Record before throwing so callers that swallow exceptions (such as TRY_CAST)
                    // still report KEEP_ROW.
                    recorder.recordSoftViolation(
                            ViolationType.KEEP_ROW,
                            culpritKey,
                            "Read freed MemorySegment after handoff returned at " + location);
                });

        installOperatorChainHook(recorder, trapFreedSegments);
        installSourceWatermarkHook(recorder);
        installSortingDataInputHook(recorder, trapFreedSegments);
        installStateBackendHook(recorder);
        installMultipleInputHook(recorder, trapFreedSegments);
        installLookupHooks(recorder);
        installRecordProcessorHook(recorder, trapFreedSegments);

        return new ObjectReuseGuard(recorder);
    }

    public ReuseTraceRecorder getRecorder() {
        return recorder;
    }

    @Override
    public void close() {
        MemorySegment.setFreedAccessListener(null);
        OperatorChain.setChainingOutputInterceptor(null);
        SourceOutputWithWatermarks.setWatermarkGeneratorInterceptor(null);
        SortingDataInput.setDataOutputInterceptor(null);
        StreamTaskStateInitializerImpl.setStateBackendInterceptor(null);
        MultipleInputStreamOperatorBase.setEdgeOutputInterceptor(null);
        RecordProcessorUtils.setRecordProcessorInterceptor(null);
        CachingLookupFunction.setCacheInterceptor(null);
        LookupJoinRunner.setFetcherCollectorInterceptor(null);
        GuardedReuseOutput.clearArena();
    }

    private static void installOperatorChainHook(
            ReuseTraceRecorder recorder, boolean trapFreedSegments) {
        OperatorChain.setChainingOutputInterceptor(
                new OperatorChain.ChainingOutputInterceptor() {
                    @Override
                    public <T> OutputWithChainingCheck<StreamRecord<T>> wrapChainedOutput(
                            Object targetOperator,
                            int inputId,
                            @Nullable TypeSerializer<T> typeSerializer,
                            boolean objectReuseEnabled,
                            OutputWithChainingCheck<StreamRecord<T>> delegate) {
                        return new GuardedReuseOutput<>(
                                GuardedReuseOutput.describeOperator(targetOperator, inputId),
                                typeSerializer,
                                delegate,
                                recorder,
                                trapFreedSegments);
                    }

                    @Override
                    public <T> WatermarkGaugeExposingOutput<StreamRecord<T>> wrapBroadcastOutput(
                            Object sourceOperator,
                            OutputWithChainingCheck<StreamRecord<T>>[] branches,
                            boolean objectReuseEnabled,
                            WatermarkGaugeExposingOutput<StreamRecord<T>> delegate) {
                        return new GuardedBroadcastingOutput<>(
                                GuardedReuseOutput.describeOperator(sourceOperator, 0),
                                delegate,
                                recorder);
                    }
                });
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void installSourceWatermarkHook(ReuseTraceRecorder recorder) {
        SourceOutputWithWatermarks.setWatermarkGeneratorInterceptor(
                gen ->
                        new WatermarkGenerator() {
                            @Override
                            public void onEvent(
                                    Object event,
                                    long eventTimestamp,
                                    org.apache.flink.api.common.eventtime.WatermarkOutput output) {
                                GuardedReuseOutput.verifyActiveParentFrames(
                                        recorder, "before-WatermarkGenerator.onEvent");
                                long before = RowDataDeepDigest.digestObject(event);
                                gen.onEvent(castUnchecked(event), eventTimestamp, output);
                                long after = RowDataDeepDigest.digestObject(event);
                                if (after != before) {
                                    recorder.recordViolation(
                                            ViolationType.CHANGE_ROW,
                                            "SourceOutputWithWatermarks:"
                                                    + gen.getClass().getSimpleName(),
                                            "WatermarkGenerator.onEvent mutated record in place");
                                }
                            }

                            @Override
                            public void onPeriodicEmit(
                                    org.apache.flink.api.common.eventtime.WatermarkOutput output) {
                                gen.onPeriodicEmit(output);
                            }
                        });
    }

    private static void installSortingDataInputHook(
            ReuseTraceRecorder recorder, boolean trapFreedSegments) {
        SortingDataInput.setDataOutputInterceptor(
                new SortingDataInput.DataOutputInterceptor() {
                    @Override
                    public <T> PushingAsyncDataInput.DataOutput<T> wrapDataOutput(
                            TypeSerializer<T> typeSerializer,
                            boolean objectReuseEnabled,
                            PushingAsyncDataInput.DataOutput<T> delegate) {
                        return wrapSortingDataOutput(
                                typeSerializer, delegate, recorder, trapFreedSegments);
                    }
                });
    }

    private static <T> PushingAsyncDataInput.DataOutput<T> wrapSortingDataOutput(
            TypeSerializer<T> serializer,
            PushingAsyncDataInput.DataOutput<T> delegate,
            ReuseTraceRecorder recorder,
            boolean trapFreedSegments) {
        String key = "SortingDataInput->" + delegate.getClass().getSimpleName();
        OutputWithChainingCheck<StreamRecord<T>> adapter =
                new OutputWithChainingCheck<StreamRecord<T>>() {
                    @Override
                    public boolean collectAndCheckIfChained(StreamRecord<T> record) {
                        try {
                            delegate.emitRecord(record);
                            return true;
                        } catch (RuntimeException e) {
                            throw e;
                        } catch (Exception e) {
                            throw new RuntimeException(e);
                        }
                    }

                    @Override
                    public <X> boolean collectAndCheckIfChained(
                            org.apache.flink.util.OutputTag<X> outputTag, StreamRecord<X> record) {
                        return false;
                    }

                    @Override
                    public void collect(StreamRecord<T> record) {
                        collectAndCheckIfChained(record);
                    }

                    @Override
                    public <X> void collect(
                            org.apache.flink.util.OutputTag<X> outputTag, StreamRecord<X> record) {}

                    @Override
                    public void emitWatermark(
                            org.apache.flink.streaming.api.watermark.Watermark mark) {}

                    @Override
                    public void emitWatermark(
                            org.apache.flink.runtime.event.WatermarkEvent watermark) {}

                    @Override
                    public void emitWatermarkStatus(
                            org.apache.flink.streaming.runtime.watermarkstatus.WatermarkStatus
                                    watermarkStatus) {}

                    @Override
                    public void emitLatencyMarker(
                            org.apache.flink.streaming.runtime.streamrecord.LatencyMarker
                                    latencyMarker) {}

                    @Override
                    public void emitRecordAttributes(
                            org.apache.flink.streaming.runtime.streamrecord.RecordAttributes
                                    recordAttributes) {}

                    @Override
                    public org.apache.flink.metrics.Gauge<Long> getWatermarkGauge() {
                        return () -> Long.MIN_VALUE;
                    }

                    @Override
                    public void close() {}
                };
        GuardedReuseOutput<T> guarded =
                new GuardedReuseOutput<>(key, serializer, adapter, recorder, trapFreedSegments);
        return new PushingAsyncDataInput.DataOutput<T>() {
            @Override
            public void emitRecord(StreamRecord<T> streamRecord) {
                guarded.collect(streamRecord);
            }

            @Override
            public void emitWatermark(org.apache.flink.streaming.api.watermark.Watermark watermark)
                    throws Exception {
                delegate.emitWatermark(watermark);
            }

            @Override
            public void emitWatermarkStatus(
                    org.apache.flink.streaming.runtime.watermarkstatus.WatermarkStatus
                            watermarkStatus)
                    throws Exception {
                delegate.emitWatermarkStatus(watermarkStatus);
            }

            @Override
            public void emitLatencyMarker(
                    org.apache.flink.streaming.runtime.streamrecord.LatencyMarker latencyMarker)
                    throws Exception {
                delegate.emitLatencyMarker(latencyMarker);
            }

            @Override
            public void emitRecordAttributes(
                    org.apache.flink.streaming.runtime.streamrecord.RecordAttributes
                            recordAttributes)
                    throws Exception {
                delegate.emitRecordAttributes(recordAttributes);
            }

            @Override
            public void emitWatermark(org.apache.flink.runtime.event.WatermarkEvent watermark)
                    throws Exception {
                delegate.emitWatermark(watermark);
            }
        };
    }

    private static void installStateBackendHook(ReuseTraceRecorder recorder) {
        StreamTaskStateInitializerImpl.setStateBackendInterceptor(
                new StreamTaskStateInitializerImpl.StateBackendInterceptor() {
                    @Override
                    public CheckpointableKeyedStateBackend<?> wrapKeyedStateBackend(
                            String operatorIdentifierText,
                            @Nullable TypeSerializer<?> keySerializer,
                            CheckpointableKeyedStateBackend<?> backend) {
                        return wrapKeyedWildcard(operatorIdentifierText, backend, recorder);
                    }

                    @Override
                    public OperatorStateBackend wrapOperatorStateBackend(
                            String operatorIdentifierText, OperatorStateBackend backend) {
                        return GuardedStateBackend.wrapOperator(
                                operatorIdentifierText, backend, recorder);
                    }
                });
    }

    private static <K> CheckpointableKeyedStateBackend<K> wrapKeyedWildcard(
            String operatorId,
            CheckpointableKeyedStateBackend<K> backend,
            ReuseTraceRecorder recorder) {
        return GuardedStateBackend.wrapKeyed(operatorId, backend, recorder);
    }

    private static void installMultipleInputHook(
            ReuseTraceRecorder recorder, boolean trapFreedSegments) {
        MultipleInputStreamOperatorBase.setEdgeOutputInterceptor(
                (targetOperator, inputId, typeSerializer, delegate) ->
                        wrapPlainOutput(
                                GuardedReuseOutput.describeOperator(targetOperator, inputId),
                                typeSerializer,
                                delegate,
                                recorder,
                                trapFreedSegments));
    }

    private static Output<StreamRecord<RowData>> wrapPlainOutput(
            String key,
            @Nullable TypeSerializer<RowData> serializer,
            Output<StreamRecord<RowData>> delegate,
            ReuseTraceRecorder recorder,
            boolean trapFreedSegments) {
        OutputWithChainingCheck<StreamRecord<RowData>> adapter =
                new OutputWithChainingCheck<StreamRecord<RowData>>() {
                    @Override
                    public boolean collectAndCheckIfChained(StreamRecord<RowData> record) {
                        delegate.collect(record);
                        return true;
                    }

                    @Override
                    public <X> boolean collectAndCheckIfChained(
                            org.apache.flink.util.OutputTag<X> outputTag, StreamRecord<X> record) {
                        delegate.collect(outputTag, record);
                        return true;
                    }

                    @Override
                    public void collect(StreamRecord<RowData> record) {
                        delegate.collect(record);
                    }

                    @Override
                    public <X> void collect(
                            org.apache.flink.util.OutputTag<X> outputTag, StreamRecord<X> record) {
                        delegate.collect(outputTag, record);
                    }

                    @Override
                    public void emitWatermark(
                            org.apache.flink.streaming.api.watermark.Watermark mark) {
                        delegate.emitWatermark(mark);
                    }

                    @Override
                    public void emitWatermark(
                            org.apache.flink.runtime.event.WatermarkEvent watermark) {
                        delegate.emitWatermark(watermark);
                    }

                    @Override
                    public void emitWatermarkStatus(
                            org.apache.flink.streaming.runtime.watermarkstatus.WatermarkStatus
                                    watermarkStatus) {
                        delegate.emitWatermarkStatus(watermarkStatus);
                    }

                    @Override
                    public void emitLatencyMarker(
                            org.apache.flink.streaming.runtime.streamrecord.LatencyMarker
                                    latencyMarker) {
                        delegate.emitLatencyMarker(latencyMarker);
                    }

                    @Override
                    public void emitRecordAttributes(
                            org.apache.flink.streaming.runtime.streamrecord.RecordAttributes
                                    recordAttributes) {
                        delegate.emitRecordAttributes(recordAttributes);
                    }

                    @Override
                    public org.apache.flink.metrics.Gauge<Long> getWatermarkGauge() {
                        return () -> Long.MIN_VALUE;
                    }

                    @Override
                    public void close() {
                        delegate.close();
                    }
                };
        return new GuardedReuseOutput<>(key, serializer, adapter, recorder, trapFreedSegments);
    }

    private static void installRecordProcessorHook(
            ReuseTraceRecorder recorder, boolean trapFreedSegments) {
        RecordProcessorUtils.setRecordProcessorInterceptor(
                new RecordProcessorUtils.RecordProcessorInterceptor() {
                    @Override
                    public <T> ThrowingConsumer<StreamRecord<T>, Exception> wrapRecordProcessor(
                            Object targetOperator,
                            int inputId,
                            ThrowingConsumer<StreamRecord<T>, Exception> delegate) {
                        return GuardedReuseOutput.wrapRecordProcessor(
                                GuardedReuseOutput.describeOperator(targetOperator, inputId),
                                delegate,
                                recorder,
                                trapFreedSegments);
                    }
                });
    }

    private static void installLookupHooks(ReuseTraceRecorder recorder) {
        CachingLookupFunction.setCacheInterceptor(
                (id, cache) -> new GuardedLookupCache(id, cache, recorder));
        LookupJoinRunner.setFetcherCollectorInterceptor(
                col ->
                        GuardedLookupCache.wrapLookupFetcherCollector(
                                "LookupJoinRunner", col, recorder));
    }

    private static String extractFirstUserFrame(StackTraceElement[] trace) {
        for (StackTraceElement el : trace) {
            String cls = el.getClassName();
            if (cls.startsWith("org.apache.flink.core.memory")
                    || cls.startsWith("org.apache.flink.table.data.binary")
                    || cls.startsWith("org.apache.flink.table.runtime.util.reuse")
                    || cls.startsWith("java.")) {
                continue;
            }
            return cls.substring(cls.lastIndexOf('.') + 1)
                    + "."
                    + el.getMethodName()
                    + ":"
                    + el.getLineNumber();
        }
        return "unknown";
    }

    @SuppressWarnings("unchecked")
    private static <X> X castUnchecked(Object o) {
        return (X) o;
    }
}
