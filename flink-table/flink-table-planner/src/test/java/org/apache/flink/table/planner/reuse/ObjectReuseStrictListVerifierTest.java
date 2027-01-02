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

import org.apache.flink.table.planner.reuse.ObjectReuseStrictListVerifier.StrictListEntry;
import org.apache.flink.table.planner.reuse.ObjectReuseStrictListVerifier.TargetRunObservation;
import org.apache.flink.table.planner.reuse.ObjectReuseStrictListVerifier.TargetState;
import org.apache.flink.table.planner.reuse.ObjectReuseStrictListVerifier.UnsafeClassification;
import org.apache.flink.table.runtime.util.reuse.ReuseTraceRecorder;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Unit tests for {@link OperatorTargetInventory} and {@link ObjectReuseStrictListVerifier}, plus
 * the sequential end-to-end strict-list verification gate executed in nightly CI.
 */
class ObjectReuseStrictListVerifierTest {

    @Test
    void testInventoryDiscoversAllProductionExecNodesAndFunctionsWithoutTestPollution() {
        Set<String> streamNodes = OperatorTargetInventory.discoverStreamExecNodes();
        Set<String> batchNodes = OperatorTargetInventory.discoverBatchExecNodes();
        Set<String> aggAndPtf = OperatorTargetInventory.discoverAggregateAndPtfFunctions();

        assertThat(streamNodes)
                .hasSizeGreaterThanOrEqualTo(55)
                .contains("StreamExecCalc", "StreamExecDeduplicate", "StreamExecGroupAggregate")
                .allMatch(n -> n.startsWith("StreamExec") && !n.endsWith("Test"));

        assertThat(batchNodes)
                .hasSizeGreaterThanOrEqualTo(40)
                .contains("BatchExecCalc", "BatchExecHashAggregate", "BatchExecMultipleInput")
                .allMatch(n -> n.startsWith("BatchExec") && !n.endsWith("Test"));

        assertThat(aggAndPtf)
                .hasSizeGreaterThanOrEqualTo(35)
                .contains("ARRAY_AGG", "COUNT", "DEDUPLICATE", "FROM_CHANGELOG", "TO_CHANGELOG");
    }

    @Test
    void testStrictListResourceCoversEntireClasspathUniverse() throws Exception {
        Set<String> universe = OperatorTargetInventory.discoverAllRequiredTargets();
        try (InputStream in =
                ObjectReuseStrictListVerifierTest.class.getResourceAsStream(
                        ObjectReuseStrictListVerifier.STRICT_LIST_RESOURCE)) {
            assertThat(in)
                    .as("Missing resource %s", ObjectReuseStrictListVerifier.STRICT_LIST_RESOURCE)
                    .isNotNull();
            Map<String, StrictListEntry> entries = ObjectReuseStrictListVerifier.loadStrictList(in);
            assertThat(entries.keySet()).containsExactlyInAnyOrderElementsOf(universe);
        }
    }

    @Test
    void testBidirectionalRatchetRejectsAllViolationAndStalenessModes() {
        String tChecked = "StreamExecCalc@STREAM_HEAP";
        String tUnsafeDefault = "StreamExecDeduplicate@STREAM_HEAP";
        String tUnsafeChecker = "StreamExecWatermarkAssigner@STREAM_HEAP";
        String tNever = "StreamExecPythonCalc@STREAM_HEAP";

        Set<String> universe =
                new LinkedHashSet<>(
                        Arrays.asList(tChecked, tUnsafeDefault, tUnsafeChecker, tNever));

        Map<String, StrictListEntry> validEntries = new LinkedHashMap<>();
        validEntries.put(
                tChecked,
                new StrictListEntry(tChecked, TargetState.CHECKED, null, null, null, null));
        validEntries.put(
                tUnsafeDefault,
                new StrictListEntry(
                        tUnsafeDefault,
                        TargetState.KNOWN_UNSAFE,
                        UnsafeClassification.WRONG_TODAY_WITH_DEFAULT_SETTINGS,
                        "FLINK-32444",
                        "DeduplicateKeepLastRowProcTimeWitness",
                        "Mutates stored HeapValueState RowKind to UPDATE_BEFORE after state.update"));
        validEntries.put(
                tUnsafeChecker,
                new StrictListEntry(
                        tUnsafeChecker,
                        TargetState.KNOWN_UNSAFE,
                        UnsafeClassification.ONLY_SEEN_BY_CHECKER,
                        "FLINK-32444",
                        "WatermarkAssignerWitness",
                        "Overwrites StreamRecord timestamp in place"));
        validEntries.put(
                tNever,
                new StrictListEntry(
                        tNever,
                        TargetState.NEVER_EXERCISED,
                        null,
                        null,
                        null,
                        "Requires external Python worker process"));

        Map<String, TargetRunObservation> validObs = new LinkedHashMap<>();
        validObs.put(
                tChecked, new TargetRunObservation(tChecked, 4L, Collections.emptyList(), false));
        validObs.put(
                tUnsafeDefault,
                new TargetRunObservation(
                        tUnsafeDefault,
                        4L,
                        Collections.singletonList("OVERWRITE_AFTER_RETURN"),
                        true));
        validObs.put(
                tUnsafeChecker,
                new TargetRunObservation(
                        tUnsafeChecker, 4L, Collections.singletonList("CHANGE_ROW"), false));
        validObs.put(tNever, new TargetRunObservation(tNever, 0L, Collections.emptyList(), false));

        // Valid baseline passes.
        ObjectReuseStrictListVerifier.verify(universe, validEntries, validObs);

        // Unlisted ExecNode is rejected.
        Set<String> expandedUniverse = new LinkedHashSet<>(universe);
        expandedUniverse.add("StreamExecBrandNewOperator@STREAM_HEAP");
        assertThatThrownBy(
                        () ->
                                ObjectReuseStrictListVerifier.verify(
                                        expandedUniverse, validEntries, validObs))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("Unlisted target missing from strict list")
                .hasMessageContaining("StreamExecBrandNewOperator@STREAM_HEAP");

        // New violation on a CHECKED target is rejected.
        Map<String, TargetRunObservation> violatedCheckedObs = new LinkedHashMap<>(validObs);
        violatedCheckedObs.put(
                tChecked,
                new TargetRunObservation(
                        tChecked, 4L, Collections.singletonList("CHANGE_ROW"), false));
        assertThatThrownBy(
                        () ->
                                ObjectReuseStrictListVerifier.verify(
                                        universe, validEntries, violatedCheckedObs))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("New object-reuse violation in CHECKED target")
                .hasMessageContaining(tChecked);

        // Under-exercised CHECKED target (reusedRecordsFed < 2) is rejected.
        Map<String, TargetRunObservation> underFedObs = new LinkedHashMap<>(validObs);
        underFedObs.put(
                tChecked, new TargetRunObservation(tChecked, 1L, Collections.emptyList(), false));
        assertThatThrownBy(
                        () ->
                                ObjectReuseStrictListVerifier.verify(
                                        universe, validEntries, underFedObs))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("insufficient reuse exercise (reusedRecordsFed=1 < 2)");

        // Stale KNOWN_UNSAFE target that passed all checks is rejected.
        Map<String, TargetRunObservation> fixedUnsafeObs = new LinkedHashMap<>(validObs);
        fixedUnsafeObs.put(
                tUnsafeChecker,
                new TargetRunObservation(tUnsafeChecker, 4L, Collections.emptyList(), false));
        assertThatThrownBy(
                        () ->
                                ObjectReuseStrictListVerifier.verify(
                                        universe, validEntries, fixedUnsafeObs))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("has become safe")
                .hasMessageContaining("promote it to CHECKED");

        // ONLY_SEEN_BY_CHECKER target that fails under default settings is rejected.
        Map<String, TargetRunObservation> misclassifiedObs = new LinkedHashMap<>(validObs);
        misclassifiedObs.put(
                tUnsafeChecker,
                new TargetRunObservation(
                        tUnsafeChecker, 4L, Collections.singletonList("CHANGE_ROW"), true));
        assertThatThrownBy(
                        () ->
                                ObjectReuseStrictListVerifier.verify(
                                        universe, validEntries, misclassifiedObs))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining(
                        "classified ONLY_SEEN_BY_CHECKER, but failed under default user settings");

        // Exercised NEVER_EXERCISED target must be promoted.
        Map<String, TargetRunObservation> exercisedNeverObs = new LinkedHashMap<>(validObs);
        exercisedNeverObs.put(
                tNever, new TargetRunObservation(tNever, 3L, Collections.emptyList(), false));
        assertThatThrownBy(
                        () ->
                                ObjectReuseStrictListVerifier.verify(
                                        universe, validEntries, exercisedNeverObs))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("Listed NEVER_EXERCISED target")
                .hasMessageContaining("promote it to CHECKED or KNOWN_UNSAFE");
    }

    @Test
    @EnabledIfSystemProperty(
            named = "flink.table.test.objectReuseVerifyStrictList",
            matches = "true")
    void testVerifyLiveSuiteObservationsAgainstStrictList() throws Exception {
        String traceDirProp =
                System.getProperty(
                        ReuseTraceRecorder.TRACE_DIR_PROPERTY,
                        Paths.get(System.getProperty("java.io.tmpdir"), "flink-sql-object-reuse")
                                .toString());
        Path obsFile =
                Paths.get(traceDirProp)
                        .resolve(ObjectReuseStrictListVerifier.SUITE_OBSERVATIONS_FILENAME);
        assertThat(Files.exists(obsFile))
                .as(
                        "Expected suite observations at %s; run SqlOperatorObjectReuseSuiteTest before ObjectReuseStrictListVerifierTest",
                        obsFile)
                .isTrue();

        Set<String> universe = OperatorTargetInventory.discoverAllRequiredTargets();
        Map<String, TargetRunObservation> observations =
                ObjectReuseStrictListVerifier.loadObservations(obsFile);
        try (InputStream in =
                ObjectReuseStrictListVerifierTest.class.getResourceAsStream(
                        ObjectReuseStrictListVerifier.STRICT_LIST_RESOURCE)) {
            assertThat(in).isNotNull();
            Map<String, StrictListEntry> entries = ObjectReuseStrictListVerifier.loadStrictList(in);
            ObjectReuseStrictListVerifier.verify(universe, entries, observations);
        }
    }
}
