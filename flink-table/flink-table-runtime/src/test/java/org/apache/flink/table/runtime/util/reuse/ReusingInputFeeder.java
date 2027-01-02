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

import org.apache.flink.core.memory.MemorySegmentFactory;
import org.apache.flink.streaming.api.operators.AbstractStreamOperator;
import org.apache.flink.streaming.api.operators.OneInputStreamOperator;
import org.apache.flink.streaming.runtime.streamrecord.StreamRecord;
import org.apache.flink.table.data.GenericRowData;
import org.apache.flink.table.data.RowData;
import org.apache.flink.table.data.StringData;
import org.apache.flink.table.data.binary.BinaryRowData;
import org.apache.flink.table.data.binary.BinarySegmentUtils;
import org.apache.flink.table.runtime.typeutils.RowDataSerializer;
import org.apache.flink.table.types.logical.LogicalType;
import org.apache.flink.table.types.logical.LogicalTypeRoot;
import org.apache.flink.table.types.logical.RowType;

import java.util.Arrays;

/**
 * Same-key chainable feeder operator ({@code ChainingStrategy.ALWAYS}) that emits incoming rows
 * through reused 2-slot ping-pong {@link BinaryRowData} / {@link GenericRowData} buffers (or freed
 * on-heap {@link MemorySegment}s) and scrubs retired slots with {@code 0xA5}.
 */
public class ReusingInputFeeder extends AbstractStreamOperator<RowData>
        implements OneInputStreamOperator<RowData, RowData> {

    private static final long serialVersionUID = 1L;

    public enum FeederMode {
        PING_PONG_BINARY,
        PING_PONG_GENERIC
    }

    private final RowType rowType;
    private final FeederMode feederMode;
    private final String ownerLabel;

    private transient RowDataSerializer serializer;
    private transient RowData.FieldGetter[] fieldGetters;
    private transient BinaryRowData[] binarySlots;
    private transient byte[][] binarySlotBuffers;
    private transient GenericRowData[] genericSlots;
    private transient byte[][][] genericByteBuffers;
    private transient StreamRecord<RowData> reusableStreamRecord;
    private transient int slotIndex;

    public ReusingInputFeeder(RowType rowType, FeederMode feederMode, String ownerLabel) {
        this.rowType = rowType;
        this.feederMode = feederMode;
        this.ownerLabel = ownerLabel;
    }

    @Override
    public void open() throws Exception {
        super.open();
        this.serializer = new RowDataSerializer(rowType);
        int arity = rowType.getFieldCount();
        this.fieldGetters = new RowData.FieldGetter[arity];
        for (int i = 0; i < arity; i++) {
            fieldGetters[i] = RowData.createFieldGetter(rowType.getTypeAt(i), i);
        }
        this.binarySlots = new BinaryRowData[] {new BinaryRowData(arity), new BinaryRowData(arity)};
        this.binarySlotBuffers = new byte[][] {new byte[64], new byte[64]};
        this.genericSlots =
                new GenericRowData[] {new GenericRowData(arity), new GenericRowData(arity)};
        this.genericByteBuffers = new byte[2][arity][];
        this.reusableStreamRecord = new StreamRecord<>(null);
        this.slotIndex = 0;
    }

    @Override
    public void processElement(StreamRecord<RowData> element) throws Exception {
        RowData in = element.getValue();
        int currentSlot = slotIndex & 1;
        slotIndex++;

        if (feederMode == FeederMode.PING_PONG_BINARY) {
            BinaryRowData bin = serializer.toBinaryRow(in);
            int size = bin.getSizeInBytes();
            byte[] buf = binarySlotBuffers[currentSlot];
            if (buf.length < size) {
                Arrays.fill(buf, RowDataDeepDigest.SCRUB_BYTE);
                buf = new byte[Math.max(size * 2, 64)];
                binarySlotBuffers[currentSlot] = buf;
            } else {
                Arrays.fill(buf, RowDataDeepDigest.SCRUB_BYTE);
            }
            BinarySegmentUtils.copyToBytes(bin.getSegments(), bin.getOffset(), buf, 0, size);
            BinaryRowData slotRow = binarySlots[currentSlot];
            slotRow.pointTo(MemorySegmentFactory.wrap(buf), 0, size);
            emitRecord(element, slotRow);
            GuardedReuseOutput.registerRetiredInput(ownerLabel, slotRow);
        } else {
            GenericRowData slotRow = genericSlots[currentSlot];
            RowDataDeepDigest.scrubInPlace(slotRow, false);
            slotRow.setRowKind(in.getRowKind());
            for (int i = 0; i < rowType.getFieldCount(); i++) {
                Object val = fieldGetters[i].getFieldOrNull(in);
                slotRow.setField(i, adaptReusableField(currentSlot, i, rowType.getTypeAt(i), val));
            }
            emitRecord(element, slotRow);
            GuardedReuseOutput.registerRetiredInput(ownerLabel, slotRow);
        }
    }

    private Object adaptReusableField(int slot, int col, LogicalType type, Object val) {
        if (val == null) {
            return null;
        }
        LogicalTypeRoot root = type.getTypeRoot();
        if (root == LogicalTypeRoot.CHAR || root == LogicalTypeRoot.VARCHAR) {
            byte[] src = ((StringData) val).toBytes();
            byte[] buf = ensureReusableBuffer(slot, col, src.length);
            System.arraycopy(src, 0, buf, 0, src.length);
            return StringData.fromBytes(buf, 0, src.length);
        }
        if (root == LogicalTypeRoot.BINARY || root == LogicalTypeRoot.VARBINARY) {
            byte[] src = (byte[]) val;
            byte[] buf = ensureReusableBuffer(slot, col, src.length);
            System.arraycopy(src, 0, buf, 0, src.length);
            return buf;
        }
        return val;
    }

    private byte[] ensureReusableBuffer(int slot, int col, int length) {
        byte[] existing = genericByteBuffers[slot][col];
        if (existing != null && existing.length == length) {
            Arrays.fill(existing, RowDataDeepDigest.SCRUB_BYTE);
            return existing;
        }
        if (existing != null) {
            Arrays.fill(existing, RowDataDeepDigest.SCRUB_BYTE);
        }
        byte[] created = new byte[length];
        genericByteBuffers[slot][col] = created;
        return created;
    }

    private void emitRecord(StreamRecord<RowData> incoming, RowData outRow) {
        if (incoming.hasTimestamp()) {
            output.collect(reusableStreamRecord.replace(outRow, incoming.getTimestamp()));
        } else {
            reusableStreamRecord.replace(outRow);
            reusableStreamRecord.eraseTimestamp();
            output.collect(reusableStreamRecord);
        }
    }
}
