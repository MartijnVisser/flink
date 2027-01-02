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

import org.apache.flink.api.common.typeutils.TypeSerializer;
import org.apache.flink.core.memory.MemorySegment;
import org.apache.flink.core.memory.MemorySegmentFactory;
import org.apache.flink.metrics.Gauge;
import org.apache.flink.streaming.api.graph.StreamConfig;
import org.apache.flink.streaming.api.operators.AbstractStreamOperator;
import org.apache.flink.streaming.api.operators.AbstractStreamOperatorV2;
import org.apache.flink.streaming.api.operators.AbstractUdfStreamOperator;
import org.apache.flink.streaming.api.watermark.Watermark;
import org.apache.flink.streaming.runtime.streamrecord.LatencyMarker;
import org.apache.flink.streaming.runtime.streamrecord.RecordAttributes;
import org.apache.flink.streaming.runtime.streamrecord.StreamRecord;
import org.apache.flink.streaming.runtime.tasks.OutputWithChainingCheck;
import org.apache.flink.streaming.runtime.tasks.WatermarkGaugeExposingOutput;
import org.apache.flink.streaming.runtime.watermarkstatus.WatermarkStatus;
import org.apache.flink.table.data.RowData;
import org.apache.flink.table.data.binary.BinaryRowData;
import org.apache.flink.table.data.binary.BinarySection;
import org.apache.flink.table.data.binary.BinarySegmentUtils;
import org.apache.flink.table.runtime.util.reuse.ObjectReuseViolationException.ViolationType;
import org.apache.flink.table.runtime.util.reuse.ReuseTraceRecorder.GuardMode;
import org.apache.flink.util.OutputTag;
import org.apache.flink.util.function.ThrowingConsumer;

import javax.annotation.Nullable;

import java.lang.reflect.Field;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * {@link OutputWithChainingCheck} wrapper that preserves shared object references across zero-copy
 * operator handoffs while checking pre-call, mid-collect, and post-call input digests (including
 * {@link StreamRecord} timestamps) and optionally trapping late reads via freed on-heap {@link
 * MemorySegment}s.
 */
public final class GuardedReuseOutput<T> implements OutputWithChainingCheck<StreamRecord<T>> {

    /** Active frame on the synchronous call stack. */
    public static final class ActiveFrame {
        private final String operatorKey;
        private final StreamRecord<?> record;
        @Nullable private final Object value;
        private final long valueDigest;
        private final long valueDigestWithoutKind;
        private final boolean hasTimestamp;
        private final long timestamp;
        private final Set<Object> mutableObjects =
                Collections.newSetFromMap(new IdentityHashMap<>());
        private final Set<MemorySegment> segments =
                Collections.newSetFromMap(new IdentityHashMap<>());
        private boolean reportedChange;

        ActiveFrame(String operatorKey, StreamRecord<?> record) {
            this.operatorKey = operatorKey;
            this.record = record;
            this.value = record.getValue();
            this.valueDigest = RowDataDeepDigest.digestObject(value);
            this.valueDigestWithoutKind =
                    value instanceof RowData
                            ? RowDataDeepDigest.digestRowContent((RowData) value, false)
                            : this.valueDigest;
            this.hasTimestamp = record.hasTimestamp();
            this.timestamp = record.hasTimestamp() ? record.getTimestamp() : Long.MIN_VALUE;
            RowDataDeepDigest.collectMutableIdentities(value, mutableObjects, segments);
        }

        public String getOperatorKey() {
            return operatorKey;
        }

        @Nullable
        public Object getValue() {
            return value;
        }

        public Set<Object> getMutableObjects() {
            return mutableObjects;
        }

        public Set<MemorySegment> getSegments() {
            return segments;
        }
    }

    private static final ThreadLocal<Deque<ActiveFrame>> ACTIVE_STACK =
            ThreadLocal.withInitial(ArrayDeque::new);

    private static final Map<Object, String> RETIRED_OBJECTS =
            Collections.synchronizedMap(new IdentityHashMap<>());
    private static final Map<MemorySegment, String> RETIRED_SEGMENTS =
            Collections.synchronizedMap(new IdentityHashMap<>());
    private static final Map<String, String> OPERATOR_KEY_BY_CLASS_NAME = new ConcurrentHashMap<>();
    private static final Map<MemorySegment, String> TRAP_SEGMENT_LAST_LIVE_RECIPIENT =
            Collections.synchronizedMap(new IdentityHashMap<>());
    private static final Set<MemorySegment> REPORTED_FREED_SEGMENTS =
            Collections.synchronizedSet(Collections.newSetFromMap(new IdentityHashMap<>()));

    private final String operatorKey;
    @Nullable private final TypeSerializer<T> serializer;
    private final OutputWithChainingCheck<StreamRecord<T>> delegate;
    private final ReuseTraceRecorder recorder;
    private final boolean trapFreedSegments;
    private final Set<Integer> seenInputIdentities = ConcurrentHashMap.newKeySet();
    private final AtomicLong priorInputRecords = new AtomicLong();
    private volatile Object lastInputInstance;

    public GuardedReuseOutput(
            String operatorKey,
            @Nullable TypeSerializer<T> serializer,
            OutputWithChainingCheck<StreamRecord<T>> delegate,
            ReuseTraceRecorder recorder,
            boolean trapFreedSegments) {
        this.operatorKey = operatorKey;
        this.serializer = serializer != null ? serializer.duplicate() : null;
        this.delegate = delegate;
        this.recorder = recorder;
        this.trapFreedSegments = trapFreedSegments;
    }

    public static String describeOperator(Object operator, int inputId) {
        if (operator == null) {
            return "UnknownOperator#" + inputId;
        }
        String name = operator.getClass().getSimpleName();
        if (name.isEmpty()) {
            String full = operator.getClass().getName();
            name = full.substring(full.lastIndexOf('.') + 1);
        }
        if (operator instanceof AbstractUdfStreamOperator<?, ?>) {
            Object udf = ((AbstractUdfStreamOperator<?, ?>) operator).getUserFunction();
            if (udf != null) {
                String udfName = udf.getClass().getSimpleName();
                if (udfName.isEmpty()) {
                    String fullUdf = udf.getClass().getName();
                    udfName = fullUdf.substring(fullUdf.lastIndexOf('.') + 1);
                }
                name = name + ":" + udfName;
            }
        }
        String execNodeTag = extractExecNodeTag(operator);
        if (execNodeTag != null) {
            name = name + execNodeTag;
        }
        String fullKey = name + "#in" + inputId;
        OPERATOR_KEY_BY_CLASS_NAME.putIfAbsent(operator.getClass().getName(), fullKey);
        return fullKey;
    }

    /**
     * Resolves which operator retained and accessed (or re-emitted) a freed trap {@link
     * MemorySegment}, attributing zero-copy views forwarded through upstream projections to the
     * downstream operator that actually held or accessed them after handoff returned.
     */
    public static String resolveFreedSegmentCulprit(
            MemorySegment seg, StackTraceElement[] stackTrace) {
        ActiveFrame top = ACTIVE_STACK.get().peek();
        if (top != null) {
            return top.getOperatorKey();
        }
        for (StackTraceElement el : stackTrace) {
            String key = OPERATOR_KEY_BY_CLASS_NAME.get(el.getClassName());
            if (key != null) {
                return key;
            }
        }
        for (StackTraceElement el : stackTrace) {
            String cls = el.getClassName();
            int dollar = cls.indexOf('$');
            if (dollar > 0) {
                String key = OPERATOR_KEY_BY_CLASS_NAME.get(cls.substring(0, dollar));
                if (key != null) {
                    return key;
                }
            }
        }
        synchronized (TRAP_SEGMENT_LAST_LIVE_RECIPIENT) {
            String last = TRAP_SEGMENT_LAST_LIVE_RECIPIENT.get(seg);
            if (last != null) {
                return last;
            }
        }
        Object owner = seg.getOwner();
        return owner != null ? String.valueOf(owner) : "FreedMemorySegment";
    }

    public static boolean markFreedSegmentReported(MemorySegment seg) {
        return REPORTED_FREED_SEGMENTS.add(seg);
    }

    private static boolean checkAndTrackIncomingSegments(
            @Nullable Object rawValue, String recipientOperatorKey, ReuseTraceRecorder recorder) {
        if (rawValue == null) {
            return true;
        }
        Set<Object> ignoredObjs = Collections.newSetFromMap(new IdentityHashMap<>());
        Set<MemorySegment> incomingSegs = Collections.newSetFromMap(new IdentityHashMap<>());
        RowDataDeepDigest.collectMutableIdentities(rawValue, ignoredObjs, incomingSegs);
        boolean hasFreed = false;
        for (MemorySegment seg : incomingSegs) {
            if (seg.isFreed()) {
                hasFreed = true;
                if (markFreedSegmentReported(seg)) {
                    String culprit =
                            resolveFreedSegmentCulprit(seg, new Throwable().getStackTrace());
                    recorder.recordViolation(
                            ViolationType.KEEP_ROW,
                            culprit,
                            "Emitted row backed by freed MemorySegment after handoff returned");
                }
            }
        }
        if (hasFreed) {
            return false;
        }
        synchronized (TRAP_SEGMENT_LAST_LIVE_RECIPIENT) {
            for (MemorySegment seg : incomingSegs) {
                if (seg.getOwner() instanceof String) {
                    TRAP_SEGMENT_LAST_LIVE_RECIPIENT.put(seg, recipientOperatorKey);
                }
            }
        }
        return true;
    }

    @Nullable
    private static String extractExecNodeTag(Object operator) {
        StreamConfig cfg = findOperatorConfig(operator);
        if (cfg == null) {
            return null;
        }
        String opName = cfg.getOperatorName();
        if (opName == null) {
            return null;
        }
        int start = opName.indexOf("[ExecNode=");
        if (start < 0) {
            return null;
        }
        int end = opName.indexOf(']', start);
        return end > start ? opName.substring(start, end + 1) : null;
    }

    @Nullable
    private static StreamConfig findOperatorConfig(Object target) {
        if (target instanceof AbstractStreamOperator<?>) {
            return ((AbstractStreamOperator<?>) target).getOperatorConfig();
        }
        if (target instanceof AbstractStreamOperatorV2<?>) {
            return ((AbstractStreamOperatorV2<?>) target).getOperatorConfig();
        }
        // Check enclosing instance (e.g. AbstractInput inner class on MultipleInput operator)
        for (Field f : target.getClass().getDeclaredFields()) {
            if (f.getName().startsWith("this$")) {
                try {
                    f.setAccessible(true);
                    Object outer = f.get(target);
                    if (outer != null && outer != target) {
                        return findOperatorConfig(outer);
                    }
                } catch (Exception ignored) {
                    // ignore
                }
            }
        }
        return null;
    }

    public static <T> ThrowingConsumer<StreamRecord<T>, Exception> wrapRecordProcessor(
            String operatorKey,
            ThrowingConsumer<StreamRecord<T>, Exception> delegate,
            ReuseTraceRecorder recorder,
            boolean trapFreedSegments) {
        Set<Integer> seenIds = ConcurrentHashMap.newKeySet();
        AtomicLong priorRecords = new AtomicLong();
        Object[] lastHolder = new Object[1];
        return record -> {
            if (recorder.getMode() == GuardMode.OFF) {
                delegate.accept(record);
                return;
            }
            Deque<ActiveFrame> stack = ACTIVE_STACK.get();
            ActiveFrame top = stack.peek();
            if (top != null && top.getOperatorKey().equals(operatorKey)) {
                // Already wrapped by OperatorChain's GuardedReuseOutput
                delegate.accept(record);
                return;
            }
            verifyActiveParentFrames(recorder, "record-processor->" + operatorKey);

            T rawValue = record.getValue();
            if (trapFreedSegments
                    && !checkAndTrackIncomingSegments(rawValue, operatorKey, recorder)) {
                return;
            }
            long priorCount = priorRecords.getAndIncrement();
            int idHash = System.identityHashCode(rawValue);
            boolean reusedInstance =
                    rawValue != null && (!seenIds.add(idHash) || rawValue == lastHolder[0]);
            if (!reusedInstance && rawValue instanceof BinarySection) {
                MemorySegment[] segs = ((BinarySection) rawValue).getSegments();
                if (segs != null && segs.length > 0 && segs[0] != null) {
                    reusedInstance = !seenIds.add(System.identityHashCode(segs[0]));
                }
            }
            lastHolder[0] = rawValue;
            recorder.recordExercised(
                    operatorKey, reusedInstance || (trapFreedSegments && priorCount >= 1L));

            StreamRecord<T> deliveredRecord = record;
            MemorySegment trapSegment = null;
            if (trapFreedSegments && rawValue instanceof BinaryRowData) {
                BinaryRowData bin = (BinaryRowData) rawValue;
                int size = bin.getSizeInBytes();
                byte[] copyBytes =
                        BinarySegmentUtils.copyToBytes(bin.getSegments(), bin.getOffset(), size);
                trapSegment = MemorySegmentFactory.allocateUnpooledSegment(size, operatorKey);
                TRAP_SEGMENT_LAST_LIVE_RECIPIENT.put(trapSegment, operatorKey);
                trapSegment.put(0, copyBytes, 0, size);
                BinaryRowData trapRow = new BinaryRowData(bin.getArity());
                trapRow.pointTo(trapSegment, 0, size);
                @SuppressWarnings("unchecked")
                T castRow = (T) trapRow;
                deliveredRecord =
                        record.hasTimestamp()
                                ? new StreamRecord<>(castRow, record.getTimestamp())
                                : new StreamRecord<>(castRow);
            }

            ActiveFrame frame = new ActiveFrame(operatorKey, deliveredRecord);
            stack.push(frame);
            try {
                delegate.accept(deliveredRecord);
                verifyFrameUnchanged(frame, recorder, "post-call");
            } finally {
                stack.pop();
                if (stack.isEmpty()) {
                    ACTIVE_STACK.remove();
                }
                if (trapSegment != null) {
                    RETIRED_SEGMENTS.put(trapSegment, operatorKey);
                    RowDataDeepDigest.scrubInPlace(deliveredRecord.getValue(), true);
                }
            }
        };
    }

    public static Deque<ActiveFrame> currentActiveStack() {
        return ACTIVE_STACK.get();
    }

    public static String currentActiveOperatorKey(String fallback) {
        ActiveFrame top = ACTIVE_STACK.get().peek();
        return top != null ? top.operatorKey : fallback;
    }

    public static void clearArena() {
        ACTIVE_STACK.remove();
        RETIRED_OBJECTS.clear();
        RETIRED_SEGMENTS.clear();
        OPERATOR_KEY_BY_CLASS_NAME.clear();
        TRAP_SEGMENT_LAST_LIVE_RECIPIENT.clear();
        REPORTED_FREED_SEGMENTS.clear();
    }

    /**
     * Re-verifies every active parent frame on the synchronous call stack (called mid-collect and
     * during state/cache probes to catch temporary mutate-and-restore bugs).
     */
    public static void verifyActiveParentFrames(ReuseTraceRecorder recorder, String triggerPoint) {
        Deque<ActiveFrame> stack = ACTIVE_STACK.get();
        for (ActiveFrame frame : stack) {
            verifyFrameUnchanged(frame, recorder, triggerPoint);
        }
    }

    /** Checks whether {@code candidate} aliases any active or retired input object or segment. */
    @Nullable
    public static String findInputOrRetiredAliasing(@Nullable Object candidate) {
        if (candidate == null) {
            return null;
        }
        Set<Object> candidateObjs = Collections.newSetFromMap(new IdentityHashMap<>());
        Set<MemorySegment> candidateSegs = Collections.newSetFromMap(new IdentityHashMap<>());
        RowDataDeepDigest.collectMutableIdentities(candidate, candidateObjs, candidateSegs);

        for (ActiveFrame frame : ACTIVE_STACK.get()) {
            if (frame.value != null && candidateObjs.contains(frame.value)) {
                return "KEEP_ROW: retained active input row reference of " + frame.operatorKey;
            }
            for (Object obj : candidateObjs) {
                if (frame.mutableObjects.contains(obj)) {
                    return "KEEP_FIELD: retained active mutable field ("
                            + obj.getClass().getSimpleName()
                            + ") of "
                            + frame.operatorKey;
                }
            }
            for (MemorySegment seg : candidateSegs) {
                if (frame.segments.contains(seg)) {
                    return "KEEP_FIELD: retained active MemorySegment of " + frame.operatorKey;
                }
            }
        }

        synchronized (RETIRED_OBJECTS) {
            for (Object obj : candidateObjs) {
                String owner = RETIRED_OBJECTS.get(obj);
                if (owner != null) {
                    return "KEEP_FIELD: retained retired object ("
                            + obj.getClass().getSimpleName()
                            + ") from "
                            + owner;
                }
            }
        }
        synchronized (RETIRED_SEGMENTS) {
            for (MemorySegment seg : candidateSegs) {
                String owner = RETIRED_SEGMENTS.get(seg);
                if (owner != null) {
                    return "KEEP_FIELD: retained retired MemorySegment from " + owner;
                }
            }
        }
        return null;
    }

    private static void verifyFrameUnchanged(
            ActiveFrame frame, ReuseTraceRecorder recorder, String phase) {
        if (frame.reportedChange) {
            return;
        }
        boolean tsChanged =
                frame.record.hasTimestamp() != frame.hasTimestamp
                        || (frame.hasTimestamp && frame.record.getTimestamp() != frame.timestamp);
        if (tsChanged) {
            frame.reportedChange = true;
            recorder.recordViolation(
                    ViolationType.CHANGE_ROW,
                    frame.operatorKey,
                    "Mutated incoming StreamRecord timestamp during " + phase);
            return;
        }
        long currentDigest = RowDataDeepDigest.digestObject(frame.value);
        if (currentDigest != frame.valueDigest) {
            frame.reportedChange = true;
            String what = "Mutated incoming row fields";
            if (frame.value instanceof RowData) {
                long withoutKind = RowDataDeepDigest.digestRowContent((RowData) frame.value, false);
                if (withoutKind == frame.valueDigestWithoutKind) {
                    what = "Mutated incoming RowKind";
                }
            }
            recorder.recordViolation(
                    ViolationType.CHANGE_ROW, frame.operatorKey, what + " (" + phase + ")");
        }
    }

    @Override
    public void collect(StreamRecord<T> record) {
        collectAndCheckIfChained(record);
    }

    @Override
    @SuppressWarnings("unchecked")
    public boolean collectAndCheckIfChained(StreamRecord<T> record) {
        if (recorder.getMode() == GuardMode.OFF) {
            return delegate.collectAndCheckIfChained(record);
        }
        verifyActiveParentFrames(recorder, "child-collect->" + operatorKey);

        T rawValue = record.getValue();
        if (trapFreedSegments && !checkAndTrackIncomingSegments(rawValue, operatorKey, recorder)) {
            return true;
        }
        long priorCount = priorInputRecords.getAndIncrement();
        int idHash = System.identityHashCode(rawValue);
        boolean reusedInstance =
                rawValue != null
                        && (!seenInputIdentities.add(idHash) || rawValue == lastInputInstance);
        if (!reusedInstance && rawValue instanceof BinarySection) {
            MemorySegment[] segs = ((BinarySection) rawValue).getSegments();
            if (segs != null && segs.length > 0 && segs[0] != null) {
                reusedInstance = !seenInputIdentities.add(System.identityHashCode(segs[0]));
            }
        }
        lastInputInstance = rawValue;
        recorder.recordExercised(
                operatorKey, reusedInstance || (trapFreedSegments && priorCount >= 1L));

        StreamRecord<T> deliveredRecord = record;
        MemorySegment trapSegment = null;
        if (trapFreedSegments && rawValue instanceof BinaryRowData) {
            BinaryRowData bin = (BinaryRowData) rawValue;
            int size = bin.getSizeInBytes();
            byte[] copyBytes =
                    BinarySegmentUtils.copyToBytes(bin.getSegments(), bin.getOffset(), size);
            trapSegment = MemorySegmentFactory.allocateUnpooledSegment(size, operatorKey);
            TRAP_SEGMENT_LAST_LIVE_RECIPIENT.put(trapSegment, operatorKey);
            trapSegment.put(0, copyBytes, 0, size);
            BinaryRowData trapRow = new BinaryRowData(bin.getArity());
            trapRow.pointTo(trapSegment, 0, size);
            deliveredRecord =
                    record.hasTimestamp()
                            ? new StreamRecord<>((T) trapRow, record.getTimestamp())
                            : new StreamRecord<>((T) trapRow);
        } else if (recorder.getMode() == GuardMode.TRACE_AND_HEAL && serializer != null) {
            T healed = serializer.copy(rawValue);
            deliveredRecord =
                    record.hasTimestamp()
                            ? new StreamRecord<>(healed, record.getTimestamp())
                            : new StreamRecord<>(healed);
        }

        Deque<ActiveFrame> stack = ACTIVE_STACK.get();
        ActiveFrame frame = new ActiveFrame(operatorKey, deliveredRecord);
        stack.push(frame);
        try {
            boolean chained = delegate.collectAndCheckIfChained(deliveredRecord);
            verifyFrameUnchanged(frame, recorder, "post-call");
            return chained;
        } finally {
            stack.pop();
            if (stack.isEmpty()) {
                ACTIVE_STACK.remove();
            }
            if (trapSegment != null) {
                RETIRED_SEGMENTS.put(trapSegment, operatorKey);
                RowDataDeepDigest.scrubInPlace(deliveredRecord.getValue(), true);
            }
        }
    }

    public static void registerRetiredInput(String ownerKey, @Nullable Object retiredValue) {
        if (retiredValue == null) {
            return;
        }
        Set<Object> objs = Collections.newSetFromMap(new IdentityHashMap<>());
        Set<MemorySegment> segs = Collections.newSetFromMap(new IdentityHashMap<>());
        RowDataDeepDigest.collectMutableIdentities(retiredValue, objs, segs);
        synchronized (RETIRED_OBJECTS) {
            for (Object o : objs) {
                RETIRED_OBJECTS.put(o, ownerKey);
            }
        }
        synchronized (RETIRED_SEGMENTS) {
            for (MemorySegment s : segs) {
                RETIRED_SEGMENTS.put(s, ownerKey);
            }
        }
    }

    @Override
    public <X> void collect(OutputTag<X> outputTag, StreamRecord<X> record) {
        collectAndCheckIfChained(outputTag, record);
    }

    @Override
    public <X> boolean collectAndCheckIfChained(OutputTag<X> outputTag, StreamRecord<X> record) {
        verifyActiveParentFrames(recorder, "side-output->" + operatorKey);
        return delegate.collectAndCheckIfChained(outputTag, record);
    }

    @Override
    public void emitWatermark(Watermark mark) {
        delegate.emitWatermark(mark);
    }

    @Override
    public void emitWatermark(org.apache.flink.runtime.event.WatermarkEvent watermark) {
        delegate.emitWatermark(watermark);
    }

    @Override
    public void emitWatermarkStatus(WatermarkStatus watermarkStatus) {
        delegate.emitWatermarkStatus(watermarkStatus);
    }

    @Override
    public void emitLatencyMarker(LatencyMarker latencyMarker) {
        delegate.emitLatencyMarker(latencyMarker);
    }

    @Override
    public void emitRecordAttributes(RecordAttributes recordAttributes) {
        delegate.emitRecordAttributes(recordAttributes);
    }

    @Override
    public Gauge<Long> getWatermarkGauge() {
        return delegate.getWatermarkGauge();
    }

    @Override
    public void close() {
        delegate.close();
    }

    /**
     * Wraps a multi-branch {@code CopyingBroadcastingOutputCollector} so all branches continue to
     * share the same underlying {@code RowData} while sibling mutations are attributed cleanly.
     */
    public static final class GuardedBroadcastingOutput<T>
            implements WatermarkGaugeExposingOutput<StreamRecord<T>> {

        private final String sourceKey;
        private final WatermarkGaugeExposingOutput<StreamRecord<T>> delegate;
        private final ReuseTraceRecorder recorder;

        public GuardedBroadcastingOutput(
                String sourceKey,
                WatermarkGaugeExposingOutput<StreamRecord<T>> delegate,
                ReuseTraceRecorder recorder) {
            this.sourceKey = sourceKey;
            this.delegate = delegate;
            this.recorder = recorder;
        }

        @Override
        public void collect(StreamRecord<T> record) {
            if (recorder.getMode() == GuardMode.OFF) {
                delegate.collect(record);
                return;
            }
            ActiveFrame broadcastFrame = new ActiveFrame(sourceKey + "(broadcast)", record);
            Deque<ActiveFrame> stack = ACTIVE_STACK.get();
            stack.push(broadcastFrame);
            try {
                delegate.collect(record);
                verifyFrameUnchanged(broadcastFrame, recorder, "post-broadcast");
            } finally {
                stack.pop();
            }
        }

        @Override
        public <X> void collect(OutputTag<X> outputTag, StreamRecord<X> record) {
            delegate.collect(outputTag, record);
        }

        @Override
        public void emitWatermark(Watermark mark) {
            delegate.emitWatermark(mark);
        }

        @Override
        public void emitWatermark(org.apache.flink.runtime.event.WatermarkEvent watermark) {
            delegate.emitWatermark(watermark);
        }

        @Override
        public void emitWatermarkStatus(WatermarkStatus watermarkStatus) {
            delegate.emitWatermarkStatus(watermarkStatus);
        }

        @Override
        public void emitLatencyMarker(LatencyMarker latencyMarker) {
            delegate.emitLatencyMarker(latencyMarker);
        }

        @Override
        public void emitRecordAttributes(RecordAttributes recordAttributes) {
            delegate.emitRecordAttributes(recordAttributes);
        }

        @Override
        public Gauge<Long> getWatermarkGauge() {
            return delegate.getWatermarkGauge();
        }

        @Override
        public void close() {
            delegate.close();
        }
    }
}
