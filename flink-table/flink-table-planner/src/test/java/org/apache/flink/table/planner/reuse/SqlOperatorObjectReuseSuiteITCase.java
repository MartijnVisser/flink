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

import org.apache.flink.api.common.JobExecutionResult;
import org.apache.flink.api.common.typeinfo.Types;
import org.apache.flink.api.connector.sink2.Sink;
import org.apache.flink.api.connector.sink2.SinkWriter;
import org.apache.flink.api.connector.sink2.WriterInitContext;
import org.apache.flink.api.dag.Transformation;
import org.apache.flink.configuration.BatchExecutionOptions;
import org.apache.flink.configuration.CheckpointingOptions;
import org.apache.flink.configuration.Configuration;
import org.apache.flink.configuration.ExecutionOptions;
import org.apache.flink.configuration.PipelineOptions;
import org.apache.flink.configuration.RestartStrategyOptions;
import org.apache.flink.configuration.StateBackendOptions;
import org.apache.flink.runtime.testutils.MiniClusterResourceConfiguration;
import org.apache.flink.streaming.api.datastream.DataStream;
import org.apache.flink.streaming.api.environment.StreamExecutionEnvironment;
import org.apache.flink.streaming.api.graph.StreamGraph;
import org.apache.flink.table.annotation.ArgumentHint;
import org.apache.flink.table.annotation.ArgumentTrait;
import org.apache.flink.table.annotation.DataTypeHint;
import org.apache.flink.table.annotation.FunctionHint;
import org.apache.flink.table.api.DataTypes;
import org.apache.flink.table.api.EnvironmentSettings;
import org.apache.flink.table.api.Schema;
import org.apache.flink.table.api.StatementSet;
import org.apache.flink.table.api.Table;
import org.apache.flink.table.api.TableDescriptor;
import org.apache.flink.table.api.TableEnvironment;
import org.apache.flink.table.api.TablePipeline;
import org.apache.flink.table.api.bridge.java.StreamTableEnvironment;
import org.apache.flink.table.api.config.ExecutionConfigOptions;
import org.apache.flink.table.api.config.OptimizerConfigOptions;
import org.apache.flink.table.api.internal.TableEnvironmentImpl;
import org.apache.flink.table.connector.ChangelogMode;
import org.apache.flink.table.connector.ProviderContext;
import org.apache.flink.table.connector.sink.DynamicTableSink;
import org.apache.flink.table.connector.sink.SinkV2Provider;
import org.apache.flink.table.connector.source.DataStreamScanProvider;
import org.apache.flink.table.connector.source.DynamicTableSource;
import org.apache.flink.table.connector.source.LookupTableSource;
import org.apache.flink.table.connector.source.ScanTableSource;
import org.apache.flink.table.connector.source.lookup.LookupFunctionProvider;
import org.apache.flink.table.connector.source.lookup.PartialCachingLookupProvider;
import org.apache.flink.table.connector.source.lookup.cache.DefaultLookupCache;
import org.apache.flink.table.data.GenericRowData;
import org.apache.flink.table.data.RowData;
import org.apache.flink.table.data.StringData;
import org.apache.flink.table.data.TimestampData;
import org.apache.flink.table.data.binary.BinaryRowData;
import org.apache.flink.table.functions.BuiltInFunctionDefinition;
import org.apache.flink.table.functions.BuiltInFunctionDefinitions;
import org.apache.flink.table.functions.FunctionDefinition;
import org.apache.flink.table.functions.FunctionKind;
import org.apache.flink.table.functions.LookupFunction;
import org.apache.flink.table.functions.ProcessTableFunction;
import org.apache.flink.table.functions.TableFunction;
import org.apache.flink.table.operations.ModifyOperation;
import org.apache.flink.table.planner.delegation.PlannerBase;
import org.apache.flink.table.planner.factories.TableFactoryHarness;
import org.apache.flink.table.planner.functions.bridging.BridgingSqlAggFunction;
import org.apache.flink.table.planner.functions.bridging.BridgingSqlFunction;
import org.apache.flink.table.planner.plan.nodes.exec.ExecEdge;
import org.apache.flink.table.planner.plan.nodes.exec.ExecNode;
import org.apache.flink.table.planner.plan.nodes.exec.ExecNodeGraph;
import org.apache.flink.table.planner.reuse.ObjectReuseStrictListVerifier.TargetRunObservation;
import org.apache.flink.table.planner.reuse.OperatorTargetInventory.ExecutionMode;
import org.apache.flink.table.runtime.typeutils.InternalTypeInfo;
import org.apache.flink.table.runtime.typeutils.RowDataSerializer;
import org.apache.flink.table.runtime.util.reuse.ObjectReuseGuard;
import org.apache.flink.table.runtime.util.reuse.ReuseTraceRecorder;
import org.apache.flink.table.runtime.util.reuse.ReuseTraceRecorder.ExerciseStats;
import org.apache.flink.table.runtime.util.reuse.ReuseTraceRecorder.GuardMode;
import org.apache.flink.table.runtime.util.reuse.ReuseTraceRecorder.ViolationRecord;
import org.apache.flink.table.runtime.util.reuse.ReusingInputFeeder;
import org.apache.flink.table.runtime.util.reuse.ReusingInputFeeder.FeederMode;
import org.apache.flink.table.types.DataType;
import org.apache.flink.table.types.logical.LogicalType;
import org.apache.flink.table.types.logical.RowType;
import org.apache.flink.test.junit5.MiniClusterExtension;
import org.apache.flink.types.Row;
import org.apache.flink.types.RowKind;

import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.RelVisitor;
import org.apache.calcite.rel.core.Aggregate;
import org.apache.calcite.rel.core.AggregateCall;
import org.apache.calcite.rel.core.TableFunctionScan;
import org.apache.calcite.rel.core.Window;
import org.apache.calcite.rex.RexCall;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.rex.RexOver;
import org.apache.calcite.rex.RexShuttle;
import org.apache.calcite.sql.SqlOperator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;

import javax.annotation.Nullable;

import java.io.IOException;
import java.io.Serializable;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

import scala.collection.JavaConverters;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Canonical multi-mode SQL operator, aggregate, and PTF object-reuse verification suite.
 *
 * <p>Executes canonical multi-row SQL queries and witness reproducers across {@link
 * ExecutionMode#STREAM_HEAP}, {@link ExecutionMode#STREAM_SERIALIZING}, {@link
 * ExecutionMode#BATCH_PIPELINED}, and {@link ExecutionMode#BATCH_FUSED_OFCG}, comparing Run A
 * (guarded reuse + freed-segment trap), Run B (copying reference), and Run C (user defaults), and
 * writes {@code suite-observations.json} for {@link ObjectReuseStrictListVerifierTest}.
 */
@EnabledIfSystemProperty(named = "flink.table.test.objectReuseCheck", matches = "true")
class SqlOperatorObjectReuseSuiteITCase {

    @RegisterExtension
    public static final MiniClusterExtension MINI_CLUSTER_EXTENSION =
            new MiniClusterExtension(
                    new MiniClusterResourceConfiguration.Builder()
                            .setNumberTaskManagers(1)
                            .setNumberSlotsPerTaskManager(4)
                            .build());

    private static final Map<String, List<BinaryRowData>> SINK_RESULTS = new ConcurrentHashMap<>();

    private static final class MutableObservation {
        long reusedRecordsFed;
        final List<String> guardViolations = new ArrayList<>();
        boolean defaultSettingsFailed;
    }

    /** TableFunction that emits a buffered count in finish() to test post-WHERE finish() reuse. */
    @FunctionHint(output = @DataTypeHint("ROW<cnt INT>"))
    public static class FinishCountTableFunction extends TableFunction<Row> {
        private int seen;

        public void eval(Integer id) {
            seen++;
        }

        @Override
        public void finish() {
            if (seen > 0) {
                collect(Row.of(seen));
            }
        }
    }

    /** Simple row-semantic PTF to exercise StreamExecProcessTableFunction directly. */
    @FunctionHint(output = @DataTypeHint("ROW<k INT, v STRING>"))
    public static class PassThroughPtf extends ProcessTableFunction<Row> {
        public void eval(@ArgumentHint(ArgumentTrait.ROW_SEMANTIC_TABLE) Row input) {
            collect(Row.of(input.getField(0), input.getField(1)));
        }
    }

    /** LookupFunction returning mutable GenericRowData rows for cache and keyed lookup tests. */
    public static class InMemoryDimLookupFunction extends LookupFunction {
        private static final long serialVersionUID = 1L;

        @Override
        public Collection<RowData> lookup(RowData keyRow) throws IOException {
            int k = keyRow.getInt(0);
            return Collections.singletonList(
                    GenericRowData.of(k, StringData.fromString("dim_" + k)));
        }
    }

    @Test
    void testExecuteCanonicalSqlOperatorReuseSuiteAndWriteObservations(@TempDir Path checkpointDir)
            throws Exception {
        Path traceDir = resolveTraceDir();
        Files.createDirectories(traceDir);

        Map<String, MutableObservation> obsMap = new LinkedHashMap<>();
        for (String target : OperatorTargetInventory.discoverAllRequiredTargets()) {
            obsMap.put(target, new MutableObservation());
        }
        Map<String, String> aggPtfLookup = buildAggAndPtfLookup();

        runStreamingSuite(ExecutionMode.STREAM_HEAP, checkpointDir, aggPtfLookup, obsMap);
        runStreamingSuite(ExecutionMode.STREAM_SERIALIZING, checkpointDir, aggPtfLookup, obsMap);

        runBatchSuite(ExecutionMode.BATCH_PIPELINED, aggPtfLookup, obsMap);
        runBatchSuite(ExecutionMode.BATCH_FUSED_OFCG, aggPtfLookup, obsMap);

        List<TargetRunObservation> finalObservations = new ArrayList<>(obsMap.size());
        for (Map.Entry<String, MutableObservation> e : obsMap.entrySet()) {
            MutableObservation m = e.getValue();
            finalObservations.add(
                    new TargetRunObservation(
                            e.getKey(),
                            m.reusedRecordsFed,
                            m.guardViolations,
                            m.defaultSettingsFailed));
        }
        Path obsFile = traceDir.resolve(ObjectReuseStrictListVerifier.SUITE_OBSERVATIONS_FILENAME);
        ObjectReuseStrictListVerifier.writeObservations(obsFile, finalObservations);
        assertThat(Files.exists(obsFile)).isTrue();
    }

    // -------------------------------------------------------------------------
    // Streaming suite (STREAM_HEAP & STREAM_SERIALIZING)
    // -------------------------------------------------------------------------

    private static void runStreamingSuite(
            ExecutionMode mode,
            Path checkpointDir,
            Map<String, String> aggPtfLookup,
            Map<String, MutableObservation> obsMap)
            throws Exception {
        // S1a: Calc + Filter + 1-phase GroupAggregate covering core & statistical aggregates
        runThreeWayQuery(
                "S1a_OnePhaseGroupAggCore",
                mode,
                checkpointDir,
                cfg -> {},
                (tEnv, feedReuse) -> registerBaseStreamTables(tEnv, feedReuse),
                "SELECT id, COUNT(v), COUNT(*), SUM(num), AVG(num), MIN(v), MAX(v), "
                        + "STDDEV_POP(num), STDDEV_SAMP(num), VAR_POP(num), VAR_SAMP(num), "
                        + "LISTAGG(v, ','), COLLECT(v) "
                        + "FROM orders WHERE num > 0 GROUP BY id",
                aggPtfLookup,
                obsMap);

        // S1b: JSON & PERCENTILE & BITMAP_BUILD aggregates
        runThreeWayQuery(
                "S1b_JsonPercentileBitmapBuildAgg",
                mode,
                checkpointDir,
                cfg -> {},
                (tEnv, feedReuse) -> registerBaseStreamTables(tEnv, feedReuse),
                "SELECT id, PERCENTILE(num, 0.5), "
                        + "JSON_OBJECTAGG(KEY v VALUE tag NULL ON NULL), "
                        + "JSON_OBJECTAGG(KEY v VALUE tag ABSENT ON NULL), "
                        + "JSON_ARRAYAGG(v NULL ON NULL), "
                        + "JSON_ARRAYAGG(v ABSENT ON NULL), "
                        + "BITMAP_TO_ARRAY(BITMAP_BUILD_AGG(num)), "
                        + "BITMAP_BUILD_CARDINALITY_AGG(num) "
                        + "FROM orders GROUP BY id",
                aggPtfLookup,
                obsMap);

        // S1c: Bitmap aggregate merge functions (BITMAP_AND/OR/XOR_AGG)
        runThreeWayQuery(
                "S1c_BitmapMergeAgg",
                mode,
                checkpointDir,
                cfg -> {},
                (tEnv, feedReuse) -> registerBaseStreamTables(tEnv, feedReuse),
                "SELECT id, "
                        + "BITMAP_TO_ARRAY(BITMAP_AND_AGG(BITMAP_BUILD(ARRAY[num, num + 1]))), "
                        + "BITMAP_AND_CARDINALITY_AGG(BITMAP_BUILD(ARRAY[num, num + 1])), "
                        + "BITMAP_TO_ARRAY(BITMAP_OR_AGG(BITMAP_BUILD(ARRAY[num]))), "
                        + "BITMAP_OR_CARDINALITY_AGG(BITMAP_BUILD(ARRAY[num])), "
                        + "BITMAP_TO_ARRAY(BITMAP_XOR_AGG(BITMAP_BUILD(ARRAY[num]))), "
                        + "BITMAP_XOR_CARDINALITY_AGG(BITMAP_BUILD(ARRAY[num])) "
                        + "FROM orders GROUP BY id",
                aggPtfLookup,
                obsMap);

        // S2: Two-stage MiniBatch + Expand + IncrementalGroupAggregate (COUNT DISTINCT)
        runThreeWayQuery(
                "S2_MiniBatchTwoPhaseAndIncrementalAgg",
                mode,
                checkpointDir,
                cfg -> {
                    cfg.set(ExecutionConfigOptions.TABLE_EXEC_MINIBATCH_ENABLED, true);
                    cfg.set(
                            ExecutionConfigOptions.TABLE_EXEC_MINIBATCH_ALLOW_LATENCY,
                            Duration.ofMillis(10));
                    cfg.set(ExecutionConfigOptions.TABLE_EXEC_MINIBATCH_SIZE, 2L);
                    cfg.setString(
                            OptimizerConfigOptions.TABLE_OPTIMIZER_AGG_PHASE_STRATEGY.key(),
                            "TWO_PHASE");
                    cfg.set(
                            OptimizerConfigOptions.TABLE_OPTIMIZER_DISTINCT_AGG_SPLIT_ENABLED,
                            true);
                },
                (tEnv, feedReuse) -> registerBaseStreamTables(tEnv, feedReuse),
                "SELECT id, COUNT(DISTINCT v), COUNT(DISTINCT tag), SUM(num) FROM orders GROUP BY id",
                aggPtfLookup,
                obsMap);

        // S3: WatermarkAssigner + Window TVF + Local/Global WindowAggregate + WindowRank +
        //     WindowDeduplicate + WindowJoin
        runThreeWayQuery(
                "S3a_WindowTvfAgg",
                mode,
                checkpointDir,
                cfg -> {},
                (tEnv, feedReuse) -> registerBaseStreamTables(tEnv, feedReuse),
                "SELECT id, window_start, window_end, COUNT(v), SUM(num) "
                        + "FROM TABLE(TUMBLE(TABLE orders_wm, DESCRIPTOR(rt), INTERVAL '5' SECOND)) "
                        + "GROUP BY id, window_start, window_end",
                aggPtfLookup,
                obsMap);

        runThreeWayQuery(
                "S3b_WindowRank",
                mode,
                checkpointDir,
                cfg -> {},
                (tEnv, feedReuse) -> registerBaseStreamTables(tEnv, feedReuse),
                "SELECT id, v, rn FROM ("
                        + "SELECT id, v, window_start, window_end, "
                        + "ROW_NUMBER() OVER (PARTITION BY window_start, window_end, id ORDER BY num DESC) AS rn "
                        + "FROM TABLE(TUMBLE(TABLE orders_wm, DESCRIPTOR(rt), INTERVAL '5' SECOND))"
                        + ") WHERE rn <= 2",
                aggPtfLookup,
                obsMap);

        runThreeWayQuery(
                "S3c_WindowDeduplicate",
                mode,
                checkpointDir,
                cfg -> {},
                (tEnv, feedReuse) -> registerBaseStreamTables(tEnv, feedReuse),
                "SELECT id, v, window_start, window_end FROM ("
                        + "SELECT id, v, window_start, window_end, "
                        + "ROW_NUMBER() OVER (PARTITION BY window_start, window_end, id ORDER BY rt ASC) AS rn "
                        + "FROM TABLE(TUMBLE(TABLE orders_wm, DESCRIPTOR(rt), INTERVAL '5' SECOND))"
                        + ") WHERE rn = 1",
                aggPtfLookup,
                obsMap);

        runThreeWayQuery(
                "S3d_WindowJoin",
                mode,
                checkpointDir,
                cfg -> {},
                (tEnv, feedReuse) -> registerBaseStreamTables(tEnv, feedReuse),
                "SELECT L.id, L.cnt, R.label FROM ("
                        + "SELECT id, COUNT(v) AS cnt, window_start, window_end "
                        + "FROM TABLE(TUMBLE(TABLE orders_wm, DESCRIPTOR(rt), INTERVAL '5' SECOND)) "
                        + "GROUP BY id, window_start, window_end"
                        + ") AS L JOIN ("
                        + "SELECT id, MAX(tag) AS label, window_start, window_end "
                        + "FROM TABLE(TUMBLE(TABLE right_wm, DESCRIPTOR(rt), INTERVAL '5' SECOND)) "
                        + "GROUP BY id, window_start, window_end"
                        + ") AS R ON L.id = R.id AND L.window_start = R.window_start AND L.window_end = R.window_end",
                aggPtfLookup,
                obsMap);

        // S4: Deduplicate keep-last-row processing-time witness
        runThreeWayQuery(
                "S4_DeduplicateKeepLastRowProcTimeWitness",
                mode,
                checkpointDir,
                cfg -> {},
                (tEnv, feedReuse) -> registerDedupWitnessTable(tEnv, feedReuse),
                "SELECT id, v FROM ("
                        + "SELECT id, v, "
                        + "ROW_NUMBER() OVER (PARTITION BY id ORDER BY pt DESC) AS rn "
                        + "FROM dedup_src"
                        + ") WHERE rn = 1",
                aggPtfLookup,
                obsMap);

        // S5: OverAggregate + ARRAY_AGG OVER bounded ROWS witness (FLINK-40735)
        runThreeWayQuery(
                "S5a_OverAggregateStandard",
                mode,
                checkpointDir,
                cfg -> {},
                (tEnv, feedReuse) -> registerBaseStreamTables(tEnv, feedReuse),
                "SELECT id, FIRST_VALUE(v) OVER w, LAST_VALUE(v) OVER w, COUNT(num) OVER w "
                        + "FROM orders_wm "
                        + "WINDOW w AS (PARTITION BY id ORDER BY rt ROWS BETWEEN 1 PRECEDING AND CURRENT ROW)",
                aggPtfLookup,
                obsMap);

        runThreeWayQuery(
                "S5a2_OverLag",
                mode,
                checkpointDir,
                cfg -> {},
                (tEnv, feedReuse) -> registerBaseStreamTables(tEnv, feedReuse),
                "SELECT id, LAG(v, 1) OVER (PARTITION BY id ORDER BY rt) FROM orders_wm",
                aggPtfLookup,
                obsMap);

        runThreeWayQuery(
                "S5b_OverArrayAggWitness",
                mode,
                checkpointDir,
                cfg -> {},
                (tEnv, feedReuse) -> registerBaseStreamTables(tEnv, feedReuse),
                "SELECT id, ARRAY_AGG(v) OVER ("
                        + "PARTITION BY id ORDER BY rt ROWS BETWEEN 1 PRECEDING AND CURRENT ROW"
                        + ") FROM orders_wm",
                aggPtfLookup,
                obsMap);

        // S6: Rank, Limit, SortLimit, TemporalSort, Values, Union
        runThreeWayQuery(
                "S6a_RankAndUnionAndValues",
                mode,
                checkpointDir,
                cfg -> {},
                (tEnv, feedReuse) -> registerBaseStreamTables(tEnv, feedReuse),
                "SELECT id, v, rn FROM ("
                        + "SELECT id, v, ROW_NUMBER() OVER (PARTITION BY id ORDER BY num DESC) AS rn "
                        + "FROM (SELECT id, v, num FROM orders UNION ALL SELECT 1, 'val_const', 5)"
                        + ") WHERE rn <= 2",
                aggPtfLookup,
                obsMap);

        runThreeWayQuery(
                "S6b_Limit",
                mode,
                checkpointDir,
                cfg -> {},
                (tEnv, feedReuse) -> registerBaseStreamTables(tEnv, feedReuse),
                "SELECT id, v FROM orders LIMIT 3",
                aggPtfLookup,
                obsMap);

        runThreeWayQuery(
                "S6c_SortLimit",
                mode,
                checkpointDir,
                cfg -> {},
                (tEnv, feedReuse) -> registerBaseStreamTables(tEnv, feedReuse),
                "SELECT id, v, num FROM orders ORDER BY num DESC LIMIT 3",
                aggPtfLookup,
                obsMap);

        runThreeWayQuery(
                "S6d_TemporalSort",
                mode,
                checkpointDir,
                cfg -> {},
                (tEnv, feedReuse) -> registerBaseStreamTables(tEnv, feedReuse),
                "SELECT id, v FROM orders_wm ORDER BY rt ASC",
                aggPtfLookup,
                obsMap);

        // S7: Regular Join, IntervalJoin, ChangelogNormalize, TemporalJoin, LateralSnapshotJoin
        runThreeWayQuery(
                "S7a_RegularJoin",
                mode,
                checkpointDir,
                cfg -> {},
                (tEnv, feedReuse) -> registerBaseStreamTables(tEnv, feedReuse),
                "SELECT o.id, o.v, r.tag FROM orders AS o JOIN right_tbl AS r ON o.id = r.id",
                aggPtfLookup,
                obsMap);

        runThreeWayQuery(
                "S7b_IntervalJoin",
                mode,
                checkpointDir,
                cfg -> {},
                (tEnv, feedReuse) -> registerBaseStreamTables(tEnv, feedReuse),
                "SELECT o.id, o.v, r.tag FROM orders_wm AS o JOIN right_wm AS r "
                        + "ON o.id = r.id AND o.rt BETWEEN r.rt - INTERVAL '2' SECOND AND r.rt + INTERVAL '2' SECOND",
                aggPtfLookup,
                obsMap);

        runThreeWayQuery(
                "S7c_UpsertChangelogNormalize",
                mode,
                checkpointDir,
                cfg -> {},
                (tEnv, feedReuse) -> registerBaseStreamTables(tEnv, feedReuse),
                "SELECT id, COUNT(rate) FROM upsert_no_wm GROUP BY id",
                aggPtfLookup,
                obsMap);

        runThreeWayQuery(
                "S7d_TemporalJoin",
                mode,
                checkpointDir,
                cfg -> {},
                (tEnv, feedReuse) -> registerBaseStreamTables(tEnv, feedReuse),
                "SELECT o.id, o.v, u.rate FROM orders_wm AS o "
                        + "JOIN upsert_rates FOR SYSTEM_TIME AS OF o.rt AS u ON o.id = u.id",
                aggPtfLookup,
                obsMap);

        runThreeWayQuery(
                "S7e_LateralSnapshotJoin",
                mode,
                checkpointDir,
                cfg -> {},
                (tEnv, feedReuse) -> registerBaseStreamTables(tEnv, feedReuse),
                "SELECT o.id, s.rate FROM orders_wm AS o "
                        + "JOIN LATERAL SNAPSHOT("
                        + "input => TABLE upsert_rates, "
                        + "on_time => DESCRIPTOR(rt), "
                        + "load_completed_time => CAST(TIMESTAMP '2024-01-01 00:00:03' AS TIMESTAMP_LTZ(3))"
                        + ") AS s ON o.id = s.id",
                aggPtfLookup,
                obsMap);

        // S8: Correlate (UNNEST + TableFunction.finish() post-WHERE witness) & LookupJoin (cached +
        //     keyed changelog FLINK-41763)
        runThreeWayQuery(
                "S8a_CorrelateFinishPostFilterWitness",
                mode,
                checkpointDir,
                cfg -> {},
                (tEnv, feedReuse) -> {
                    registerBaseStreamTables(tEnv, feedReuse);
                    tEnv.createTemporarySystemFunction(
                            "FinishCountUdtf", FinishCountTableFunction.class);
                },
                "SELECT a.id, a.v, b.cnt FROM "
                        + "(SELECT id, v FROM orders WHERE id = 1) AS a, "
                        + "LATERAL TABLE(FinishCountUdtf(a.id)) AS b(cnt)",
                aggPtfLookup,
                obsMap);

        runThreeWayQuery(
                "S8b_AppendCachedLookupJoin",
                mode,
                checkpointDir,
                cfg -> {},
                (tEnv, feedReuse) -> registerBaseStreamTables(tEnv, feedReuse),
                "SELECT o.id, o.v, d.dname FROM orders AS o "
                        + "JOIN dim_cached FOR SYSTEM_TIME AS OF o.pt AS d ON o.id = d.id",
                aggPtfLookup,
                obsMap);

        runThreeWayQuery(
                "S8c_KeyedChangelogLookupJoinWitness",
                mode,
                checkpointDir,
                cfg ->
                        cfg.set(
                                OptimizerConfigOptions
                                        .TABLE_OPTIMIZER_NONDETERMINISTIC_UPDATE_STRATEGY,
                                OptimizerConfigOptions.NonDeterministicUpdateStrategy.TRY_RESOLVE),
                (tEnv, feedReuse) -> registerBaseStreamTables(tEnv, feedReuse),
                "UPSERT_PK:SELECT g.id, g.max_v, d.dname FROM ("
                        + "SELECT id, MAX(v) AS max_v, PROCTIME() AS pt FROM orders GROUP BY id"
                        + ") AS g JOIN dim_cached FOR SYSTEM_TIME AS OF g.pt AS d ON g.id = d.id",
                aggPtfLookup,
                obsMap);

        // S9: MatchRecognize, ProcessTableFunctions (PassThroughPtf, TO_CHANGELOG,
        //     FROM_CHANGELOG, TO_APPEND, DEDUPLICATE), GroupWindowAggregate, and upsert sink
        runThreeWayQuery(
                "S9a_MatchRecognize",
                mode,
                checkpointDir,
                cfg -> {},
                (tEnv, feedReuse) -> registerBaseStreamTables(tEnv, feedReuse),
                "SELECT * FROM orders_wm MATCH_RECOGNIZE ("
                        + "PARTITION BY id "
                        + "ORDER BY rt "
                        + "MEASURES A.num AS start_num, B.num AS next_num "
                        + "ONE ROW PER MATCH "
                        + "AFTER MATCH SKIP PAST LAST ROW "
                        + "PATTERN (A B) "
                        + "DEFINE A AS A.num >= 1, B AS B.num > A.num"
                        + ")",
                aggPtfLookup,
                obsMap);

        runThreeWayQuery(
                "S9b_ProcessTableFunctions",
                mode,
                checkpointDir,
                cfg -> {},
                (tEnv, feedReuse) -> {
                    registerBaseStreamTables(tEnv, feedReuse);
                    tEnv.createTemporarySystemFunction("PassThroughPtf", PassThroughPtf.class);
                },
                "SELECT * FROM PassThroughPtf(input => TABLE orders_simple)",
                aggPtfLookup,
                obsMap);

        runThreeWayQuery(
                "S9c_ToChangelogPtf",
                mode,
                checkpointDir,
                cfg -> {},
                (tEnv, feedReuse) -> registerBaseStreamTables(tEnv, feedReuse),
                "SELECT op, id, rate FROM TO_CHANGELOG(input => TABLE upsert_no_wm)",
                aggPtfLookup,
                obsMap);

        runThreeWayQuery(
                "S9d_FromChangelogPtf",
                mode,
                checkpointDir,
                cfg -> {},
                (tEnv, feedReuse) -> registerBaseStreamTables(tEnv, feedReuse),
                "SELECT * FROM FROM_CHANGELOG(input => TABLE cdc_orders)",
                aggPtfLookup,
                obsMap);

        runThreeWayQuery(
                "S9e_ToAppendChangelogFilterPtf",
                mode,
                checkpointDir,
                cfg -> {},
                (tEnv, feedReuse) -> registerBaseStreamTables(tEnv, feedReuse),
                "SELECT id, rate FROM TO_APPEND(input => TABLE upsert_no_wm)",
                aggPtfLookup,
                obsMap);

        runThreeWayQuery(
                "S9f_DeduplicatePtf",
                mode,
                checkpointDir,
                cfg -> {},
                (tEnv, feedReuse) -> registerBaseStreamTables(tEnv, feedReuse),
                "SELECT id, v, num FROM DEDUPLICATE("
                        + "input => TABLE orders PARTITION BY id, "
                        + "keep => 'first', "
                        + "state_ttl => INTERVAL '5' MINUTES)",
                aggPtfLookup,
                obsMap);

        runThreeWayQuery(
                "S9g_LegacyGroupWindowAggregate",
                mode,
                checkpointDir,
                cfg -> {},
                (tEnv, feedReuse) -> registerBaseStreamTables(tEnv, feedReuse),
                "SELECT id, TUMBLE_START(rt, INTERVAL '5' SECOND), COUNT(v), SUM(num) "
                        + "FROM orders_wm GROUP BY id, TUMBLE(rt, INTERVAL '5' SECOND)",
                aggPtfLookup,
                obsMap);

        runThreeWayQuery(
                "S9h_UpsertSinkAndDropUpdateBefore",
                mode,
                checkpointDir,
                cfg -> {},
                (tEnv, feedReuse) -> registerBaseStreamTables(tEnv, feedReuse),
                "UPSERT_PK:SELECT id, MAX(v) AS max_v FROM orders GROUP BY id",
                aggPtfLookup,
                obsMap);
    }

    // -------------------------------------------------------------------------
    // Batch suite (BATCH_PIPELINED & BATCH_FUSED_OFCG)
    // -------------------------------------------------------------------------

    private static void runBatchSuite(
            ExecutionMode mode,
            Map<String, String> aggPtfLookup,
            Map<String, MutableObservation> obsMap)
            throws Exception {
        boolean ofcg = mode == ExecutionMode.BATCH_FUSED_OFCG;
        Consumer<Configuration> baseBatchCfg =
                cfg -> {
                    cfg.set(BatchExecutionOptions.ADAPTIVE_AUTO_PARALLELISM_ENABLED, Boolean.FALSE);
                    cfg.set(
                            OptimizerConfigOptions.TABLE_OPTIMIZER_ADAPTIVE_BROADCAST_JOIN_STRATEGY,
                            OptimizerConfigOptions.AdaptiveBroadcastJoinStrategy.NONE);
                    cfg.set(
                            OptimizerConfigOptions
                                    .TABLE_OPTIMIZER_ADAPTIVE_SKEWED_JOIN_OPTIMIZATION_STRATEGY,
                            OptimizerConfigOptions.AdaptiveSkewedJoinOptimizationStrategy.NONE);
                    cfg.set(
                            ExecutionConfigOptions.TABLE_EXEC_OPERATOR_FUSION_CODEGEN_ENABLED,
                            ofcg);
                };

        // B1: Calc + HashAggregate + Expand + Values + Union
        runThreeWayQuery(
                "B1a_HashAggregateAndExpand",
                mode,
                null,
                baseBatchCfg,
                (tEnv, feedReuse) -> registerBaseBatchTables(tEnv, feedReuse),
                "SELECT id, COUNT(DISTINCT v), COUNT(DISTINCT tag), SUM(num), AVG(num), MIN(v), MAX(v) "
                        + "FROM (SELECT id, v, tag, num FROM batch_orders UNION ALL SELECT 1, 'v_const', 't', 3) "
                        + "GROUP BY id",
                aggPtfLookup,
                obsMap);

        // B1b: SortAggregate clean + B1c: ARRAY_AGG(BYTES) witness (FLINK-42168)
        runThreeWayQuery(
                "B1b_SortAggregateClean",
                mode,
                null,
                cfg -> {
                    baseBatchCfg.accept(cfg);
                    cfg.set(ExecutionConfigOptions.TABLE_EXEC_DISABLED_OPERATORS, "HashAgg");
                },
                (tEnv, feedReuse) -> registerBaseBatchTables(tEnv, feedReuse),
                "SELECT id, COUNT(v), LISTAGG(v, ','), SUM(num) FROM batch_orders GROUP BY id",
                aggPtfLookup,
                obsMap);

        runThreeWayQuery(
                "B1c_BatchArrayAggBytesWitness",
                mode,
                null,
                cfg -> {
                    baseBatchCfg.accept(cfg);
                    cfg.set(ExecutionConfigOptions.TABLE_EXEC_DISABLED_OPERATORS, "HashAgg");
                },
                (tEnv, feedReuse) -> registerBatchBytesReuseWitnessTable(tEnv, feedReuse),
                "SELECT ARRAY_AGG(payload) FROM batch_bytes_witness",
                aggPtfLookup,
                obsMap);

        // B2: HashJoin, SortMergeJoin, NestedLoopJoin, 3-way MultipleInput + 2-Sink OFCG Diamond
        runThreeWayQuery(
                "B2a_ThreeWayHashJoinMultipleInput",
                mode,
                null,
                baseBatchCfg,
                (tEnv, feedReuse) -> registerBaseBatchTables(tEnv, feedReuse),
                "SELECT o.id, o.v, r.tag, r2.tag FROM batch_orders AS o "
                        + "JOIN batch_right AS r ON o.id = r.id "
                        + "JOIN batch_right2 AS r2 ON o.id = r2.id",
                aggPtfLookup,
                obsMap);

        runThreeWayQuery(
                "B2b_SortMergeJoin",
                mode,
                null,
                cfg -> {
                    baseBatchCfg.accept(cfg);
                    cfg.set(
                            ExecutionConfigOptions.TABLE_EXEC_DISABLED_OPERATORS,
                            "HashJoin,NestedLoopJoin");
                    cfg.set(
                            OptimizerConfigOptions.TABLE_OPTIMIZER_ADAPTIVE_BROADCAST_JOIN_STRATEGY,
                            OptimizerConfigOptions.AdaptiveBroadcastJoinStrategy.NONE);
                    cfg.set(
                            OptimizerConfigOptions
                                    .TABLE_OPTIMIZER_ADAPTIVE_SKEWED_JOIN_OPTIMIZATION_STRATEGY,
                            OptimizerConfigOptions.AdaptiveSkewedJoinOptimizationStrategy.NONE);
                },
                (tEnv, feedReuse) -> registerBaseBatchTables(tEnv, feedReuse),
                "SELECT o.id, o.v, r.tag FROM batch_orders AS o JOIN batch_right AS r ON o.id = r.id",
                aggPtfLookup,
                obsMap);

        runThreeWayQuery(
                "B2c_NestedLoopJoin",
                mode,
                null,
                cfg -> {
                    baseBatchCfg.accept(cfg);
                    cfg.set(
                            ExecutionConfigOptions.TABLE_EXEC_DISABLED_OPERATORS,
                            "HashJoin,SortMergeJoin");
                },
                (tEnv, feedReuse) -> registerBaseBatchTables(tEnv, feedReuse),
                "SELECT o.id, o.v, r.tag FROM batch_orders AS o JOIN batch_right AS r ON o.id = r.id AND o.num >= 1",
                aggPtfLookup,
                obsMap);

        // B2d: Two-sink StatementSet diamond to test shared output row under OFCG fusion
        runTwoSinkBatchDiamond(mode, baseBatchCfg, obsMap);

        // B3: Sort, Limit, SortLimit, Rank, OverAggregate, WindowTableFunction,
        //     SortWindowAggregate, Correlate (finish() post-WHERE witness), and LookupJoin
        runThreeWayQuery(
                "B3a_Sort",
                mode,
                null,
                baseBatchCfg,
                (tEnv, feedReuse) -> registerBaseBatchTables(tEnv, feedReuse),
                "SELECT id, v, num FROM batch_orders ORDER BY id ASC, num DESC",
                aggPtfLookup,
                obsMap);

        runThreeWayQuery(
                "B3b_Limit",
                mode,
                null,
                baseBatchCfg,
                (tEnv, feedReuse) -> registerBaseBatchTables(tEnv, feedReuse),
                "SELECT id, v FROM batch_orders LIMIT 3",
                aggPtfLookup,
                obsMap);

        runThreeWayQuery(
                "B3c_SortLimit",
                mode,
                null,
                baseBatchCfg,
                (tEnv, feedReuse) -> registerBaseBatchTables(tEnv, feedReuse),
                "SELECT id, v, num FROM batch_orders ORDER BY num DESC, id ASC LIMIT 3",
                aggPtfLookup,
                obsMap);

        runThreeWayQuery(
                "B3d_BatchRank",
                mode,
                null,
                baseBatchCfg,
                (tEnv, feedReuse) -> registerBaseBatchTables(tEnv, feedReuse),
                "SELECT id, v, rk FROM ("
                        + "SELECT id, v, "
                        + "RANK() OVER (PARTITION BY id ORDER BY num DESC) AS rk "
                        + "FROM batch_orders"
                        + ") WHERE rk <= 2",
                aggPtfLookup,
                obsMap);

        runThreeWayQuery(
                "B3d2_BatchOverAggregate",
                mode,
                null,
                baseBatchCfg,
                (tEnv, feedReuse) -> registerBaseBatchTables(tEnv, feedReuse),
                "SELECT id, v, "
                        + "LAG(v, 1) OVER (PARTITION BY id ORDER BY num DESC) AS prev_v, "
                        + "LEAD(v, 1) OVER (PARTITION BY id ORDER BY num DESC) AS next_v "
                        + "FROM batch_orders",
                aggPtfLookup,
                obsMap);

        runThreeWayQuery(
                "B3e_WindowTvfAndHashWindowAgg",
                mode,
                null,
                baseBatchCfg,
                (tEnv, feedReuse) -> registerBaseBatchTables(tEnv, feedReuse),
                "SELECT id, window_start, window_end, COUNT(v), SUM(num) "
                        + "FROM TABLE(TUMBLE(TABLE batch_orders, DESCRIPTOR(ts), INTERVAL '5' SECOND)) "
                        + "GROUP BY id, window_start, window_end",
                aggPtfLookup,
                obsMap);

        // Legacy GROUP BY TUMBLE(...) exercises BatchExecSortWindowAggregate.
        runThreeWayQuery(
                "B3e2_LegacyGroupWindowHashAndSortAgg",
                mode,
                null,
                baseBatchCfg,
                (tEnv, feedReuse) -> registerBaseBatchTables(tEnv, feedReuse),
                "SELECT id, TUMBLE_START(ts, INTERVAL '5' SECOND), COUNT(v), LISTAGG(v, ',') "
                        + "FROM batch_orders GROUP BY id, TUMBLE(ts, INTERVAL '5' SECOND)",
                aggPtfLookup,
                obsMap);

        runThreeWayQuery(
                "B3f_CorrelateFinishPostFilterWitness",
                mode,
                null,
                baseBatchCfg,
                (tEnv, feedReuse) -> {
                    registerBaseBatchTables(tEnv, feedReuse);
                    tEnv.createTemporarySystemFunction(
                            "FinishCountUdtf", FinishCountTableFunction.class);
                },
                "SELECT a.id, a.v, b.cnt FROM "
                        + "(SELECT id, v FROM batch_orders WHERE id = 1) AS a, "
                        + "LATERAL TABLE(FinishCountUdtf(a.id)) AS b(cnt)",
                aggPtfLookup,
                obsMap);

        runThreeWayQuery(
                "B3g_BatchLookupJoin",
                mode,
                null,
                baseBatchCfg,
                (tEnv, feedReuse) -> registerBaseBatchTables(tEnv, feedReuse),
                "SELECT o.id, o.v, d.dname FROM ("
                        + "SELECT id, v, PROCTIME() AS pt FROM batch_orders"
                        + ") AS o JOIN batch_dim FOR SYSTEM_TIME AS OF o.pt AS d ON o.id = d.id",
                aggPtfLookup,
                obsMap);
    }

    // -------------------------------------------------------------------------
    // Three-way execution engine: Run A (Guarded Reuse), Run B (Copying Ref), Run C (User Default)
    // -------------------------------------------------------------------------

    @FunctionalInterface
    private interface TableRegistrar {
        void register(StreamTableEnvironment tEnv, boolean feedReusedInputs);
    }

    private static void runThreeWayQuery(
            String queryId,
            ExecutionMode mode,
            @Nullable Path checkpointDir,
            Consumer<Configuration> extraConfig,
            TableRegistrar registrar,
            String sql,
            Map<String, String> aggPtfLookup,
            Map<String, MutableObservation> obsMap)
            throws Exception {
        boolean isStreaming =
                mode == ExecutionMode.STREAM_HEAP || mode == ExecutionMode.STREAM_SERIALIZING;

        // Run B (copying reference): disables object reuse and uses RocksDB in streaming so
        // heap state aliasing cannot corrupt the reference output.
        SingleRunResult refRun =
                executeSingleSqlRun(
                        queryId + "_RefB",
                        isStreaming,
                        false,
                        isStreaming ? "rocksdb" : null,
                        checkpointDir,
                        extraConfig,
                        registrar,
                        false,
                        false,
                        sql,
                        aggPtfLookup);
        if (refRun.failure != null) {
            throw new AssertionError(
                    "Copying Reference Run B failed for " + queryId + " (" + mode + "): " + sql,
                    refRun.failure);
        }

        // Run C (mode default): disables object reuse in streaming and enables it in batch.
        String stateBackendForMode =
                mode == ExecutionMode.STREAM_SERIALIZING
                        ? "rocksdb"
                        : (mode == ExecutionMode.STREAM_HEAP ? "hashmap" : null);
        SingleRunResult userDefaultRun =
                executeSingleSqlRun(
                        queryId + "_DefaultC",
                        isStreaming,
                        !isStreaming,
                        stateBackendForMode,
                        checkpointDir,
                        extraConfig,
                        registrar,
                        !isStreaming,
                        false,
                        sql,
                        aggPtfLookup);

        boolean compareMaterialized =
                queryId.contains("MiniBatch") || queryId.contains("RankAndUnion");
        boolean defaultMismatch =
                refRun.failure == null
                        && (userDefaultRun.failure != null
                                || !resultsMatch(
                                        refRun.collectedRows,
                                        userDefaultRun.collectedRows,
                                        compareMaterialized));

        // Run A (guarded reuse): enables object reuse with ReusingInputFeeder,
        // ObjectReuseGuard, and freed-segment trapping.
        SingleRunResult guardedRun =
                executeSingleSqlRun(
                        queryId + "_GuardedA",
                        isStreaming,
                        true,
                        stateBackendForMode,
                        checkpointDir,
                        extraConfig,
                        registrar,
                        true,
                        true,
                        sql,
                        aggPtfLookup);

        boolean guardOutputMismatch =
                refRun.failure == null
                        && (guardedRun.failure != null
                                || !resultsMatch(
                                        refRun.collectedRows,
                                        guardedRun.collectedRows,
                                        compareMaterialized));

        mergeObservationsFromRun(
                queryId, mode, guardedRun, guardOutputMismatch, defaultMismatch, obsMap);
    }

    private static final class SingleRunResult {
        final Set<String> translatedExecNodes;
        final Set<String> leafAndExchangeNodes;
        final Set<String> attributedAggPtfFunctions;
        final List<BinaryRowData> collectedRows;
        final Map<String, Long> reusedRecordsByExecNode;
        final Map<String, List<String>> violationsByExecNode;
        final List<String> unattributedViolations;
        @Nullable final Throwable failure;

        SingleRunResult(
                Set<String> translatedExecNodes,
                Set<String> leafAndExchangeNodes,
                Set<String> attributedAggPtfFunctions,
                List<BinaryRowData> collectedRows,
                Map<String, Long> reusedRecordsByExecNode,
                Map<String, List<String>> violationsByExecNode,
                List<String> unattributedViolations,
                @Nullable Throwable failure) {
            this.translatedExecNodes = translatedExecNodes;
            this.leafAndExchangeNodes = leafAndExchangeNodes;
            this.attributedAggPtfFunctions = attributedAggPtfFunctions;
            this.collectedRows = collectedRows;
            this.reusedRecordsByExecNode = reusedRecordsByExecNode;
            this.violationsByExecNode = violationsByExecNode;
            this.unattributedViolations = unattributedViolations;
            this.failure = failure;
        }
    }

    private static SingleRunResult executeSingleSqlRun(
            String runLabel,
            boolean isStreaming,
            boolean objectReuse,
            @Nullable String stateBackend,
            @Nullable Path checkpointDir,
            Consumer<Configuration> extraConfig,
            TableRegistrar registrar,
            boolean feedReusedInputs,
            boolean installGuard,
            String sql,
            Map<String, String> aggPtfLookup) {
        Configuration envConf = new Configuration();
        envConf.set(PipelineOptions.OBJECT_REUSE, objectReuse);
        envConf.set(RestartStrategyOptions.RESTART_STRATEGY, "none");
        envConf.set(
                ExecutionOptions.RUNTIME_MODE,
                isStreaming
                        ? org.apache.flink.api.common.RuntimeExecutionMode.STREAMING
                        : org.apache.flink.api.common.RuntimeExecutionMode.BATCH);
        if (stateBackend != null) {
            envConf.set(StateBackendOptions.STATE_BACKEND, stateBackend);
            if (checkpointDir != null) {
                envConf.set(
                        CheckpointingOptions.CHECKPOINTS_DIRECTORY,
                        checkpointDir.toUri().toString());
            }
        }
        StreamExecutionEnvironment execEnv =
                StreamExecutionEnvironment.getExecutionEnvironment(envConf);
        execEnv.setParallelism(1);
        if (objectReuse) {
            execEnv.getConfig().enableObjectReuse();
        } else {
            execEnv.getConfig().disableObjectReuse();
        }

        EnvironmentSettings settings =
                isStreaming
                        ? EnvironmentSettings.newInstance().inStreamingMode().build()
                        : EnvironmentSettings.newInstance().inBatchMode().build();
        StreamTableEnvironment tEnv = StreamTableEnvironment.create(execEnv, settings);
        Configuration tableConf = tEnv.getConfig().getConfiguration();
        tableConf.set(PipelineOptions.OBJECT_REUSE, objectReuse);
        extraConfig.accept(tableConf);

        registrar.register(tEnv, feedReusedInputs);

        PlannerBase planner = (PlannerBase) ((TableEnvironmentImpl) tEnv).getPlanner();
        Set<String> translatedExecNodes = new LinkedHashSet<>();
        Set<String> leafAndExchangeNodes = new LinkedHashSet<>();
        Map<String, Set<String>> multipleInputMembers = new LinkedHashMap<>();
        Set<String> attributedFunctions = new LinkedHashSet<>();

        String sinkId = "sink_" + UUID.randomUUID().toString().replace('-', '_');
        SINK_RESULTS.put(sinkId, Collections.synchronizedList(new ArrayList<>()));

        ReuseTraceRecorder recorder =
                new ReuseTraceRecorder(installGuard ? GuardMode.TRACE : GuardMode.OFF);
        ObjectReuseGuard guard = installGuard ? ObjectReuseGuard.install(recorder, true) : null;
        Throwable failure = null;
        boolean upsertPkSink = sql.startsWith("UPSERT_PK:");
        String effectiveSql = upsertPkSink ? sql.substring("UPSERT_PK:".length()) : sql;
        try {
            Table queryTable = tEnv.sqlQuery(effectiveSql);
            RowType outRowType =
                    (RowType)
                            queryTable.getResolvedSchema().toPhysicalRowDataType().getLogicalType();
            registerCollectingSink(tEnv, sinkId, queryTable, outRowType, upsertPkSink);

            TablePipeline pipeline = queryTable.insertInto(sinkId);
            ModifyOperation modifyOp = extractModifyOperation(pipeline);

            // Inspect RelNode for AGGREGATE and PROCESS_TABLE functions
            RelNode rel = planner.translateToRel(modifyOp);
            collectAggAndPtfFunctions(rel, aggPtfLookup, attributedFunctions);

            // Build ExecNodeGraph, tag every ExecNode's Transformation with [ExecNode=<Class>],
            // and translate to transformations
            List<RelNode> optimized =
                    JavaConverters.seqAsJavaList(
                            planner.optimize(
                                    JavaConverters.asScalaBuffer(Collections.singletonList(rel))
                                            .toSeq()));
            ExecNodeGraph execGraph =
                    planner.translateToExecNodeGraph(
                            JavaConverters.asScalaBuffer(optimized).toSeq(), false);

            Set<ExecNode<?>> visitedNodes = Collections.newSetFromMap(new IdentityHashMap<>());
            Set<Transformation<?>> taggedTransforms =
                    Collections.newSetFromMap(new IdentityHashMap<>());
            for (ExecNode<?> root : execGraph.getRootNodes()) {
                translateAndTagExecNode(
                        root,
                        planner,
                        visitedNodes,
                        taggedTransforms,
                        translatedExecNodes,
                        leafAndExchangeNodes,
                        multipleInputMembers);
            }

            List<Transformation<?>> transformations = planner.translateToPlan(execGraph);
            StreamGraph streamGraph = planner.getExecEnv().generateStreamGraph(transformations);
            if (!objectReuse) {
                streamGraph.getExecutionConfig().disableObjectReuse();
            } else {
                streamGraph.getExecutionConfig().enableObjectReuse();
            }
            JobExecutionResult res = execEnv.execute(streamGraph);
            assertThat(res).isNotNull();
        } catch (Throwable t) {
            failure = t;
        } finally {
            if (guard != null) {
                guard.close();
            }
        }

        List<BinaryRowData> rows =
                new ArrayList<>(SINK_RESULTS.getOrDefault(sinkId, Collections.emptyList()));
        SINK_RESULTS.remove(sinkId);

        Map<String, Long> reusedByNode = new LinkedHashMap<>();
        Map<String, List<String>> violationsByNode = new LinkedHashMap<>();
        List<String> unattributedViolations = new ArrayList<>();

        if (installGuard) {
            long maxDownstreamReused = 0L;
            for (Map.Entry<String, ExerciseStats> e : recorder.getExerciseByKey().entrySet()) {
                long r = e.getValue().getReusedRecordsSeen();
                maxDownstreamReused = Math.max(maxDownstreamReused, r);
                String node = parseExecNodeTag(e.getKey());
                if (node != null) {
                    reusedByNode.merge(node, r, Long::sum);
                }
            }
            for (String leafOrEx : leafAndExchangeNodes) {
                reusedByNode.merge(leafOrEx, maxDownstreamReused, Math::max);
            }
            for (Map.Entry<String, Set<String>> mi : multipleInputMembers.entrySet()) {
                long fusedCredit = reusedByNode.getOrDefault(mi.getKey(), 0L);
                if (fusedCredit >= 2L) {
                    for (String member : mi.getValue()) {
                        reusedByNode.merge(member, fusedCredit, Math::max);
                    }
                }
            }

            for (ViolationRecord v : recorder.getViolations()) {
                String vStr = v.toString();
                String node = parseExecNodeTag(vStr);
                if (node == null) {
                    node = inferExecNodeFromOperatorKey(vStr, translatedExecNodes);
                }
                if (node != null) {
                    violationsByNode.computeIfAbsent(node, k -> new ArrayList<>()).add(vStr);
                } else {
                    unattributedViolations.add(vStr);
                }
            }
        }

        return new SingleRunResult(
                translatedExecNodes,
                leafAndExchangeNodes,
                attributedFunctions,
                rows,
                reusedByNode,
                violationsByNode,
                unattributedViolations,
                failure);
    }

    private static void runTwoSinkBatchDiamond(
            ExecutionMode mode,
            Consumer<Configuration> baseBatchCfg,
            Map<String, MutableObservation> obsMap) {
        Configuration envConf = new Configuration();
        envConf.set(PipelineOptions.OBJECT_REUSE, true);
        envConf.set(
                ExecutionOptions.RUNTIME_MODE,
                org.apache.flink.api.common.RuntimeExecutionMode.BATCH);
        StreamExecutionEnvironment execEnv =
                StreamExecutionEnvironment.getExecutionEnvironment(envConf);
        execEnv.setParallelism(1);
        execEnv.getConfig().enableObjectReuse();

        StreamTableEnvironment tEnv =
                StreamTableEnvironment.create(
                        execEnv, EnvironmentSettings.newInstance().inBatchMode().build());
        baseBatchCfg.accept(tEnv.getConfig().getConfiguration());
        registerBaseBatchTables(tEnv, true);

        String sink1 = "diamond_s1_" + UUID.randomUUID().toString().replace('-', '_');
        String sink2 = "diamond_s2_" + UUID.randomUUID().toString().replace('-', '_');
        SINK_RESULTS.put(sink1, Collections.synchronizedList(new ArrayList<>()));
        SINK_RESULTS.put(sink2, Collections.synchronizedList(new ArrayList<>()));

        Table q1 = tEnv.sqlQuery("SELECT id, UPPER(v) FROM batch_orders WHERE num >= 1");
        Table q2 = tEnv.sqlQuery("SELECT id, LOWER(v) FROM batch_orders WHERE num >= 1");
        RowType rt1 = (RowType) q1.getResolvedSchema().toPhysicalRowDataType().getLogicalType();
        RowType rt2 = (RowType) q2.getResolvedSchema().toPhysicalRowDataType().getLogicalType();
        registerCollectingSink(tEnv, sink1, q1, rt1, false);
        registerCollectingSink(tEnv, sink2, q2, rt2, false);

        ReuseTraceRecorder recorder = new ReuseTraceRecorder(GuardMode.TRACE);
        try (ObjectReuseGuard ignored = ObjectReuseGuard.install(recorder, true)) {
            StatementSet stmtSet = tEnv.createStatementSet();
            stmtSet.addInsert(sink1, q1);
            stmtSet.addInsert(sink2, q2);
            stmtSet.execute().await();
        } catch (Exception e) {
            String target = OperatorTargetInventory.formatTarget("BatchExecCalc", mode);
            obsMap.get(target).guardViolations.add("Diamond failed: " + e.getMessage());
        } finally {
            List<BinaryRowData> r1 = SINK_RESULTS.remove(sink1);
            List<BinaryRowData> r2 = SINK_RESULTS.remove(sink2);
            assertThat(r1).hasSize(4);
            assertThat(r2).hasSize(4);
        }
    }

    private static void mergeObservationsFromRun(
            String queryId,
            ExecutionMode mode,
            SingleRunResult guardedRun,
            boolean guardOutputMismatch,
            boolean defaultMismatch,
            Map<String, MutableObservation> obsMap) {
        boolean isFunctionSpecificWitness = queryId.contains("ArrayAgg");
        for (String node : guardedRun.translatedExecNodes) {
            String targetKey = OperatorTargetInventory.formatTarget(node, mode);
            MutableObservation obs = obsMap.get(targetKey);
            if (obs == null) {
                continue;
            }
            long fed = guardedRun.reusedRecordsByExecNode.getOrDefault(node, 0L);
            obs.reusedRecordsFed += fed;

            if (!isFunctionSpecificWitness) {
                List<String> nodeViolations = guardedRun.violationsByExecNode.get(node);
                if (nodeViolations != null) {
                    obs.guardViolations.addAll(nodeViolations);
                }
            }
        }

        // Attribute query-level witness mismatches (Run C != Run B or Run A != Run B) to the
        // primary stateful/transforming ExecNode under test (unless the query is an isolated
        // aggregate-function witness like ArrayAggWitness)
        if (!isFunctionSpecificWitness
                && (defaultMismatch
                        || guardOutputMismatch
                        || !guardedRun.unattributedViolations.isEmpty())) {
            String primaryNode = pickPrimaryNonTrivialNode(guardedRun.translatedExecNodes);
            if (primaryNode != null) {
                String targetKey = OperatorTargetInventory.formatTarget(primaryNode, mode);
                MutableObservation obs = obsMap.get(targetKey);
                if (obs != null) {
                    if (defaultMismatch) {
                        obs.defaultSettingsFailed = true;
                    }
                    if (guardOutputMismatch) {
                        obs.guardViolations.add(
                                "["
                                        + queryId
                                        + "] Guarded Run A output/execution differed from Copying Reference Run B");
                    }
                    obs.guardViolations.addAll(guardedRun.unattributedViolations);
                }
            }
        }

        // Credit AGGREGATE & PROCESS_TABLE functions strictly from actual executing host ExecNodes
        long hostExecFed = 0L;
        List<String> safeHostViolations = new ArrayList<>();
        boolean hasKnownHeapUnsafeHost = false;
        for (String node : guardedRun.translatedExecNodes) {
            if (isAggOrPtfHostExecNode(node)) {
                hostExecFed =
                        Math.max(
                                hostExecFed,
                                guardedRun.reusedRecordsByExecNode.getOrDefault(node, 0L));
                if (mode == ExecutionMode.STREAM_HEAP
                        && ("StreamExecOverAggregate".equals(node)
                                || "StreamExecLateralSnapshotJoin".equals(node)
                                || "StreamExecWindowJoin".equals(node))) {
                    hasKnownHeapUnsafeHost = true;
                } else {
                    List<String> nv = guardedRun.violationsByExecNode.get(node);
                    if (nv != null) {
                        safeHostViolations.addAll(nv);
                    }
                }
            } else if (guardedRun.violationsByExecNode.containsKey(node)) {
                // Another upstream/downstream operator (e.g. StreamExecChangelogNormalize) failed
                hasKnownHeapUnsafeHost = true;
            }
        }

        for (String fnField : guardedRun.attributedAggPtfFunctions) {
            String fnTarget = OperatorTargetInventory.formatFunctionTarget(fnField);
            MutableObservation fObs = obsMap.get(fnTarget);
            if (fObs == null) {
                continue;
            }
            fObs.reusedRecordsFed += hostExecFed;
            if (isFunctionSpecificWitness) {
                if ("ARRAY_AGG".equals(fnField)) {
                    if (defaultMismatch) {
                        fObs.defaultSettingsFailed = true;
                    }
                    if (guardOutputMismatch
                            || defaultMismatch
                            || !guardedRun.violationsByExecNode.isEmpty()) {
                        fObs.guardViolations.add(
                                "[" + queryId + "] ARRAY_AGG state/accumulator aliasing violation");
                    }
                }
            } else if (!hasKnownHeapUnsafeHost) {
                fObs.guardViolations.addAll(safeHostViolations);
                if (defaultMismatch) {
                    fObs.defaultSettingsFailed = true;
                }
                if (guardOutputMismatch) {
                    fObs.guardViolations.add(
                            "["
                                    + queryId
                                    + "] Guarded Run A output/execution differed from Copying Reference Run B");
                }
            }
        }
    }

    private static boolean isAggOrPtfHostExecNode(String nodeSimpleName) {
        return nodeSimpleName.contains("Aggregate")
                || nodeSimpleName.endsWith("ProcessTableFunction")
                || nodeSimpleName.endsWith("ChangelogFilter")
                || nodeSimpleName.endsWith("LateralSnapshotJoin");
    }

    @Nullable
    private static String pickPrimaryNonTrivialNode(Set<String> nodes) {
        List<String> priority =
                Arrays.asList(
                        "Deduplicate",
                        "ChangelogNormalize",
                        "OverAggregate",
                        "Correlate",
                        "LookupJoin",
                        "LateralSnapshotJoin",
                        "Match",
                        "SortAggregate",
                        "HashAggregate",
                        "GroupAggregate",
                        "WindowJoin",
                        "IntervalJoin",
                        "TemporalJoin",
                        "Join",
                        "TemporalSort",
                        "Rank",
                        "SortLimit",
                        "Sort",
                        "ChangelogFilter",
                        "ProcessTableFunction",
                        "WatermarkAssigner");
        for (String p : priority) {
            for (String n : nodes) {
                if (n.endsWith(p)) {
                    return n;
                }
            }
        }
        return nodes.isEmpty() ? null : nodes.iterator().next();
    }

    @Nullable
    private static String parseExecNodeTag(String operatorKey) {
        int start = operatorKey.indexOf("[ExecNode=");
        if (start < 0) {
            return null;
        }
        int end = operatorKey.indexOf(']', start);
        if (end < 0) {
            return null;
        }
        return operatorKey.substring(start + "[ExecNode=".length(), end);
    }

    @Nullable
    private static String inferExecNodeFromOperatorKey(
            String operatorKey, Set<String> translatedNodes) {
        if (operatorKey.contains("WatermarkGenerator")
                || operatorKey.contains("WatermarkAssigner")) {
            for (String n : translatedNodes) {
                if (n.contains("WatermarkAssigner") || n.contains("TableSourceScan")) {
                    return n;
                }
            }
        }
        if (operatorKey.contains("LookupCache") || operatorKey.contains("LookupJoin")) {
            for (String n : translatedNodes) {
                if (n.contains("LookupJoin")) {
                    return n;
                }
            }
        }
        return null;
    }

    private static void translateAndTagExecNode(
            ExecNode<?> node,
            PlannerBase planner,
            Set<ExecNode<?>> visitedNodes,
            Set<Transformation<?>> taggedTransforms,
            Set<String> translatedExecNodes,
            Set<String> leafAndExchangeNodes,
            Map<String, Set<String>> multipleInputMembers) {
        if (!visitedNodes.add(node)) {
            return;
        }
        String simpleName = node.getClass().getSimpleName();
        translatedExecNodes.add(simpleName);

        try {
            Field memberField = node.getClass().getDeclaredField("memberExecNodes");
            memberField.setAccessible(true);
            Object members = memberField.get(node);
            if (members instanceof Collection<?>) {
                Set<String> memberSet =
                        multipleInputMembers.computeIfAbsent(
                                simpleName, ignored -> new LinkedHashSet<>());
                for (Object m : (Collection<?>) members) {
                    if (m instanceof ExecNode<?>) {
                        String memberSimple = m.getClass().getSimpleName();
                        translatedExecNodes.add(memberSimple);
                        memberSet.add(memberSimple);
                    }
                }
            }
        } catch (NoSuchFieldException | IllegalAccessException ignored) {
            // Not a MultipleInput node
        }

        if (node.getInputEdges().isEmpty()
                || simpleName.endsWith("Exchange")
                || simpleName.endsWith("Union")) {
            leafAndExchangeNodes.add(simpleName);
        }

        for (ExecEdge edge : node.getInputEdges()) {
            translateAndTagExecNode(
                    edge.getSource(),
                    planner,
                    visitedNodes,
                    taggedTransforms,
                    translatedExecNodes,
                    leafAndExchangeNodes,
                    multipleInputMembers);
        }

        Transformation<?> t = node.translateToPlan(planner);
        tagNewTransformations(t, simpleName, taggedTransforms);
    }

    private static void tagNewTransformations(
            Transformation<?> t,
            String execNodeSimpleName,
            Set<Transformation<?>> taggedTransforms) {
        if (t == null || !taggedTransforms.add(t)) {
            return;
        }
        for (Transformation<?> in : t.getInputs()) {
            tagNewTransformations(in, execNodeSimpleName, taggedTransforms);
        }
        String curName = t.getName();
        if (curName == null || !curName.contains("[ExecNode=")) {
            t.setName((curName != null ? curName : "") + " [ExecNode=" + execNodeSimpleName + "]");
        }
    }

    // -------------------------------------------------------------------------
    // Table & Sink Registration Helpers
    // -------------------------------------------------------------------------

    private static void registerBaseStreamTables(
            StreamTableEnvironment tEnv, boolean feedReusedInputs) {
        DataType ordersDt =
                DataTypes.ROW(
                                DataTypes.FIELD("id", DataTypes.INT().notNull()),
                                DataTypes.FIELD("v", DataTypes.STRING().notNull()),
                                DataTypes.FIELD("tag", DataTypes.STRING().notNull()),
                                DataTypes.FIELD("num", DataTypes.INT().notNull()),
                                DataTypes.FIELD("rt", DataTypes.TIMESTAMP(3).notNull()))
                        .notNull();
        RowType ordersRt = (RowType) ordersDt.getLogicalType();
        List<RowData> orderRows =
                Arrays.asList(
                        GenericRowData.of(
                                1,
                                StringData.fromString("a"),
                                StringData.fromString("t1"),
                                10,
                                TimestampData.fromLocalDateTime(
                                        LocalDateTime.of(2024, 1, 1, 0, 0, 1))),
                        GenericRowData.of(
                                1,
                                StringData.fromString("b"),
                                StringData.fromString("t2"),
                                20,
                                TimestampData.fromLocalDateTime(
                                        LocalDateTime.of(2024, 1, 1, 0, 0, 2))),
                        GenericRowData.of(
                                1,
                                StringData.fromString("c"),
                                StringData.fromString("t1"),
                                30,
                                TimestampData.fromLocalDateTime(
                                        LocalDateTime.of(2024, 1, 1, 0, 0, 3))),
                        GenericRowData.of(
                                2,
                                StringData.fromString("d"),
                                StringData.fromString("t3"),
                                15,
                                TimestampData.fromLocalDateTime(
                                        LocalDateTime.of(2024, 1, 1, 0, 0, 2))));

        registerRowDataTable(
                tEnv,
                "orders",
                Schema.newBuilder()
                        .column("id", DataTypes.INT().notNull())
                        .column("v", DataTypes.STRING().notNull())
                        .column("tag", DataTypes.STRING().notNull())
                        .column("num", DataTypes.INT().notNull())
                        .column("rt", DataTypes.TIMESTAMP(3).notNull())
                        .columnByExpression("pt", "PROCTIME()")
                        .build(),
                ordersRt,
                orderRows,
                ChangelogMode.insertOnly(),
                feedReusedInputs);

        registerRowDataTable(
                tEnv,
                "orders_wm",
                Schema.newBuilder()
                        .column("id", DataTypes.INT().notNull())
                        .column("v", DataTypes.STRING().notNull())
                        .column("tag", DataTypes.STRING().notNull())
                        .column("num", DataTypes.INT().notNull())
                        .column("rt", DataTypes.TIMESTAMP(3).notNull())
                        .watermark("rt", "rt - INTERVAL '1' SECOND")
                        .build(),
                ordersRt,
                orderRows,
                ChangelogMode.insertOnly(),
                feedReusedInputs);

        StreamExecutionEnvironment execEnv =
                ((PlannerBase) ((TableEnvironmentImpl) tEnv).getPlanner()).getExecEnv();
        DataStream<Row> extRows =
                execEnv.fromData(
                        Types.ROW_NAMED(new String[] {"id", "v"}, Types.INT, Types.STRING),
                        Row.of(1, "a"),
                        Row.of(1, "b"),
                        Row.of(2, "c"));
        tEnv.createTemporaryView("orders_simple", tEnv.fromDataStream(extRows));

        RowType rightRt =
                RowType.of(
                        new LogicalType[] {
                            DataTypes.INT().notNull().getLogicalType(),
                            DataTypes.STRING().notNull().getLogicalType(),
                            DataTypes.TIMESTAMP(3).notNull().getLogicalType()
                        },
                        new String[] {"id", "tag", "rt"});
        List<RowData> rightRows =
                Arrays.asList(
                        GenericRowData.of(
                                1,
                                StringData.fromString("r1"),
                                TimestampData.fromLocalDateTime(
                                        LocalDateTime.of(2024, 1, 1, 0, 0, 1))),
                        GenericRowData.of(
                                1,
                                StringData.fromString("r2"),
                                TimestampData.fromLocalDateTime(
                                        LocalDateTime.of(2024, 1, 1, 0, 0, 2))),
                        GenericRowData.of(
                                2,
                                StringData.fromString("r3"),
                                TimestampData.fromLocalDateTime(
                                        LocalDateTime.of(2024, 1, 1, 0, 0, 2))));
        registerRowDataTable(
                tEnv,
                "right_tbl",
                Schema.newBuilder()
                        .column("id", DataTypes.INT().notNull())
                        .column("tag", DataTypes.STRING().notNull())
                        .column("rt", DataTypes.TIMESTAMP(3).notNull())
                        .build(),
                rightRt,
                rightRows,
                ChangelogMode.insertOnly(),
                feedReusedInputs);
        registerRowDataTable(
                tEnv,
                "right_wm",
                Schema.newBuilder()
                        .column("id", DataTypes.INT().notNull())
                        .column("tag", DataTypes.STRING().notNull())
                        .column("rt", DataTypes.TIMESTAMP(3).notNull())
                        .watermark("rt", "rt - INTERVAL '1' SECOND")
                        .build(),
                rightRt,
                rightRows,
                ChangelogMode.insertOnly(),
                feedReusedInputs);

        // Upsert sources that trigger StreamExecChangelogNormalize.
        RowType upsertRt =
                RowType.of(
                        new LogicalType[] {
                            DataTypes.INT().notNull().getLogicalType(),
                            DataTypes.STRING().notNull().getLogicalType(),
                            DataTypes.TIMESTAMP(3).notNull().getLogicalType()
                        },
                        new String[] {"id", "rate", "rt"});
        GenericRowData u1 =
                GenericRowData.ofKind(
                        RowKind.INSERT,
                        1,
                        StringData.fromString("100"),
                        TimestampData.fromLocalDateTime(LocalDateTime.of(2024, 1, 1, 0, 0, 0)));
        GenericRowData u2 =
                GenericRowData.ofKind(
                        RowKind.UPDATE_AFTER,
                        1,
                        StringData.fromString("200"),
                        TimestampData.fromLocalDateTime(LocalDateTime.of(2024, 1, 1, 0, 0, 2)));
        GenericRowData u3 =
                GenericRowData.ofKind(
                        RowKind.DELETE,
                        1,
                        StringData.fromString("200"),
                        TimestampData.fromLocalDateTime(LocalDateTime.of(2024, 1, 1, 0, 0, 4)));
        GenericRowData u4 =
                GenericRowData.ofKind(
                        RowKind.INSERT,
                        1,
                        StringData.fromString("300"),
                        TimestampData.fromLocalDateTime(LocalDateTime.of(2024, 1, 1, 0, 0, 5)));
        registerRowDataTable(
                tEnv,
                "upsert_rates",
                Schema.newBuilder()
                        .column("id", DataTypes.INT().notNull())
                        .column("rate", DataTypes.STRING().notNull())
                        .column("rt", DataTypes.TIMESTAMP(3).notNull())
                        .primaryKey("id")
                        .watermark("rt", "rt - INTERVAL '1' SECOND")
                        .build(),
                upsertRt,
                Arrays.asList(u1, u2, u3, u4),
                ChangelogMode.upsert(),
                feedReusedInputs);

        registerRowDataTable(
                tEnv,
                "upsert_no_wm",
                Schema.newBuilder()
                        .column("id", DataTypes.INT().notNull())
                        .column("rate", DataTypes.STRING().notNull())
                        .column("rt", DataTypes.TIMESTAMP(3).notNull())
                        .columnByExpression("pt", "PROCTIME()")
                        .primaryKey("id")
                        .build(),
                upsertRt,
                Arrays.asList(u1, u2, u3, u4),
                ChangelogMode.upsert(),
                feedReusedInputs);

        RowType cdcRt =
                RowType.of(
                        new LogicalType[] {
                            DataTypes.STRING().notNull().getLogicalType(),
                            DataTypes.INT().notNull().getLogicalType(),
                            DataTypes.STRING().notNull().getLogicalType()
                        },
                        new String[] {"op", "id", "v"});
        List<RowData> cdcRows =
                Arrays.asList(
                        GenericRowData.of(
                                StringData.fromString("INSERT"), 1, StringData.fromString("a")),
                        GenericRowData.of(
                                StringData.fromString("INSERT"), 2, StringData.fromString("b")),
                        GenericRowData.of(
                                StringData.fromString("INSERT"), 3, StringData.fromString("c")));
        registerRowDataTable(
                tEnv,
                "cdc_orders",
                Schema.newBuilder()
                        .column("op", DataTypes.STRING().notNull())
                        .column("id", DataTypes.INT().notNull())
                        .column("v", DataTypes.STRING().notNull())
                        .build(),
                cdcRt,
                cdcRows,
                ChangelogMode.insertOnly(),
                feedReusedInputs);

        registerLookupTable(tEnv, "dim_cached", true);
    }

    private static void registerDedupWitnessTable(
            StreamTableEnvironment tEnv, boolean feedReusedInputs) {
        RowType rt =
                RowType.of(
                        new LogicalType[] {
                            DataTypes.INT().notNull().getLogicalType(),
                            DataTypes.STRING().notNull().getLogicalType()
                        },
                        new String[] {"id", "v"});
        List<RowData> rows =
                Arrays.asList(
                        GenericRowData.of(1, StringData.fromString("a")),
                        GenericRowData.of(1, StringData.fromString("b")),
                        GenericRowData.of(1, StringData.fromString("b")),
                        GenericRowData.of(1, StringData.fromString("b")));
        registerRowDataTable(
                tEnv,
                "dedup_src",
                Schema.newBuilder()
                        .column("id", DataTypes.INT().notNull())
                        .column("v", DataTypes.STRING().notNull())
                        .columnByExpression("pt", "PROCTIME()")
                        .build(),
                rt,
                rows,
                ChangelogMode.insertOnly(),
                feedReusedInputs);
    }

    private static void registerBaseBatchTables(
            StreamTableEnvironment tEnv, boolean feedReusedInputs) {
        RowType ordersRt =
                RowType.of(
                        new LogicalType[] {
                            DataTypes.INT().notNull().getLogicalType(),
                            DataTypes.STRING().notNull().getLogicalType(),
                            DataTypes.STRING().notNull().getLogicalType(),
                            DataTypes.INT().notNull().getLogicalType(),
                            DataTypes.BYTES().notNull().getLogicalType(),
                            DataTypes.TIMESTAMP(3).notNull().getLogicalType()
                        },
                        new String[] {"id", "v", "tag", "num", "payload", "ts"});
        List<RowData> rows =
                Arrays.asList(
                        GenericRowData.of(
                                1,
                                StringData.fromString("alpha"),
                                StringData.fromString("t1"),
                                10,
                                "b1".getBytes(StandardCharsets.UTF_8),
                                TimestampData.fromLocalDateTime(
                                        LocalDateTime.of(2024, 1, 1, 0, 0, 1))),
                        GenericRowData.of(
                                1,
                                StringData.fromString("bravo"),
                                StringData.fromString("t2"),
                                20,
                                "b2".getBytes(StandardCharsets.UTF_8),
                                TimestampData.fromLocalDateTime(
                                        LocalDateTime.of(2024, 1, 1, 0, 0, 2))),
                        GenericRowData.of(
                                1,
                                StringData.fromString("charlie"),
                                StringData.fromString("t1"),
                                30,
                                "b3".getBytes(StandardCharsets.UTF_8),
                                TimestampData.fromLocalDateTime(
                                        LocalDateTime.of(2024, 1, 1, 0, 0, 3))),
                        GenericRowData.of(
                                2,
                                StringData.fromString("delta"),
                                StringData.fromString("t3"),
                                15,
                                "b4".getBytes(StandardCharsets.UTF_8),
                                TimestampData.fromLocalDateTime(
                                        LocalDateTime.of(2024, 1, 1, 0, 0, 2))));

        registerRowDataTable(
                tEnv,
                "batch_orders",
                Schema.newBuilder()
                        .column("id", DataTypes.INT().notNull())
                        .column("v", DataTypes.STRING().notNull())
                        .column("tag", DataTypes.STRING().notNull())
                        .column("num", DataTypes.INT().notNull())
                        .column("payload", DataTypes.BYTES().notNull())
                        .column("ts", DataTypes.TIMESTAMP(3).notNull())
                        .build(),
                ordersRt,
                rows,
                ChangelogMode.insertOnly(),
                feedReusedInputs);

        RowType rightRt =
                RowType.of(
                        new LogicalType[] {
                            DataTypes.INT().notNull().getLogicalType(),
                            DataTypes.STRING().notNull().getLogicalType()
                        },
                        new String[] {"id", "tag"});
        List<RowData> rightRows =
                Arrays.asList(
                        GenericRowData.of(1, StringData.fromString("r1")),
                        GenericRowData.of(1, StringData.fromString("r2")),
                        GenericRowData.of(2, StringData.fromString("r3")));
        registerRowDataTable(
                tEnv,
                "batch_right",
                Schema.newBuilder()
                        .column("id", DataTypes.INT().notNull())
                        .column("tag", DataTypes.STRING().notNull())
                        .build(),
                rightRt,
                rightRows,
                ChangelogMode.insertOnly(),
                feedReusedInputs);

        StreamExecutionEnvironment execEnv =
                ((PlannerBase) ((TableEnvironmentImpl) tEnv).getPlanner()).getExecEnv();
        DataStream<Row> boundedRows =
                execEnv.fromData(
                        Types.ROW_NAMED(new String[] {"id", "tag"}, Types.INT, Types.STRING),
                        Row.of(1, "x1"),
                        Row.of(2, "x2"),
                        Row.of(1, "x3"));
        tEnv.createTemporaryView("batch_right2", tEnv.fromDataStream(boundedRows));

        registerLookupTable(tEnv, "batch_dim", true);
    }

    private static void registerBatchBytesReuseWitnessTable(
            StreamTableEnvironment tEnv, boolean feedReusedInputs) {
        RowType rt =
                RowType.of(
                        new LogicalType[] {
                            DataTypes.INT().notNull().getLogicalType(),
                            DataTypes.BYTES().notNull().getLogicalType()
                        },
                        new String[] {"id", "payload"});
        List<RowData> rows =
                Arrays.asList(
                        GenericRowData.of(1, "aa".getBytes(StandardCharsets.UTF_8)),
                        GenericRowData.of(1, "bb".getBytes(StandardCharsets.UTF_8)),
                        GenericRowData.of(1, "cc".getBytes(StandardCharsets.UTF_8)));
        registerRowDataTableWithMode(
                tEnv,
                "batch_bytes_witness",
                Schema.newBuilder()
                        .column("id", DataTypes.INT().notNull())
                        .column("payload", DataTypes.BYTES().notNull())
                        .build(),
                rt,
                rows,
                ChangelogMode.insertOnly(),
                feedReusedInputs,
                FeederMode.PING_PONG_GENERIC);
    }

    private static void registerRowDataTable(
            StreamTableEnvironment tEnv,
            String name,
            Schema schema,
            RowType rowType,
            List<RowData> rows,
            ChangelogMode changelogMode,
            boolean feedReusedInputs) {
        registerRowDataTableWithMode(
                tEnv,
                name,
                schema,
                rowType,
                rows,
                changelogMode,
                feedReusedInputs,
                FeederMode.PING_PONG_BINARY);
    }

    private static void registerRowDataTableWithMode(
            StreamTableEnvironment tEnv,
            String name,
            Schema schema,
            RowType rowType,
            List<RowData> rows,
            ChangelogMode changelogMode,
            boolean feedReusedInputs,
            FeederMode feederMode) {
        RowDataSerializer ser = new RowDataSerializer(rowType);
        List<BinaryRowData> serializedRows = new ArrayList<>(rows.size());
        for (RowData r : rows) {
            serializedRows.add(ser.toBinaryRow(r).copy());
        }
        DataStreamScanProvider provider =
                new DataStreamScanProvider() {
                    @Override
                    public boolean isBounded() {
                        return true;
                    }

                    @Override
                    public DataStream<RowData> produceDataStream(
                            ProviderContext providerContext, StreamExecutionEnvironment execEnv) {
                        List<RowData> data = new ArrayList<>(serializedRows);
                        DataStream<RowData> base =
                                execEnv.fromData(data, InternalTypeInfo.of(rowType));
                        if (!feedReusedInputs) {
                            return base;
                        }
                        return base.transform(
                                "ReusingFeeder:" + name,
                                InternalTypeInfo.of(rowType),
                                new ReusingInputFeeder(rowType, feederMode, "Source:" + name));
                    }
                };
        TableDescriptor desc =
                TableFactoryHarness.newBuilder()
                        .schema(schema)
                        .source(
                                new TableFactoryHarness.ScanSourceBase() {
                                    @Override
                                    public ChangelogMode getChangelogMode() {
                                        return changelogMode;
                                    }

                                    @Override
                                    public ScanTableSource.ScanRuntimeProvider
                                            getScanRuntimeProvider(
                                                    ScanTableSource.ScanContext ctx) {
                                        return provider;
                                    }
                                })
                        .build();
        tEnv.createTemporaryTable(name, desc);
    }

    private static void registerLookupTable(
            TableEnvironment tEnv, String name, boolean enableCache) {
        TableDescriptor desc =
                TableFactoryHarness.newBuilder()
                        .schema(
                                Schema.newBuilder()
                                        .column("id", DataTypes.INT().notNull())
                                        .column("dname", DataTypes.STRING().notNull())
                                        .build())
                        .source(new TestLookupSource(enableCache))
                        .build();
        tEnv.createTemporaryTable(name, desc);
    }

    private static final class TestLookupSource extends TableFactoryHarness.ScanSourceBase
            implements LookupTableSource {
        private final boolean enableCache;

        TestLookupSource(boolean enableCache) {
            this.enableCache = enableCache;
        }

        @Override
        public LookupRuntimeProvider getLookupRuntimeProvider(LookupContext context) {
            InMemoryDimLookupFunction fn = new InMemoryDimLookupFunction();
            if (enableCache) {
                return PartialCachingLookupProvider.of(
                        fn,
                        DefaultLookupCache.newBuilder()
                                .maximumSize(100)
                                .expireAfterWrite(Duration.ofMinutes(10))
                                .build());
            }
            return LookupFunctionProvider.of(fn);
        }

        @Override
        public DynamicTableSource copy() {
            return new TestLookupSource(enableCache);
        }
    }

    private static void registerCollectingSink(
            TableEnvironment tEnv,
            String sinkId,
            Table queryTable,
            RowType rowType,
            boolean upsertFirstColPk) {
        Schema.Builder schemaBuilder =
                Schema.newBuilder().fromResolvedSchema(queryTable.getResolvedSchema());
        if (upsertFirstColPk) {
            schemaBuilder.primaryKey(rowType.getFieldNames().get(0));
        }
        Schema sinkSchema = schemaBuilder.build();
        TableDescriptor desc =
                TableFactoryHarness.newBuilder()
                        .schema(sinkSchema)
                        .sink(
                                new TableFactoryHarness.SinkBase() {
                                    @Override
                                    public ChangelogMode getChangelogMode(ChangelogMode requested) {
                                        return upsertFirstColPk
                                                ? ChangelogMode.upsert()
                                                : requested;
                                    }

                                    @Override
                                    public SinkRuntimeProvider getSinkRuntimeProvider(
                                            DynamicTableSink.Context context) {
                                        return SinkV2Provider.of(
                                                new CopyingCollectingSink(sinkId, rowType));
                                    }

                                    @Override
                                    public DynamicTableSink copy() {
                                        return this;
                                    }
                                })
                        .build();
        tEnv.createTemporaryTable(sinkId, desc);
    }

    private static final class CopyingCollectingSink implements Sink<RowData>, Serializable {
        private static final long serialVersionUID = 1L;
        private final String sinkId;
        private final RowType rowType;

        CopyingCollectingSink(String sinkId, RowType rowType) {
            this.sinkId = sinkId;
            this.rowType = rowType;
        }

        @Override
        public SinkWriter<RowData> createWriter(WriterInitContext context) {
            RowDataSerializer serializer = new RowDataSerializer(rowType);
            return new SinkWriter<RowData>() {
                @Override
                public void write(RowData element, Context ctx) {
                    List<BinaryRowData> target = SINK_RESULTS.get(sinkId);
                    if (target != null) {
                        target.add(serializer.toBinaryRow(element).copy());
                    }
                }

                @Override
                public void flush(boolean endOfInput) {}

                @Override
                public void close() {}
            };
        }
    }

    private static boolean resultsMatch(
            List<BinaryRowData> expected,
            List<BinaryRowData> actual,
            boolean materializeChangelog) {
        if (materializeChangelog) {
            return Objects.equals(materializeNetRows(expected), materializeNetRows(actual));
        }
        if (expected.size() != actual.size()) {
            return false;
        }
        Map<BinaryRowData, Integer> counts = new LinkedHashMap<>();
        for (BinaryRowData r : expected) {
            counts.merge(r, 1, Integer::sum);
        }
        for (BinaryRowData r : actual) {
            Integer prev = counts.get(r);
            if (prev == null || prev <= 0) {
                return false;
            }
            if (prev == 1) {
                counts.remove(r);
            } else {
                counts.put(r, prev - 1);
            }
        }
        return counts.isEmpty();
    }

    private static Map<BinaryRowData, Integer> materializeNetRows(List<BinaryRowData> changelog) {
        Map<BinaryRowData, Integer> net = new LinkedHashMap<>();
        for (BinaryRowData r : changelog) {
            RowKind kind = r.getRowKind();
            BinaryRowData normalized = r.copy();
            normalized.setRowKind(RowKind.INSERT);
            int delta = (kind == RowKind.INSERT || kind == RowKind.UPDATE_AFTER) ? 1 : -1;
            int updated = net.getOrDefault(normalized, 0) + delta;
            if (updated == 0) {
                net.remove(normalized);
            } else {
                net.put(normalized, updated);
            }
        }
        return net;
    }

    private static ModifyOperation extractModifyOperation(TablePipeline pipeline) throws Exception {
        Method m = pipeline.getClass().getDeclaredMethod("getOperation");
        m.setAccessible(true);
        return (ModifyOperation) m.invoke(pipeline);
    }

    private static Map<String, String> buildAggAndPtfLookup() {
        Map<String, String> map = new LinkedHashMap<>();
        for (Field f : BuiltInFunctionDefinitions.class.getFields()) {
            if (!BuiltInFunctionDefinition.class.isAssignableFrom(f.getType())) {
                continue;
            }
            try {
                BuiltInFunctionDefinition def = (BuiltInFunctionDefinition) f.get(null);
                if (def != null
                        && (def.getKind() == FunctionKind.AGGREGATE
                                || def.getKind() == FunctionKind.PROCESS_TABLE)) {
                    map.put(def.getName().toUpperCase(Locale.ROOT), f.getName());
                    map.put(def.getSqlName().toUpperCase(Locale.ROOT), f.getName());
                    map.put(f.getName().toUpperCase(Locale.ROOT), f.getName());
                }
            } catch (IllegalAccessException ignored) {
                // ignore
            }
        }
        return map;
    }

    private static void collectAggAndPtfFunctions(
            RelNode root, Map<String, String> lookup, Set<String> out) {
        RexShuttle rexShuttle =
                new RexShuttle() {
                    @Override
                    public RexNode visitOver(RexOver over) {
                        recordOperator(over.getAggOperator(), lookup, out);
                        return super.visitOver(over);
                    }

                    @Override
                    public RexNode visitCall(RexCall call) {
                        recordOperator(call.getOperator(), lookup, out);
                        return super.visitCall(call);
                    }
                };
        new RelVisitor() {
            @Override
            public void visit(RelNode node, int ordinal, @Nullable RelNode parent) {
                node.accept(rexShuttle);
                if (node instanceof Aggregate) {
                    for (AggregateCall aggCall : ((Aggregate) node).getAggCallList()) {
                        recordOperator(aggCall.getAggregation(), lookup, out);
                        if (aggCall.isDistinct()) {
                            out.add("DISTINCT");
                        }
                    }
                }
                if (node instanceof Window) {
                    for (Window.Group grp : ((Window) node).groups) {
                        for (Window.RexWinAggCall winCall : grp.aggCalls) {
                            recordOperator(winCall.getOperator(), lookup, out);
                        }
                    }
                }
                if (node instanceof TableFunctionScan) {
                    RexNode call = ((TableFunctionScan) node).getCall();
                    if (call != null) {
                        call.accept(rexShuttle);
                    }
                }
                super.visit(node, ordinal, parent);
            }
        }.go(root);
        // STDDEV_* / VAR_* decompose to SUM0 and INTERNAL_WELFORD_M2 during planning
        if (out.contains("STDDEV_POP")
                || out.contains("STDDEV_SAMP")
                || out.contains("VAR_POP")
                || out.contains("VAR_SAMP")) {
            out.add("SUM0");
            out.add("INTERNAL_WELFORD_M2");
        }
        if (out.contains("AVG") || out.contains("COUNT")) {
            out.add("SUM0");
        }
    }

    private static void recordOperator(
            SqlOperator op, Map<String, String> lookup, Set<String> out) {
        if (op instanceof BridgingSqlAggFunction) {
            FunctionDefinition def = ((BridgingSqlAggFunction) op).getDefinition();
            if (def instanceof BuiltInFunctionDefinition) {
                out.add(
                        OperatorTargetInventory.canonicalAggOrPtfKey(
                                (BuiltInFunctionDefinition) def));
                return;
            }
        }
        if (op instanceof BridgingSqlFunction) {
            FunctionDefinition def = ((BridgingSqlFunction) op).getDefinition();
            if (def instanceof BuiltInFunctionDefinition) {
                BuiltInFunctionDefinition bfd = (BuiltInFunctionDefinition) def;
                if (bfd.getKind() == FunctionKind.AGGREGATE
                        || bfd.getKind() == FunctionKind.PROCESS_TABLE) {
                    out.add(OperatorTargetInventory.canonicalAggOrPtfKey(bfd));
                    return;
                }
            }
        }
        String rawUpper = op.getName().toUpperCase(Locale.ROOT);
        String matched = lookup.get(rawUpper);
        if (matched != null) {
            out.add(matched);
            return;
        }
        String opToStringUpper = op.toString().toUpperCase(Locale.ROOT);
        if (opToStringUpper.startsWith("JSON_OBJECTAGG")) {
            if (opToStringUpper.contains("ABSENT")) {
                out.add("JSON_OBJECTAGG_ABSENT_ON_NULL");
            } else {
                out.add("JSON_OBJECTAGG_NULL_ON_NULL");
            }
        } else if (opToStringUpper.startsWith("JSON_ARRAYAGG")) {
            if (opToStringUpper.contains("ABSENT")) {
                out.add("JSON_ARRAYAGG_ABSENT_ON_NULL");
            } else {
                out.add("JSON_ARRAYAGG_NULL_ON_NULL");
            }
        }
    }

    private static Path resolveTraceDir() {
        String configured = System.getProperty(ReuseTraceRecorder.TRACE_DIR_PROPERTY);
        if (configured != null && !configured.trim().isEmpty()) {
            return Paths.get(configured);
        }
        return Paths.get(System.getProperty("java.io.tmpdir"), "flink-sql-object-reuse");
    }
}
