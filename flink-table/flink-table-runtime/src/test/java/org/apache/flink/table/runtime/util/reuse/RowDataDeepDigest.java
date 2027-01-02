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

import org.apache.flink.core.memory.MemorySegment;
import org.apache.flink.table.data.ArrayData;
import org.apache.flink.table.data.DecimalData;
import org.apache.flink.table.data.GenericArrayData;
import org.apache.flink.table.data.GenericMapData;
import org.apache.flink.table.data.GenericRowData;
import org.apache.flink.table.data.MapData;
import org.apache.flink.table.data.RowData;
import org.apache.flink.table.data.StringData;
import org.apache.flink.table.data.TimestampData;
import org.apache.flink.table.data.binary.BinaryArrayData;
import org.apache.flink.table.data.binary.BinaryMapData;
import org.apache.flink.table.data.binary.BinaryRawValueData;
import org.apache.flink.table.data.binary.BinaryRowData;
import org.apache.flink.table.data.binary.BinarySection;
import org.apache.flink.table.data.binary.BinaryStringData;
import org.apache.flink.table.data.binary.LazyBinaryFormat;
import org.apache.flink.table.data.binary.NestedRowData;
import org.apache.flink.table.data.utils.JoinedRowData;
import org.apache.flink.table.data.utils.ProjectedRowData;
import org.apache.flink.table.runtime.dataview.StateDataView;
import org.apache.flink.types.bitmap.RoaringBitmapData;
import org.apache.flink.types.variant.BinaryVariant;

import javax.annotation.Nullable;

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Deep structural fingerprinting, live-identity graph extraction, and in-place scrubbing for {@link
 * RowData} and state values without triggering {@link LazyBinaryFormat#ensureMaterialized}.
 */
public final class RowDataDeepDigest {

    public static final byte SCRUB_BYTE = (byte) 0xA5;
    private static final long FNV_OFFSET = 0xcbf29ce484222325L;
    private static final long FNV_PRIME = 0x100000001b3L;

    private RowDataDeepDigest() {}

    public static long digestObject(@Nullable Object value) {
        Set<Object> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        return digestInternal(value, true, visited, 0);
    }

    public static long digestRowContent(@Nullable RowData row, boolean includeRowKind) {
        Set<Object> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        return digestInternal(row, includeRowKind, visited, 0);
    }

    private static long digestInternal(
            @Nullable Object value, boolean includeRowKind, Set<Object> visited, int depth) {
        if (value == null) {
            return 0x9e3779b97f4a7c15L;
        }
        if (depth > 12) {
            return value.getClass().getName().hashCode();
        }
        if (value instanceof Boolean) {
            return mixBoolean(FNV_OFFSET, (Boolean) value);
        }
        if (value instanceof Number) {
            if (value instanceof Double) {
                return mixLong(FNV_OFFSET, Double.doubleToRawLongBits((Double) value));
            }
            if (value instanceof Float) {
                return mixLong(FNV_OFFSET, Float.floatToRawIntBits((Float) value));
            }
            return mixLong(FNV_OFFSET, ((Number) value).longValue());
        }
        if (value instanceof CharSequence || value instanceof Enum<?>) {
            return mixBytes(FNV_OFFSET, value.toString().getBytes(StandardCharsets.UTF_8));
        }
        if (value instanceof DecimalData) {
            return mixBytes(
                    FNV_OFFSET,
                    ((DecimalData) value)
                            .toBigDecimal()
                            .toString()
                            .getBytes(StandardCharsets.UTF_8));
        }
        if (value instanceof TimestampData) {
            TimestampData ts = (TimestampData) value;
            return mixLong(mixLong(FNV_OFFSET, ts.getMillisecond()), ts.getNanoOfMillisecond());
        }
        if (value instanceof byte[]) {
            return mixBytes(FNV_OFFSET, (byte[]) value);
        }
        if (value.getClass().isArray()) {
            if (!visited.add(value)) {
                return 0x517cc1b727220a95L;
            }
            long h = FNV_OFFSET;
            int len = Array.getLength(value);
            h = mixLong(h, len);
            for (int i = 0; i < len; i++) {
                h = mixLong(h, digestInternal(Array.get(value, i), true, visited, depth + 1));
            }
            return h;
        }
        if (value instanceof StateDataView<?>) {
            // StateDataView is a stateless proxy over KeyedStateBackend (already guarded directly)
            return 0x57a7eda7a71e0001L;
        }
        if (value instanceof BinaryVariant) {
            BinaryVariant variant = (BinaryVariant) value;
            long h = mixBytes(FNV_OFFSET, variant.getValue());
            return mixBytes(h, variant.getMetadata());
        }
        if (value instanceof RoaringBitmapData) {
            return mixBytes(FNV_OFFSET, ((RoaringBitmapData) value).toBytes());
        }
        if (value instanceof BinaryStringData) {
            BinaryStringData bsd = (BinaryStringData) value;
            BinarySection section = bsd.getBinarySection();
            if (section != null && section.getSegments() != null) {
                return digestSegments(
                        section.getSegments(), section.getOffset(), section.getSizeInBytes());
            }
            String javaObj = bsd.getJavaObject();
            return javaObj == null
                    ? 0L
                    : mixBytes(FNV_OFFSET, javaObj.getBytes(StandardCharsets.UTF_8));
        }
        if (value instanceof StringData) {
            return mixBytes(FNV_OFFSET, ((StringData) value).toBytes());
        }
        if (value instanceof BinaryRawValueData<?>) {
            BinaryRawValueData<?> raw = (BinaryRawValueData<?>) value;
            Object javaObj = raw.getJavaObject();
            if (javaObj != null) {
                return digestInternal(javaObj, true, visited, depth + 1);
            }
            BinarySection section = raw.getBinarySection();
            if (section != null && section.getSegments() != null) {
                return digestSegments(
                        section.getSegments(), section.getOffset(), section.getSizeInBytes());
            }
            return 0L;
        }
        if (value instanceof BinaryRowData) {
            BinaryRowData bin = (BinaryRowData) value;
            if (hasFreedSegment(bin)) {
                return mixLong(FNV_OFFSET, -1L);
            }
            long h =
                    digestSegments(
                            bin.getSegments(),
                            bin.getOffset() + (includeRowKind ? 0 : 1),
                            bin.getSizeInBytes() - (includeRowKind ? 0 : 1));
            return includeRowKind ? mixLong(h, bin.getRowKind().toByteValue()) : h;
        }
        if (value instanceof NestedRowData) {
            NestedRowData nested = (NestedRowData) value;
            if (hasFreedSegment(nested)) {
                return mixLong(FNV_OFFSET, -1L);
            }
            long h =
                    digestSegments(
                            nested.getSegments(),
                            nested.getOffset() + (includeRowKind ? 0 : 1),
                            nested.getSizeInBytes() - (includeRowKind ? 0 : 1));
            return includeRowKind ? mixLong(h, nested.getRowKind().toByteValue()) : h;
        }
        if (value instanceof BinarySection) {
            BinarySection sec = (BinarySection) value;
            if (hasFreedSegment(sec)) {
                return mixLong(FNV_OFFSET, -1L);
            }
            return digestSegments(sec.getSegments(), sec.getOffset(), sec.getSizeInBytes());
        }
        if (!visited.add(value)) {
            return 0x517cc1b727220a95L;
        }
        if (value instanceof RowData) {
            RowData row = (RowData) value;
            if (row instanceof JoinedRowData) {
                RowData row1 = (RowData) readFieldValue(JoinedRowData.class, "row1", row);
                RowData row2 = (RowData) readFieldValue(JoinedRowData.class, "row2", row);
                long h = FNV_OFFSET;
                if (includeRowKind) {
                    h = mixLong(h, row.getRowKind().toByteValue());
                }
                h = mixLong(h, digestInternal(row1, false, visited, depth + 1));
                return mixLong(h, digestInternal(row2, false, visited, depth + 1));
            }
            try {
                long h = FNV_OFFSET;
                if (includeRowKind) {
                    h = mixLong(h, row.getRowKind().toByteValue());
                }
                h = mixLong(h, row.getArity());
                for (int i = 0; i < row.getArity(); i++) {
                    Object field = extractRowFieldSafe(row, i);
                    h = mixLong(h, digestInternal(field, true, visited, depth + 1));
                }
                return h;
            } catch (IllegalStateException freedEx) {
                return mixLong(FNV_OFFSET, -1L);
            }
        }
        if (value instanceof ArrayData) {
            ArrayData arr = (ArrayData) value;
            long h = mixLong(FNV_OFFSET, arr.size());
            if (arr instanceof GenericArrayData) {
                GenericArrayData ga = (GenericArrayData) arr;
                if (ga.isPrimitiveArray()) {
                    return mixLong(
                            h,
                            digestInternal(
                                    readFieldValue(GenericArrayData.class, "array", ga),
                                    true,
                                    visited,
                                    depth + 1));
                }
                Object[] elems = ga.toObjectArray();
                for (Object elem : elems) {
                    h = mixLong(h, digestInternal(elem, true, visited, depth + 1));
                }
                return h;
            }
            return h;
        }
        if (value instanceof MapData) {
            MapData map = (MapData) value;
            long h = mixLong(FNV_OFFSET, map.size());
            h = mixLong(h, digestInternal(map.keyArray(), true, visited, depth + 1));
            h = mixLong(h, digestInternal(map.valueArray(), true, visited, depth + 1));
            return h;
        }
        if (value instanceof Collection<?>) {
            long h = FNV_OFFSET;
            for (Object elem : (Collection<?>) value) {
                h = mixLong(h, digestInternal(elem, true, visited, depth + 1));
            }
            return h;
        }
        if (value instanceof Map<?, ?>) {
            // Order-independent entry xor-sum for HashMap stability
            long sum = 0L;
            for (Map.Entry<?, ?> entry : ((Map<?, ?>) value).entrySet()) {
                long eh =
                        mixLong(
                                digestInternal(entry.getKey(), true, visited, depth + 1),
                                digestInternal(entry.getValue(), true, visited, depth + 1));
                sum += eh;
            }
            return mixLong(FNV_OFFSET, sum);
        }
        return digestReflectiveObject(value, visited, depth + 1);
    }

    private static long digestReflectiveObject(Object obj, Set<Object> visited, int depth) {
        Class<?> cls = obj.getClass();
        if (cls.getName().startsWith("java.")) {
            return mixLong(FNV_OFFSET, obj.hashCode());
        }
        long h = mixBytes(FNV_OFFSET, cls.getName().getBytes(StandardCharsets.UTF_8));
        Class<?> cur = cls;
        while (cur != null && cur != Object.class) {
            for (Field field : cur.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers())) {
                    continue;
                }
                try {
                    field.setAccessible(true);
                    Object fieldVal = field.get(obj);
                    h = mixLong(h, digestInternal(fieldVal, true, visited, depth));
                } catch (Exception ignored) {
                    // Skip inaccessible JDK internals
                }
            }
            cur = cur.getSuperclass();
        }
        return h;
    }

    @Nullable
    public static Object extractRowFieldSafe(RowData row, int pos) {
        if (row instanceof BinarySection && hasFreedSegment((BinarySection) row)) {
            return null;
        }
        if (row instanceof GenericRowData) {
            return ((GenericRowData) row).getField(pos);
        }
        if (row instanceof JoinedRowData) {
            RowData row1 = (RowData) readFieldValue(JoinedRowData.class, "row1", row);
            RowData row2 = (RowData) readFieldValue(JoinedRowData.class, "row2", row);
            if (row1 != null && pos < row1.getArity()) {
                return extractRowFieldSafe(row1, pos);
            }
            if (row1 != null && row2 != null) {
                return extractRowFieldSafe(row2, pos - row1.getArity());
            }
            return null;
        }
        if (row instanceof ProjectedRowData) {
            RowData backing = (RowData) readFieldValue(ProjectedRowData.class, "row", row);
            int[] mapping = (int[]) readFieldValue(ProjectedRowData.class, "indexMapping", row);
            if (backing != null && mapping != null && mapping[pos] >= 0) {
                return extractRowFieldSafe(backing, mapping[pos]);
            }
            return null;
        }
        Object fieldsObj = readFieldValue(row.getClass(), "fields", row);
        if (fieldsObj instanceof Object[]) {
            Object[] arr = (Object[]) fieldsObj;
            return pos < arr.length ? arr[pos] : null;
        }
        try {
            if (row.isNullAt(pos)) {
                return null;
            }
        } catch (IllegalStateException freedEx) {
            return null;
        }
        return null;
    }

    /**
     * Collects mutable object references and backing {@link MemorySegment}s reachable from {@code
     * root} so state/cache writes can detect zero-copy aliasing with active or retired inputs.
     */
    public static void collectMutableIdentities(
            @Nullable Object root, Set<Object> mutableObjects, Set<MemorySegment> segments) {
        Set<Object> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        collectIdentitiesInternal(root, mutableObjects, segments, visited, 0);
    }

    private static void collectIdentitiesInternal(
            @Nullable Object value,
            Set<Object> mutableObjects,
            Set<MemorySegment> segments,
            Set<Object> visited,
            int depth) {
        if (value == null || depth > 12) {
            return;
        }
        if (value instanceof Number
                || value instanceof Boolean
                || value instanceof String
                || value instanceof Enum<?>
                || value instanceof DecimalData
                || value instanceof TimestampData
                || value instanceof StateDataView<?>) {
            return;
        }
        if (!visited.add(value)) {
            return;
        }
        if (value instanceof MemorySegment) {
            segments.add((MemorySegment) value);
            return;
        }
        mutableObjects.add(value);
        if (value instanceof BinarySection) {
            MemorySegment[] segs = ((BinarySection) value).getSegments();
            if (segs != null) {
                for (MemorySegment seg : segs) {
                    if (seg != null) {
                        segments.add(seg);
                        if (!seg.isOffHeap() && !seg.isFreed()) {
                            mutableObjects.add(seg.getHeapMemory());
                        }
                    }
                }
            }
        }
        if (value instanceof LazyBinaryFormat<?>) {
            LazyBinaryFormat<?> lazy = (LazyBinaryFormat<?>) value;
            BinarySection sec = lazy.getBinarySection();
            if (sec != null) {
                collectIdentitiesInternal(sec, mutableObjects, segments, visited, depth + 1);
            }
            Object javaObj = lazy.getJavaObject();
            if (javaObj != null) {
                collectIdentitiesInternal(javaObj, mutableObjects, segments, visited, depth + 1);
            }
            return;
        }
        if (value instanceof BinaryVariant) {
            BinaryVariant variant = (BinaryVariant) value;
            mutableObjects.add(variant.getValue());
            mutableObjects.add(variant.getMetadata());
            return;
        }
        if (value instanceof byte[] || value.getClass().isArray()) {
            if (value instanceof Object[]) {
                for (Object elem : (Object[]) value) {
                    collectIdentitiesInternal(elem, mutableObjects, segments, visited, depth + 1);
                }
            }
            return;
        }
        if (value instanceof JoinedRowData) {
            RowData row1 = (RowData) readFieldValue(JoinedRowData.class, "row1", value);
            RowData row2 = (RowData) readFieldValue(JoinedRowData.class, "row2", value);
            collectIdentitiesInternal(row1, mutableObjects, segments, visited, depth + 1);
            collectIdentitiesInternal(row2, mutableObjects, segments, visited, depth + 1);
            return;
        }
        if (value instanceof ProjectedRowData) {
            RowData backing = (RowData) readFieldValue(ProjectedRowData.class, "row", value);
            collectIdentitiesInternal(backing, mutableObjects, segments, visited, depth + 1);
            return;
        }
        if (value instanceof RowData && !(value instanceof BinaryRowData)) {
            RowData row = (RowData) value;
            for (int i = 0; i < row.getArity(); i++) {
                collectIdentitiesInternal(
                        extractRowFieldSafe(row, i), mutableObjects, segments, visited, depth + 1);
            }
            return;
        }
        if (value instanceof GenericArrayData) {
            GenericArrayData ga = (GenericArrayData) value;
            Object rawArr = readFieldValue(GenericArrayData.class, "array", ga);
            collectIdentitiesInternal(rawArr, mutableObjects, segments, visited, depth + 1);
            return;
        }
        if (value instanceof GenericMapData) {
            Map<?, ?> rawMap = (Map<?, ?>) readFieldValue(GenericMapData.class, "map", value);
            collectIdentitiesInternal(rawMap, mutableObjects, segments, visited, depth + 1);
            return;
        }
        if (value instanceof Collection<?>) {
            for (Object elem : (Collection<?>) value) {
                collectIdentitiesInternal(elem, mutableObjects, segments, visited, depth + 1);
            }
            return;
        }
        if (value instanceof Map<?, ?>) {
            for (Map.Entry<?, ?> e : ((Map<?, ?>) value).entrySet()) {
                collectIdentitiesInternal(e.getKey(), mutableObjects, segments, visited, depth + 1);
                collectIdentitiesInternal(
                        e.getValue(), mutableObjects, segments, visited, depth + 1);
            }
            return;
        }
        if (!value.getClass().getName().startsWith("java.")) {
            Class<?> cur = value.getClass();
            while (cur != null && cur != Object.class) {
                for (Field f : cur.getDeclaredFields()) {
                    if (Modifier.isStatic(f.getModifiers())) {
                        continue;
                    }
                    try {
                        f.setAccessible(true);
                        collectIdentitiesInternal(
                                f.get(value), mutableObjects, segments, visited, depth + 1);
                    } catch (Exception ignored) {
                    }
                }
                cur = cur.getSuperclass();
            }
        }
    }

    /**
     * Verifies that sibling rows returned in a single collection or multi-emit batch do not share
     * mutable row or buffer instances.
     */
    @Nullable
    public static String findSiblingAliasing(List<RowData> siblings) {
        if (siblings.size() < 2) {
            return null;
        }
        Set<Object> seenObjects = Collections.newSetFromMap(new IdentityHashMap<>());
        Set<MemorySegment> seenSegments = Collections.newSetFromMap(new IdentityHashMap<>());
        for (int idx = 0; idx < siblings.size(); idx++) {
            RowData row = siblings.get(idx);
            Set<Object> rowObjs = Collections.newSetFromMap(new IdentityHashMap<>());
            Set<MemorySegment> rowSegs = Collections.newSetFromMap(new IdentityHashMap<>());
            collectMutableIdentities(row, rowObjs, rowSegs);
            for (Object obj : rowObjs) {
                if (!seenObjects.add(obj)) {
                    return "Sibling output element "
                            + idx
                            + " shares mutable instance "
                            + obj.getClass().getSimpleName()
                            + " with an earlier sibling";
                }
            }
            for (MemorySegment seg : rowSegs) {
                if (!seenSegments.add(seg)) {
                    return "Sibling output element "
                            + idx
                            + " shares MemorySegment with an earlier sibling";
                }
            }
        }
        return null;
    }

    /** Scrubs mutable buffers in place (and optionally frees trap segments) on retirement. */
    public static void scrubInPlace(@Nullable Object value, boolean freeSegments) {
        Set<Object> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        scrubInternal(value, freeSegments, visited, 0);
    }

    private static void scrubInternal(
            @Nullable Object value, boolean freeSegments, Set<Object> visited, int depth) {
        if (value == null || depth > 10 || !visited.add(value)) {
            return;
        }
        if (value instanceof byte[]) {
            Arrays.fill((byte[]) value, SCRUB_BYTE);
            return;
        }
        if (value instanceof StateDataView<?>) {
            return;
        }
        if (value instanceof BinaryVariant) {
            Arrays.fill(((BinaryVariant) value).getValue(), SCRUB_BYTE);
            Arrays.fill(((BinaryVariant) value).getMetadata(), SCRUB_BYTE);
            return;
        }
        if (value instanceof BinaryStringData) {
            BinaryStringData bsd = (BinaryStringData) value;
            bsd.setJavaObject(null);
            BinarySection sec = bsd.getBinarySection();
            if (sec != null) {
                scrubSegments(
                        sec.getSegments(), sec.getOffset(), sec.getSizeInBytes(), freeSegments);
            }
            return;
        }
        if (value instanceof BinarySection) {
            BinarySection sec = (BinarySection) value;
            scrubSegments(sec.getSegments(), sec.getOffset(), sec.getSizeInBytes(), freeSegments);
            return;
        }
        if (value instanceof GenericRowData) {
            GenericRowData row = (GenericRowData) value;
            for (int i = 0; i < row.getArity(); i++) {
                scrubInternal(row.getField(i), freeSegments, visited, depth + 1);
            }
            return;
        }
        if (value instanceof GenericArrayData) {
            GenericArrayData ga = (GenericArrayData) value;
            Object raw = readFieldValue(GenericArrayData.class, "array", ga);
            if (raw instanceof byte[]) {
                Arrays.fill((byte[]) raw, SCRUB_BYTE);
            } else if (raw instanceof int[]) {
                Arrays.fill((int[]) raw, 0xA5A5A5A5);
            } else if (raw instanceof long[]) {
                Arrays.fill((long[]) raw, 0xA5A5A5A5A5A5A5A5L);
            } else if (raw instanceof Object[]) {
                for (Object elem : (Object[]) raw) {
                    scrubInternal(elem, freeSegments, visited, depth + 1);
                }
            }
        }
        if (value instanceof BinaryArrayData || value instanceof BinaryMapData) {
            BinarySection sec = (BinarySection) value;
            scrubSegments(sec.getSegments(), sec.getOffset(), sec.getSizeInBytes(), freeSegments);
        }
    }

    private static void scrubSegments(
            @Nullable MemorySegment[] segments, int offset, int length, boolean freeSegments) {
        if (segments == null) {
            return;
        }
        for (MemorySegment seg : segments) {
            if (seg == null || seg.isFreed()) {
                continue;
            }
            if (!seg.isOffHeap()) {
                byte[] arr = seg.getHeapMemory();
                if (arr != null) {
                    if (segments.length == 1 && offset >= 0 && offset + length <= arr.length) {
                        Arrays.fill(arr, offset, offset + length, SCRUB_BYTE);
                    } else {
                        Arrays.fill(arr, SCRUB_BYTE);
                    }
                }
            }
            if (freeSegments) {
                seg.free();
            }
        }
    }

    private static boolean hasFreedSegment(@Nullable BinarySection section) {
        if (section == null || section.getSegments() == null) {
            return false;
        }
        for (MemorySegment seg : section.getSegments()) {
            if (seg != null && seg.isFreed()) {
                return true;
            }
        }
        return false;
    }

    private static long digestSegments(
            @Nullable MemorySegment[] segments, int offset, int sizeInBytes) {
        if (segments == null || sizeInBytes <= 0) {
            return mixLong(FNV_OFFSET, sizeInBytes);
        }
        long h = mixLong(FNV_OFFSET, sizeInBytes);
        int remaining = sizeInBytes;
        int curOffset = offset;
        int segIdx = 0;
        while (remaining > 0 && segIdx < segments.length) {
            MemorySegment seg = segments[segIdx];
            if (seg == null || seg.isFreed()) {
                return mixLong(h, -1L);
            }
            int segSize = seg.size();
            if (curOffset >= segSize) {
                curOffset -= segSize;
                segIdx++;
                continue;
            }
            int toRead = Math.min(remaining, segSize - curOffset);
            for (int i = 0; i < toRead; i++) {
                h ^= (seg.get(curOffset + i) & 0xffL);
                h *= FNV_PRIME;
            }
            remaining -= toRead;
            curOffset = 0;
            segIdx++;
        }
        return h;
    }

    @Nullable
    private static Object readFieldValue(Class<?> declaringClass, String fieldName, Object target) {
        Class<?> cur = declaringClass;
        while (cur != null && cur != Object.class) {
            try {
                Field f = cur.getDeclaredField(fieldName);
                f.setAccessible(true);
                return f.get(target);
            } catch (NoSuchFieldException ignored) {
                cur = cur.getSuperclass();
            } catch (IllegalAccessException e) {
                return null;
            }
        }
        return null;
    }

    private static long mixBoolean(long h, boolean b) {
        return mixLong(h, b ? 1L : 0L);
    }

    private static long mixLong(long h, long v) {
        h ^= v;
        h *= FNV_PRIME;
        return h;
    }

    private static long mixBytes(long h, @Nullable byte[] bytes) {
        if (bytes == null) {
            return mixLong(h, -1L);
        }
        h = mixLong(h, bytes.length);
        for (byte b : bytes) {
            h ^= (b & 0xffL);
            h *= FNV_PRIME;
        }
        return h;
    }
}
