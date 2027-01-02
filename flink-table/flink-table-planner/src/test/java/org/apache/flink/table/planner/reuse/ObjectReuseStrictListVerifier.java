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

package org.apache.flink.table.planner.reuse;

import org.apache.flink.shaded.jackson2.com.fasterxml.jackson.databind.JsonNode;
import org.apache.flink.shaded.jackson2.com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.flink.shaded.jackson2.com.fasterxml.jackson.databind.node.ArrayNode;
import org.apache.flink.shaded.jackson2.com.fasterxml.jackson.databind.node.ObjectNode;

import javax.annotation.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Bidirectional 3-state strict-list verifier ({@link TargetState#CHECKED}, {@link
 * TargetState#KNOWN_UNSAFE}, {@link TargetState#NEVER_EXERCISED}) for SQL operators, aggregate
 * functions, and process table functions.
 */
public final class ObjectReuseStrictListVerifier {

    public static final String STRICT_LIST_RESOURCE = "/object-reuse/operator-strict-list.json";
    public static final String SUITE_OBSERVATIONS_FILENAME = "suite-observations.json";

    private static final Pattern JIRA_PATTERN = Pattern.compile("FLINK-\\d+");
    private static final ObjectMapper MAPPER = new ObjectMapper();

    public enum TargetState {
        CHECKED,
        KNOWN_UNSAFE,
        NEVER_EXERCISED
    }

    public enum UnsafeClassification {
        WRONG_TODAY_WITH_DEFAULT_SETTINGS,
        ONLY_SEEN_BY_CHECKER
    }

    public static final class StrictListEntry {
        private final String target;
        private final TargetState state;
        @Nullable private final UnsafeClassification classification;
        @Nullable private final String jira;
        @Nullable private final String witness;
        @Nullable private final String reason;

        public StrictListEntry(
                String target,
                TargetState state,
                @Nullable UnsafeClassification classification,
                @Nullable String jira,
                @Nullable String witness,
                @Nullable String reason) {
            this.target = target;
            this.state = state;
            this.classification = classification;
            this.jira = jira;
            this.witness = witness;
            this.reason = reason;
        }

        public String getTarget() {
            return target;
        }

        public TargetState getState() {
            return state;
        }

        @Nullable
        public UnsafeClassification getClassification() {
            return classification;
        }

        @Nullable
        public String getJira() {
            return jira;
        }

        @Nullable
        public String getWitness() {
            return witness;
        }

        @Nullable
        public String getReason() {
            return reason;
        }
    }

    public static final class TargetRunObservation {
        private final String target;
        private final long reusedRecordsFed;
        private final List<String> guardViolations;
        private final boolean defaultSettingsFailed;

        public TargetRunObservation(
                String target,
                long reusedRecordsFed,
                List<String> guardViolations,
                boolean defaultSettingsFailed) {
            this.target = target;
            this.reusedRecordsFed = reusedRecordsFed;
            this.guardViolations =
                    guardViolations == null
                            ? Collections.emptyList()
                            : Collections.unmodifiableList(new ArrayList<>(guardViolations));
            this.defaultSettingsFailed = defaultSettingsFailed;
        }

        public String getTarget() {
            return target;
        }

        public long getReusedRecordsFed() {
            return reusedRecordsFed;
        }

        public List<String> getGuardViolations() {
            return guardViolations;
        }

        public boolean isDefaultSettingsFailed() {
            return defaultSettingsFailed;
        }
    }

    private ObjectReuseStrictListVerifier() {}

    public static void verify(
            Set<String> inventoryUniverse,
            Map<String, StrictListEntry> entries,
            Map<String, TargetRunObservation> observations) {
        List<String> errors = new ArrayList<>();

        // 1. Completeness against live classpath inventory
        for (String required : inventoryUniverse) {
            if (!entries.containsKey(required)) {
                errors.add("Unlisted target missing from strict list: " + required);
            }
        }
        for (String listed : entries.keySet()) {
            if (!inventoryUniverse.contains(listed)) {
                errors.add("Ghost target in strict list no longer exists in codebase: " + listed);
            }
        }

        // 2. Per-entry state & bidirectional ratchet verification
        for (Map.Entry<String, StrictListEntry> e : entries.entrySet()) {
            String target = e.getKey();
            if (!inventoryUniverse.contains(target)) {
                continue;
            }
            StrictListEntry entry = e.getValue();
            TargetRunObservation obs =
                    observations.getOrDefault(
                            target,
                            new TargetRunObservation(target, 0L, Collections.emptyList(), false));

            switch (entry.getState()) {
                case CHECKED:
                    if (!obs.getGuardViolations().isEmpty()) {
                        errors.add(
                                "New object-reuse violation in CHECKED target "
                                        + target
                                        + ": "
                                        + obs.getGuardViolations().get(0));
                    } else if (obs.isDefaultSettingsFailed()) {
                        errors.add(
                                "CHECKED target "
                                        + target
                                        + " produced wrong results under default settings (Run C != Run B)");
                    } else if (obs.getReusedRecordsFed() < 2L) {
                        errors.add(
                                "CHECKED target "
                                        + target
                                        + " had insufficient reuse exercise (reusedRecordsFed="
                                        + obs.getReusedRecordsFed()
                                        + " < 2)");
                    }
                    break;

                case KNOWN_UNSAFE:
                    if (entry.getClassification() == null) {
                        errors.add("KNOWN_UNSAFE target " + target + " is missing classification");
                    }
                    if (entry.getJira() == null
                            || !JIRA_PATTERN.matcher(entry.getJira()).matches()) {
                        errors.add(
                                "KNOWN_UNSAFE target "
                                        + target
                                        + " is missing a valid FLINK-xxxxx Jira reference");
                    }
                    if (isBlank(entry.getWitness())) {
                        errors.add("KNOWN_UNSAFE target " + target + " is missing a witness query");
                    }
                    if (isBlank(entry.getReason())) {
                        errors.add("KNOWN_UNSAFE target " + target + " is missing a reason");
                    }

                    boolean reproducedInGuardOrDefault =
                            !obs.getGuardViolations().isEmpty() || obs.isDefaultSettingsFailed();
                    if (!reproducedInGuardOrDefault) {
                        if (obs.getReusedRecordsFed() >= 2L) {
                            errors.add(
                                    "Listed KNOWN_UNSAFE target "
                                            + target
                                            + " has become safe (0 violations across "
                                            + obs.getReusedRecordsFed()
                                            + " reused records); promote it to CHECKED");
                        } else {
                            errors.add(
                                    "KNOWN_UNSAFE target "
                                            + target
                                            + " witness was not exercised (reusedRecordsFed="
                                            + obs.getReusedRecordsFed()
                                            + ")");
                        }
                    } else if (entry.getClassification()
                                    == UnsafeClassification.ONLY_SEEN_BY_CHECKER
                            && obs.isDefaultSettingsFailed()) {
                        errors.add(
                                "KNOWN_UNSAFE target "
                                        + target
                                        + " is classified ONLY_SEEN_BY_CHECKER, but failed under default user settings (Run C != Run B); reclassify as WRONG_TODAY_WITH_DEFAULT_SETTINGS");
                    } else if (entry.getClassification()
                                    == UnsafeClassification.WRONG_TODAY_WITH_DEFAULT_SETTINGS
                            && !obs.isDefaultSettingsFailed()) {
                        errors.add(
                                "KNOWN_UNSAFE target "
                                        + target
                                        + " is classified WRONG_TODAY_WITH_DEFAULT_SETTINGS, but Run C matched Run B; verify witness under default user settings or reclassify as ONLY_SEEN_BY_CHECKER");
                    }
                    break;

                case NEVER_EXERCISED:
                    if (isBlank(entry.getReason())) {
                        errors.add("NEVER_EXERCISED target " + target + " is missing a reason");
                    }
                    if (!obs.getGuardViolations().isEmpty()
                            || obs.isDefaultSettingsFailed()
                            || obs.getReusedRecordsFed() >= 2L) {
                        errors.add(
                                "Listed NEVER_EXERCISED target "
                                        + target
                                        + " was exercised (reusedRecordsFed="
                                        + obs.getReusedRecordsFed()
                                        + ", violations="
                                        + obs.getGuardViolations().size()
                                        + "); promote it to CHECKED or KNOWN_UNSAFE");
                    }
                    break;
            }
        }

        if (!errors.isEmpty()) {
            throw new AssertionError(
                    "SQL operator object-reuse strict-list verification failed ("
                            + errors.size()
                            + " error(s)):\n - "
                            + String.join("\n - ", errors));
        }
    }

    public static Map<String, StrictListEntry> loadStrictList(InputStream in) throws IOException {
        JsonNode root = MAPPER.readTree(in);
        JsonNode entriesNode = root.get("entries");
        if (entriesNode == null || !entriesNode.isArray()) {
            throw new IOException("Expected 'entries' array in strict-list JSON");
        }
        Map<String, StrictListEntry> result = new LinkedHashMap<>();
        for (JsonNode n : entriesNode) {
            String target = n.get("target").asText();
            TargetState state = TargetState.valueOf(n.get("state").asText());
            UnsafeClassification classification =
                    n.hasNonNull("classification")
                            ? UnsafeClassification.valueOf(n.get("classification").asText())
                            : null;
            String jira = n.hasNonNull("jira") ? n.get("jira").asText() : null;
            String witness = n.hasNonNull("witness") ? n.get("witness").asText() : null;
            String reason = n.hasNonNull("reason") ? n.get("reason").asText() : null;
            if (result.put(
                            target,
                            new StrictListEntry(
                                    target, state, classification, jira, witness, reason))
                    != null) {
                throw new IOException("Duplicate strict-list target: " + target);
            }
        }
        return result;
    }

    public static void writeObservations(Path path, Collection<TargetRunObservation> observations)
            throws IOException {
        ObjectNode root = MAPPER.createObjectNode();
        ArrayNode arr = root.putArray("observations");
        for (TargetRunObservation o : observations) {
            ObjectNode n = arr.addObject();
            n.put("target", o.getTarget());
            n.put("reusedRecordsFed", o.getReusedRecordsFed());
            n.put("defaultSettingsFailed", o.isDefaultSettingsFailed());
            ArrayNode vArr = n.putArray("guardViolations");
            for (String v : o.getGuardViolations()) {
                vArr.add(v);
            }
        }
        Files.createDirectories(path.getParent());
        MAPPER.writerWithDefaultPrettyPrinter().writeValue(path.toFile(), root);
    }

    public static Map<String, TargetRunObservation> loadObservations(Path path) throws IOException {
        JsonNode root = MAPPER.readTree(path.toFile());
        JsonNode arr = root.get("observations");
        Map<String, TargetRunObservation> out = new LinkedHashMap<>();
        if (arr != null && arr.isArray()) {
            for (JsonNode n : arr) {
                String target = n.get("target").asText();
                long fed = n.get("reusedRecordsFed").asLong();
                boolean defFailed = n.get("defaultSettingsFailed").asBoolean();
                List<String> violations = new ArrayList<>();
                JsonNode vNode = n.get("guardViolations");
                if (vNode != null && vNode.isArray()) {
                    for (JsonNode v : vNode) {
                        violations.add(v.asText());
                    }
                }
                TargetRunObservation prev = out.get(target);
                if (prev == null) {
                    out.put(target, new TargetRunObservation(target, fed, violations, defFailed));
                } else {
                    List<String> mergedV = new ArrayList<>(prev.getGuardViolations());
                    mergedV.addAll(violations);
                    out.put(
                            target,
                            new TargetRunObservation(
                                    target,
                                    prev.getReusedRecordsFed() + fed,
                                    mergedV,
                                    prev.isDefaultSettingsFailed() || defFailed));
                }
            }
        }
        return out;
    }

    private static boolean isBlank(@Nullable String s) {
        return s == null || s.trim().isEmpty();
    }
}
