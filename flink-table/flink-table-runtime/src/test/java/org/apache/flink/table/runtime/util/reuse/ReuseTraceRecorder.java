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

import org.apache.flink.table.runtime.util.reuse.ObjectReuseViolationException.ViolationType;

import javax.annotation.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Fork-safe recorder for object-reuse exercise counts and contract violations across JVM processes.
 */
public final class ReuseTraceRecorder {

    public static final String TRACE_DIR_PROPERTY = "flink.table.test.objectReuseTraceDir";

    public enum GuardMode {
        OFF,
        ENFORCE,
        TRACE,
        TRACE_AND_HEAL
    }

    /** Recorded violation entry. */
    public static final class ViolationRecord {
        private final ViolationType violationType;
        private final String operatorKey;
        private final String detail;

        public ViolationRecord(ViolationType violationType, String operatorKey, String detail) {
            this.violationType = violationType;
            this.operatorKey = operatorKey;
            this.detail = detail;
        }

        public ViolationType getViolationType() {
            return violationType;
        }

        public String getOperatorKey() {
            return operatorKey;
        }

        public String getDetail() {
            return detail;
        }

        @Override
        public String toString() {
            return "[" + violationType + "] " + operatorKey + ": " + detail;
        }
    }

    /** Recorded exercise counters for a target key. */
    public static final class ExerciseStats {
        private final AtomicLong recordsSeen = new AtomicLong();
        private final AtomicLong reusedRecordsSeen = new AtomicLong();

        public long getRecordsSeen() {
            return recordsSeen.get();
        }

        public long getReusedRecordsSeen() {
            return reusedRecordsSeen.get();
        }
    }

    private final GuardMode mode;
    @Nullable private final Path traceFile;
    private final List<ViolationRecord> violations = new CopyOnWriteArrayList<>();
    private final Map<String, ExerciseStats> exerciseByKey = new ConcurrentHashMap<>();

    public ReuseTraceRecorder(GuardMode mode) {
        this(mode, resolveConfiguredTraceDir());
    }

    public ReuseTraceRecorder(GuardMode mode, @Nullable Path traceDir) {
        this.mode = mode;
        if (traceDir != null) {
            try {
                Files.createDirectories(traceDir);
                long pid = ProcessHandle.current().pid();
                this.traceFile =
                        traceDir.resolve("trace-" + pid + "-" + UUID.randomUUID() + ".ndjson");
            } catch (IOException e) {
                throw new RuntimeException("Failed to initialize reuse trace file", e);
            }
        } else {
            this.traceFile = null;
        }
    }

    @Nullable
    private static Path resolveConfiguredTraceDir() {
        String dir = System.getProperty(TRACE_DIR_PROPERTY);
        return (dir == null || dir.isBlank()) ? null : Paths.get(dir);
    }

    public GuardMode getMode() {
        return mode;
    }

    public void recordExercised(String operatorKey, boolean reusedInput) {
        ExerciseStats stats =
                exerciseByKey.computeIfAbsent(operatorKey, ignored -> new ExerciseStats());
        long total = stats.recordsSeen.incrementAndGet();
        long reused =
                reusedInput
                        ? stats.reusedRecordsSeen.incrementAndGet()
                        : stats.reusedRecordsSeen.get();
        if (total <= 4 || (total & 1023L) == 0L) {
            appendNdjson(
                    "{\"event\":\"EXERCISED\",\"target\":\""
                            + escape(operatorKey)
                            + "\",\"records\":"
                            + total
                            + ",\"reusedRecords\":"
                            + reused
                            + "}");
        }
    }

    public void recordViolation(ViolationType type, String operatorKey, String detail) {
        ViolationRecord record = new ViolationRecord(type, operatorKey, detail);
        violations.add(record);
        appendNdjson(
                "{\"event\":\"VIOLATION\",\"type\":\""
                        + type.name()
                        + "\",\"target\":\""
                        + escape(operatorKey)
                        + "\",\"detail\":\""
                        + escape(detail)
                        + "\"}");
        if (mode == GuardMode.ENFORCE) {
            throw new ObjectReuseViolationException(type, operatorKey, detail);
        }
    }

    public void recordSoftViolation(ViolationType type, String operatorKey, String detail) {
        ViolationRecord record = new ViolationRecord(type, operatorKey, detail);
        violations.add(record);
        appendNdjson(
                "{\"event\":\"VIOLATION\",\"type\":\""
                        + type.name()
                        + "\",\"target\":\""
                        + escape(operatorKey)
                        + "\",\"detail\":\""
                        + escape(detail)
                        + "\"}");
    }

    public List<ViolationRecord> getViolations() {
        return Collections.unmodifiableList(new ArrayList<>(violations));
    }

    public Map<String, ExerciseStats> getExerciseByKey() {
        return Collections.unmodifiableMap(exerciseByKey);
    }

    private synchronized void appendNdjson(String line) {
        if (traceFile == null) {
            return;
        }
        try {
            Files.write(
                    traceFile,
                    (line + "\n").getBytes(StandardCharsets.UTF_8),
                    StandardOpenOption.CREATE,
                    StandardOpenOption.APPEND);
        } catch (IOException e) {
            throw new RuntimeException("Failed writing object-reuse trace record", e);
        }
    }

    private static String escape(String value) {
        if (value == null) {
            return "";
        }
        return value.replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "\\r");
    }
}
