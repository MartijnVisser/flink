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

import org.apache.flink.metrics.groups.CacheMetricGroup;
import org.apache.flink.table.connector.source.lookup.cache.LookupCache;
import org.apache.flink.table.data.RowData;
import org.apache.flink.table.runtime.util.reuse.ObjectReuseViolationException.ViolationType;
import org.apache.flink.table.runtime.util.reuse.ReuseTraceRecorder.GuardMode;
import org.apache.flink.util.Collector;

import javax.annotation.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@link LookupCache} wrapper that checks for lookup keys aliasing active or retired input rows,
 * sibling row aliasing within returned lookup batches, and downstream in-place mutation of cached
 * {@link RowData} values.
 */
public final class GuardedLookupCache implements LookupCache {

    private static final long serialVersionUID = 1L;

    private final String cacheKeyLabel;
    private final LookupCache delegate;
    private final transient ReuseTraceRecorder recorder;
    private final transient Map<Object, Long> storedDigests =
            Collections.synchronizedMap(new IdentityHashMap<>());

    public GuardedLookupCache(
            String cacheKeyLabel, LookupCache delegate, ReuseTraceRecorder recorder) {
        this.cacheKeyLabel = "LookupCache:" + cacheKeyLabel;
        this.delegate = delegate;
        this.recorder = recorder;
    }

    @Override
    public void open(CacheMetricGroup metricGroup) {
        delegate.open(metricGroup);
    }

    @Nullable
    @Override
    public Collection<RowData> getIfPresent(RowData key) {
        if (recorder == null || recorder.getMode() == GuardMode.OFF) {
            return delegate.getIfPresent(key);
        }
        GuardedReuseOutput.verifyActiveParentFrames(recorder, "lookup-cache-getIfPresent");
        verifyStoredDigests("getIfPresent");
        Collection<RowData> hit = delegate.getIfPresent(key);
        if (hit != null) {
            for (RowData row : hit) {
                Long expected = storedDigests.get(row);
                if (expected != null && RowDataDeepDigest.digestObject(row) != expected) {
                    recorder.recordViolation(
                            ViolationType.CHANGE_ROW,
                            cacheKeyLabel,
                            "Cached lookup value was mutated in place after being returned");
                }
            }
        }
        return hit;
    }

    @Override
    public Collection<RowData> put(RowData key, Collection<RowData> value) {
        if (recorder != null && recorder.getMode() != GuardMode.OFF) {
            String keyAlias = GuardedReuseOutput.findInputOrRetiredAliasing(key);
            if (keyAlias != null) {
                ViolationType vType =
                        keyAlias.startsWith("KEEP_ROW")
                                ? ViolationType.KEEP_ROW
                                : ViolationType.KEEP_FIELD;
                recorder.recordViolation(
                        vType,
                        cacheKeyLabel,
                        "LookupCache key aliases input buffer (" + keyAlias + ")");
            }
            storedDigests.put(key, RowDataDeepDigest.digestObject(key));
            if (value != null && !value.isEmpty()) {
                List<RowData> list = new ArrayList<>(value);
                String siblingAlias = RowDataDeepDigest.findSiblingAliasing(list);
                if (siblingAlias != null) {
                    recorder.recordViolation(
                            ViolationType.OVERWRITE_AFTER_RETURN, cacheKeyLabel, siblingAlias);
                }
                for (RowData r : list) {
                    storedDigests.put(r, RowDataDeepDigest.digestObject(r));
                }
            }
        }
        return delegate.put(key, value);
    }

    @Override
    public void invalidate(RowData key) {
        delegate.invalidate(key);
    }

    @Override
    public long size() {
        return delegate.size();
    }

    @Override
    public void close() throws Exception {
        if (recorder != null && recorder.getMode() != GuardMode.OFF) {
            verifyStoredDigests("close");
        }
        storedDigests.clear();
        delegate.close();
    }

    private static final class DigestEntry {
        final Object reference;
        final long expectedDigest;

        DigestEntry(Object reference, long expectedDigest) {
            this.reference = reference;
            this.expectedDigest = expectedDigest;
        }
    }

    private void verifyStoredDigests(String phase) {
        List<DigestEntry> snapshot;
        synchronized (storedDigests) {
            snapshot = new ArrayList<>(storedDigests.size());
            for (Map.Entry<Object, Long> e : storedDigests.entrySet()) {
                snapshot.add(new DigestEntry(e.getKey(), e.getValue()));
            }
        }
        for (DigestEntry entry : snapshot) {
            long now = RowDataDeepDigest.digestObject(entry.reference);
            if (now != entry.expectedDigest) {
                storedDigests.put(entry.reference, now);
                recorder.recordViolation(
                        ViolationType.OVERWRITE_AFTER_RETURN,
                        cacheKeyLabel,
                        "Cached lookup key/value mutated in place (" + phase + ")");
            }
        }
    }

    /**
     * Wraps a single-record lookup fetcher {@link Collector} so even uncached {@code
     * LookupFunction} / {@code LookupJoinWithCalcRunner} multi-row emissions are checked for
     * sibling row aliasing and post-collect overwrite.
     */
    public static Collector<RowData> wrapLookupFetcherCollector(
            String operatorKey, Collector<RowData> delegate, ReuseTraceRecorder recorder) {
        return new Collector<RowData>() {
            private final List<RowData> batchRows = new ArrayList<>();
            private final List<Long> batchDigests = new ArrayList<>();

            @Override
            public void collect(RowData record) {
                if (recorder.getMode() == GuardMode.OFF) {
                    delegate.collect(record);
                    return;
                }
                for (int i = 0; i < batchRows.size(); i++) {
                    if (batchRows.get(i) == record) {
                        recorder.recordViolation(
                                ViolationType.OVERWRITE_AFTER_RETURN,
                                operatorKey,
                                "Lookup collector emitted the same RowData instance twice within one lookup");
                    } else if (RowDataDeepDigest.digestObject(batchRows.get(i))
                            != batchDigests.get(i)) {
                        recorder.recordViolation(
                                ViolationType.OVERWRITE_AFTER_RETURN,
                                operatorKey,
                                "Lookup collector mutated an earlier sibling RowData within one lookup");
                    }
                }
                batchRows.add(record);
                batchDigests.add(RowDataDeepDigest.digestObject(record));
                String siblingAlias = RowDataDeepDigest.findSiblingAliasing(batchRows);
                if (siblingAlias != null) {
                    recorder.recordViolation(
                            ViolationType.OVERWRITE_AFTER_RETURN, operatorKey, siblingAlias);
                }
                delegate.collect(record);
            }

            @Override
            public void close() {
                batchRows.clear();
                batchDigests.clear();
                delegate.close();
            }
        };
    }
}
