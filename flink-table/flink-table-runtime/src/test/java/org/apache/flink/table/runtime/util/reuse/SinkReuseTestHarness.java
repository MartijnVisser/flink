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

import org.apache.flink.api.connector.sink2.SinkWriter;
import org.apache.flink.core.memory.MemorySegment;
import org.apache.flink.core.memory.MemorySegmentFactory;
import org.apache.flink.table.data.GenericRowData;
import org.apache.flink.table.data.RowData;
import org.apache.flink.table.data.binary.BinaryRowData;
import org.apache.flink.table.data.binary.BinarySegmentUtils;
import org.apache.flink.table.runtime.typeutils.RowDataSerializer;
import org.apache.flink.table.runtime.util.reuse.ObjectReuseViolationException.ViolationType;
import org.apache.flink.table.runtime.util.reuse.ReuseTraceRecorder.GuardMode;
import org.apache.flink.table.runtime.util.reuse.ReuseTraceRecorder.ViolationRecord;
import org.apache.flink.table.types.logical.RowType;

import java.util.Arrays;
import java.util.List;

/**
 * Reusable verification harness for Flink SQL and external connector {@link SinkWriter}
 * implementations when incoming {@link RowData} instances are reused and retired immediately after
 * {@link SinkWriter#write} returns.
 */
public final class SinkReuseTestHarness {

    private SinkReuseTestHarness() {}

    /**
     * Feeds {@code inputRows} into {@code writer} first through a single reused {@link
     * BinaryRowData} backed by an unpooled {@link MemorySegment} that is scrubbed and freed
     * immediately after each {@link SinkWriter#write} call, and then through a single reused {@link
     * GenericRowData}, calling {@link SinkWriter#flush(boolean)} after each pass. Fails if {@code
     * write} mutates the input row in place or {@code flush} reads a retained row after {@code
     * write} returned.
     */
    public static void verifySinkWriter(
            String sinkName,
            RowType rowType,
            List<RowData> inputRows,
            SinkWriter<RowData> writer,
            SinkWriter.Context context)
            throws Exception {
        if (inputRows.size() < 2) {
            throw new IllegalArgumentException(
                    "SinkReuseTestHarness requires at least 2 distinct rows");
        }
        RowDataSerializer serializer = new RowDataSerializer(rowType);
        RowData.FieldGetter[] getters = new RowData.FieldGetter[rowType.getFieldCount()];
        for (int i = 0; i < getters.length; i++) {
            getters[i] = RowData.createFieldGetter(rowType.getTypeAt(i), i);
        }

        ReuseTraceRecorder recorder = new ReuseTraceRecorder(GuardMode.ENFORCE, null);
        try (ObjectReuseGuard ignored = ObjectReuseGuard.install(recorder, true)) {
            BinaryRowData trapRow = new BinaryRowData(rowType.getFieldCount());
            for (RowData row : inputRows) {
                BinaryRowData bin = serializer.toBinaryRow(row);
                int size = bin.getSizeInBytes();
                byte[] bytes =
                        BinarySegmentUtils.copyToBytes(bin.getSegments(), bin.getOffset(), size);
                MemorySegment seg = MemorySegmentFactory.allocateUnpooledSegment(size, sinkName);
                seg.put(0, bytes, 0, size);
                trapRow.pointTo(seg, 0, size);
                long beforeDigest = RowDataDeepDigest.digestObject(trapRow);
                try {
                    writer.write(trapRow, context);
                    long afterDigest = RowDataDeepDigest.digestObject(trapRow);
                    if (afterDigest != beforeDigest) {
                        recorder.recordViolation(
                                ViolationType.CHANGE_ROW,
                                sinkName,
                                "SinkWriter mutated incoming BinaryRowData during write()");
                    }
                } finally {
                    Arrays.fill(seg.getArray(), RowDataDeepDigest.SCRUB_BYTE);
                    seg.free();
                }
            }
            writer.flush(true);

            GenericRowData sharedGeneric = new GenericRowData(rowType.getFieldCount());
            for (RowData row : inputRows) {
                sharedGeneric.setRowKind(row.getRowKind());
                for (int i = 0; i < getters.length; i++) {
                    sharedGeneric.setField(i, getters[i].getFieldOrNull(row));
                }
                long beforeDigest = RowDataDeepDigest.digestObject(sharedGeneric);
                writer.write(sharedGeneric, context);
                long afterDigest = RowDataDeepDigest.digestObject(sharedGeneric);
                if (afterDigest != beforeDigest) {
                    recorder.recordViolation(
                            ViolationType.CHANGE_ROW,
                            sinkName,
                            "SinkWriter mutated incoming GenericRowData during write()");
                }
                RowDataDeepDigest.scrubInPlace(sharedGeneric, false);
            }
            writer.flush(true);

            if (!recorder.getViolations().isEmpty()) {
                ViolationRecord v = recorder.getViolations().get(0);
                throw new ObjectReuseViolationException(
                        v.getViolationType(), v.getOperatorKey(), v.getDetail());
            }
        }
    }
}
