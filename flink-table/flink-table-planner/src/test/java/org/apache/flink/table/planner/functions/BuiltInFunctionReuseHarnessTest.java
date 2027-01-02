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

package org.apache.flink.table.planner.functions;

import org.apache.flink.api.dag.Transformation;
import org.apache.flink.configuration.Configuration;
import org.apache.flink.core.memory.MemorySegment;
import org.apache.flink.core.memory.MemorySegmentFactory;
import org.apache.flink.streaming.api.datastream.DataStream;
import org.apache.flink.streaming.api.environment.StreamExecutionEnvironment;
import org.apache.flink.streaming.api.operators.StreamOperatorFactory;
import org.apache.flink.streaming.api.transformations.OneInputTransformation;
import org.apache.flink.streaming.runtime.streamrecord.StreamRecord;
import org.apache.flink.streaming.util.OneInputStreamOperatorTestHarness;
import org.apache.flink.table.api.DataTypes;
import org.apache.flink.table.api.EnvironmentSettings;
import org.apache.flink.table.api.Schema;
import org.apache.flink.table.api.Table;
import org.apache.flink.table.api.TableDescriptor;
import org.apache.flink.table.api.TablePipeline;
import org.apache.flink.table.api.bridge.java.StreamTableEnvironment;
import org.apache.flink.table.api.internal.TableEnvironmentImpl;
import org.apache.flink.table.catalog.DataTypeFactory;
import org.apache.flink.table.catalog.ResolvedSchema;
import org.apache.flink.table.connector.ProviderContext;
import org.apache.flink.table.connector.source.DataStreamScanProvider;
import org.apache.flink.table.data.ArrayData;
import org.apache.flink.table.data.DecimalData;
import org.apache.flink.table.data.GenericArrayData;
import org.apache.flink.table.data.GenericMapData;
import org.apache.flink.table.data.GenericRowData;
import org.apache.flink.table.data.MapData;
import org.apache.flink.table.data.RowData;
import org.apache.flink.table.data.StringData;
import org.apache.flink.table.data.TimestampData;
import org.apache.flink.table.data.binary.BinaryRowData;
import org.apache.flink.table.data.binary.BinarySegmentUtils;
import org.apache.flink.table.data.binary.BinaryStringData;
import org.apache.flink.table.data.conversion.DataStructureConverter;
import org.apache.flink.table.data.conversion.DataStructureConverters;
import org.apache.flink.table.expressions.ApiExpressionUtils;
import org.apache.flink.table.expressions.Expression;
import org.apache.flink.table.expressions.TimePointUnit;
import org.apache.flink.table.functions.BuiltInFunctionDefinition;
import org.apache.flink.table.functions.BuiltInFunctionDefinitions;
import org.apache.flink.table.functions.FunctionDefinition;
import org.apache.flink.table.functions.FunctionKind;
import org.apache.flink.table.functions.SpecializedFunction;
import org.apache.flink.table.functions.UserDefinedFunction;
import org.apache.flink.table.operations.ModifyOperation;
import org.apache.flink.table.planner.delegation.PlannerBase;
import org.apache.flink.table.planner.factories.TableFactoryHarness;
import org.apache.flink.table.planner.functions.BuiltInFunctionTestBase.ResultQuerySpec;
import org.apache.flink.table.planner.functions.BuiltInFunctionTestBase.TestSetSpec;
import org.apache.flink.table.planner.functions.bridging.BridgingSqlFunction;
import org.apache.flink.table.planner.functions.sql.FlinkSqlOperatorTable;
import org.apache.flink.table.runtime.functions.table.ReplicateRowsFunction;
import org.apache.flink.table.runtime.operators.CodeGenOperatorFactory;
import org.apache.flink.table.runtime.typeutils.InternalTypeInfo;
import org.apache.flink.table.runtime.typeutils.RowDataSerializer;
import org.apache.flink.table.runtime.util.reuse.ObjectReuseGuard;
import org.apache.flink.table.runtime.util.reuse.ReuseTraceRecorder;
import org.apache.flink.table.runtime.util.reuse.ReuseTraceRecorder.GuardMode;
import org.apache.flink.table.runtime.util.reuse.ReuseTraceRecorder.ViolationRecord;
import org.apache.flink.table.runtime.util.reuse.RowDataDeepDigest;
import org.apache.flink.table.types.AbstractDataType;
import org.apache.flink.table.types.DataType;
import org.apache.flink.table.types.logical.ArrayType;
import org.apache.flink.table.types.logical.DecimalType;
import org.apache.flink.table.types.logical.LogicalType;
import org.apache.flink.table.types.logical.LogicalTypeRoot;
import org.apache.flink.table.types.logical.MapType;
import org.apache.flink.table.types.logical.RowType;
import org.apache.flink.types.Row;
import org.apache.flink.types.bitmap.Bitmap;
import org.apache.flink.types.bitmap.RoaringBitmapData;
import org.apache.flink.types.variant.Variant;
import org.apache.flink.util.Collector;
import org.apache.flink.util.InstantiationUtil;

import org.apache.flink.shaded.jackson2.com.fasterxml.jackson.databind.JsonNode;
import org.apache.flink.shaded.jackson2.com.fasterxml.jackson.databind.ObjectMapper;

import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.RelShuttleImpl;
import org.apache.calcite.rex.RexCall;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.rex.RexShuttle;
import org.apache.calcite.rex.RexUtil;
import org.apache.calcite.sql.SqlOperator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import javax.annotation.Nullable;

import java.io.File;
import java.io.InputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Modifier;
import java.math.BigDecimal;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.stream.Collectors;

import static org.apache.flink.table.api.Expressions.$;
import static org.apache.flink.table.api.Expressions.call;
import static org.apache.flink.table.api.Expressions.lit;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Exhaustive object-reuse verification harness for every built-in {@link FunctionKind#SCALAR} and
 * {@link FunctionKind#TABLE} function in {@link BuiltInFunctionDefinitions} and {@link
 * FlinkSqlOperatorTable}.
 *
 * <p>Activated in the nightly verification job via {@code
 * -Dflink.table.test.objectReuseCheck=true}, adding zero runtime to PR CI builds.
 */
@EnabledIfSystemProperty(named = "flink.table.test.objectReuseCheck", matches = "true")
class BuiltInFunctionReuseHarnessTest {

    private static final String STRICT_LIST_RESOURCE =
            "/object-reuse/builtin-functions-strict-list.json";

    private static final java.util.regex.Pattern JIRA_PATTERN =
            java.util.regex.Pattern.compile("FLINK-\\d+");
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
    private static final Set<String> PASSED_CLEANLY_FUNCTIONS =
            java.util.concurrent.ConcurrentHashMap.newKeySet();

    static final class KnownUnsafeEntry {
        final String name;
        final String classification;
        final String jira;
        final String reason;

        KnownUnsafeEntry(String name, String classification, String jira, String reason) {
            this.name = name;
            this.classification = classification;
            this.jira = jira;
            this.reason = reason;
        }
    }

    static final class StrictListConfig {
        final Map<String, String> plannerOnlyExcluded;
        final Map<String, KnownUnsafeEntry> knownUnsafe;

        StrictListConfig(
                Map<String, String> plannerOnlyExcluded,
                Map<String, KnownUnsafeEntry> knownUnsafe) {
            this.plannerOnlyExcluded = plannerOnlyExcluded;
            this.knownUnsafe = knownUnsafe;
        }
    }

    @Test
    void testBidirectionalStrictListRatchetRules() {
        Set<String> universe =
                new LinkedHashSet<>(Arrays.asList("FUNC_SAFE", "FUNC_BUG", "FUNC_EXCLUDED"));
        Set<String> exercised = new LinkedHashSet<>(Arrays.asList("FUNC_SAFE", "FUNC_BUG"));
        Map<String, List<String>> violations = new LinkedHashMap<>();
        violations.put("FUNC_BUG", Collections.singletonList("mutated input"));

        StrictListConfig validCfg =
                new StrictListConfig(
                        Collections.singletonMap("FUNC_EXCLUDED", "Compile-time only marker"),
                        Collections.singletonMap(
                                "FUNC_BUG",
                                new KnownUnsafeEntry(
                                        "FUNC_BUG",
                                        "WRONG_TODAY_WITH_DEFAULT_SETTINGS",
                                        "FLINK-99999",
                                        "test")));
        verifyStrictRatchet(universe, exercised, violations, validCfg);

        // Unlisted violation is rejected.
        StrictListConfig missingUnsafeCfg =
                new StrictListConfig(
                        Collections.singletonMap("FUNC_EXCLUDED", "Compile-time only marker"),
                        Collections.emptyMap());
        assertThatThrownBy(
                        () ->
                                verifyStrictRatchet(
                                        universe, exercised, violations, missingUnsafeCfg))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("Unlisted built-in function object-reuse violation")
                .hasMessageContaining("FUNC_BUG");

        // Stale knownUnsafe entry is rejected once fixed.
        assertThatThrownBy(
                        () ->
                                verifyStrictRatchet(
                                        universe, exercised, Collections.emptyMap(), validCfg))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("Stale knownUnsafe entry")
                .hasMessageContaining("FUNC_BUG");

        // Unexercised function is rejected.
        assertThatThrownBy(
                        () ->
                                verifyStrictRatchet(
                                        universe,
                                        Collections.singleton("FUNC_BUG"),
                                        violations,
                                        validCfg))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("NEVER_EXERCISED")
                .hasMessageContaining("FUNC_SAFE");
    }

    @Test
    void testAllBuiltInScalarAndTableFunctionsWithObjectReuse() throws Exception {
        PASSED_CLEANLY_FUNCTIONS.clear();
        StrictListConfig strictConfig = loadStrictList();

        List<BuiltInFunctionDefinition> targetDefs =
                BuiltInFunctionDefinitions.getDefinitions().stream()
                        .filter(
                                d ->
                                        d.getKind() == FunctionKind.SCALAR
                                                || d.getKind() == FunctionKind.TABLE)
                        .collect(Collectors.toList());

        Map<String, BuiltInFunctionDefinition> defsByKey = new LinkedHashMap<>();
        Map<String, String> canonicalKeyByLookup = new LinkedHashMap<>();
        for (BuiltInFunctionDefinition def : targetDefs) {
            String key = canonicalFunctionKey(def);
            defsByKey.put(key, def);
            canonicalKeyByLookup.put(def.getName().toUpperCase(Locale.ROOT), key);
            canonicalKeyByLookup.put(def.getSqlName().toUpperCase(Locale.ROOT), key);
        }

        Set<String> exercisedFunctions = new TreeSet<>();
        Map<String, List<String>> violationsByFunction = new TreeMap<>();
        Set<String> exercisedSqlOperators = new TreeSet<>();

        List<Class<? extends BuiltInFunctionTestBase>> suites = discoverFunctionTestSuites();
        assertThat(suites)
                .as("Should discover all BuiltInFunctionTestBase subclasses")
                .hasSizeGreaterThanOrEqualTo(25);

        int totalSpecsExecuted = 0;
        for (Class<? extends BuiltInFunctionTestBase> suiteClass : suites) {
            BuiltInFunctionTestBase suite = instantiateSuite(suiteClass);
            Configuration suiteConf = suite.getConfiguration();
            List<TestSetSpec> specs = suite.getTestSetSpecs().collect(Collectors.toList());
            for (TestSetSpec spec : specs) {
                totalSpecsExecuted +=
                        runTestSetSpec(
                                suiteClass.getSimpleName(),
                                suiteConf,
                                spec,
                                canonicalKeyByLookup,
                                exercisedFunctions,
                                exercisedSqlOperators,
                                violationsByFunction);
            }
        }

        runBuiltInTableFunctionChecks(exercisedFunctions, violationsByFunction);
        runIsolatedVariantProbes(exercisedFunctions, violationsByFunction);

        runSyntheticFallbackChecks(
                defsByKey,
                strictConfig.plannerOnlyExcluded.keySet(),
                canonicalKeyByLookup,
                exercisedFunctions,
                exercisedSqlOperators,
                violationsByFunction);

        runLegacySqlOperatorFallbackChecks(
                canonicalKeyByLookup,
                exercisedFunctions,
                exercisedSqlOperators,
                violationsByFunction);

        assertThat(totalSpecsExecuted).isGreaterThan(100);

        pruneCollateralCompositeBlame(violationsByFunction, PASSED_CLEANLY_FUNCTIONS);

        verifyStrictRatchet(
                defsByKey.keySet(), exercisedFunctions, violationsByFunction, strictConfig);
    }

    private static void verifyStrictRatchet(
            Set<String> allTargetFunctions,
            Set<String> exercisedFunctions,
            Map<String, List<String>> violationsByFunction,
            StrictListConfig config) {
        List<String> errors = new ArrayList<>();

        for (Map.Entry<String, String> ex : config.plannerOnlyExcluded.entrySet()) {
            String fn = ex.getKey();
            if (!allTargetFunctions.contains(fn)) {
                errors.add("Ghost plannerOnlyExcluded function no longer exists: " + fn);
            }
            if (ex.getValue() == null || ex.getValue().trim().isEmpty()) {
                errors.add("plannerOnlyExcluded entry " + fn + " is missing a reason");
            }
            if (exercisedFunctions.contains(fn)) {
                errors.add(
                        "plannerOnlyExcluded entry "
                                + fn
                                + " was exercised at runtime; remove it from plannerOnlyExcluded");
            }
        }

        for (String fn : allTargetFunctions) {
            if (config.plannerOnlyExcluded.containsKey(fn)) {
                continue;
            }
            if (!exercisedFunctions.contains(fn)) {
                errors.add(
                        "NEVER_EXERCISED built-in function: "
                                + fn
                                + " (add a BuiltInFunctionTestBase spec or synthetic signature)");
            }
        }

        for (Map.Entry<String, List<String>> entry : violationsByFunction.entrySet()) {
            String fn = entry.getKey();
            if (!config.knownUnsafe.containsKey(fn)) {
                errors.add(
                        "Unlisted built-in function object-reuse violation in "
                                + fn
                                + ": "
                                + entry.getValue().get(0));
            }
        }

        for (Map.Entry<String, KnownUnsafeEntry> entry : config.knownUnsafe.entrySet()) {
            String fn = entry.getKey();
            KnownUnsafeEntry meta = entry.getValue();
            if (!allTargetFunctions.contains(fn)) {
                errors.add("Ghost knownUnsafe function no longer exists: " + fn);
            }
            if (meta.jira == null || !JIRA_PATTERN.matcher(meta.jira).matches()) {
                errors.add("knownUnsafe entry " + fn + " is missing a valid FLINK-xxxxx reference");
            }
            if (meta.reason == null || meta.reason.trim().isEmpty()) {
                errors.add("knownUnsafe entry " + fn + " is missing a reason");
            }
            if (!"WRONG_TODAY_WITH_DEFAULT_SETTINGS".equals(meta.classification)
                    && !"ONLY_SEEN_BY_CHECKER".equals(meta.classification)) {
                errors.add(
                        "knownUnsafe entry "
                                + fn
                                + " has invalid classification: "
                                + meta.classification);
            }
            if (!violationsByFunction.containsKey(fn)) {
                errors.add(
                        "Stale knownUnsafe entry: "
                                + fn
                                + " passed all object-reuse checks; remove it from "
                                + STRICT_LIST_RESOURCE);
            }
        }

        if (!errors.isEmpty()) {
            throw new AssertionError(
                    "Built-in function object-reuse ratchet failed ("
                            + errors.size()
                            + " error(s)):\n - "
                            + String.join("\n - ", errors));
        }
    }

    private static int runTestSetSpec(
            String suiteName,
            Configuration suiteConf,
            TestSetSpec spec,
            Map<String, String> canonicalKeyByLookup,
            Set<String> exercisedFunctions,
            Set<String> exercisedSqlOperators,
            Map<String, List<String>> violationsByFunction) {
        List<ResultQuerySpec> queries = spec.extractResultQueries();
        if (queries.isEmpty()) {
            return 0;
        }

        StreamExecutionEnvironment execEnv = StreamExecutionEnvironment.getExecutionEnvironment();
        execEnv.setParallelism(1);
        execEnv.getConfig().enableObjectReuse();
        StreamTableEnvironment tEnv =
                StreamTableEnvironment.create(
                        execEnv, EnvironmentSettings.newInstance().inStreamingMode().build());
        tEnv.getConfig().addConfiguration(suiteConf);
        for (Class<? extends UserDefinedFunction> fnClass : spec.getFunctions()) {
            tEnv.createTemporarySystemFunction(fnClass.getSimpleName(), fnClass);
        }

        PlannerBase planner = (PlannerBase) ((TableEnvironmentImpl) tEnv).getPlanner();
        DataTypeFactory dataTypeFactory = planner.catalogManager().getDataTypeFactory();

        Object[] rawFieldData = spec.getFieldData();
        AbstractDataType<?>[] rawFieldTypes = spec.getFieldDataTypes();
        final DataType[] fieldTypes;
        final Object[] rowAExternal;
        if (rawFieldData == null || rawFieldData.length == 0) {
            fieldTypes = new DataType[] {DataTypes.INT().notNull()};
            rowAExternal = new Object[] {1};
        } else if (rawFieldTypes != null) {
            fieldTypes = new DataType[rawFieldTypes.length];
            for (int i = 0; i < rawFieldTypes.length; i++) {
                fieldTypes[i] = dataTypeFactory.createDataType(rawFieldTypes[i]);
            }
            rowAExternal = rawFieldData;
        } else {
            ResolvedSchema inferred = tEnv.fromValues(Row.of(rawFieldData)).getResolvedSchema();
            fieldTypes = inferred.getColumnDataTypes().toArray(new DataType[0]);
            rowAExternal = rawFieldData;
        }

        Schema.Builder schemaBuilder = Schema.newBuilder();
        DataTypes.Field[] rowFields = new DataTypes.Field[fieldTypes.length];
        for (int i = 0; i < fieldTypes.length; i++) {
            String colName = "f" + i;
            schemaBuilder.column(colName, fieldTypes[i]);
            rowFields[i] = DataTypes.FIELD(colName, fieldTypes[i]);
        }
        DataType inputRowDataType = DataTypes.ROW(rowFields).notNull();
        RowType inputRowType = (RowType) inputRowDataType.getLogicalType();

        String tableName = "__reuse_src";
        registerDummyRowDataSource(tEnv, tableName, schemaBuilder.build(), inputRowType);
        Table inputTable =
                (rawFieldData == null || rawFieldData.length == 0) ? null : tEnv.from(tableName);

        RowData rowA = convertExternalRowToInternal(inputRowDataType, fieldTypes, rowAExternal);
        if (rowA == null) {
            return 0;
        }

        String explicitKey =
                spec.getDefinition() != null ? canonicalFunctionKey(spec.getDefinition()) : null;

        int executed = 0;
        for (ResultQuerySpec querySpec : queries) {
            Table baseQueryTable;
            try {
                Table effectiveInput = inputTable != null ? inputTable : tEnv.from(tableName);
                baseQueryTable =
                        rawFieldData == null
                                ? querySpec.buildQuery(tEnv, null)
                                : querySpec.buildQuery(tEnv, effectiveInput);
            } catch (Exception e) {
                continue;
            }

            Set<String> attributedKeys = new LinkedHashSet<>();
            boolean[] deterministicHolder =
                    new boolean[] {
                        spec.getDefinition() == null || spec.getDefinition().isDeterministic()
                    };
            inspectRelFunctions(
                    planner,
                    baseQueryTable,
                    canonicalKeyByLookup,
                    attributedKeys,
                    exercisedSqlOperators,
                    deterministicHolder);
            if (explicitKey != null) {
                attributedKeys.add(explicitKey);
            }
            if (attributedKeys.isEmpty()) {
                continue;
            }

            // If query had no input table (standalone SELECT expr), rebuild against dummy input
            // table when SQL-based so constant folding cannot bypass runtime operator execution.
            Table runtimeTable = baseQueryTable;
            if (rawFieldData == null && querySpec.getDescription().startsWith("[SQL] ")) {
                String rawSqlExpr = querySpec.getDescription().substring("[SQL] ".length());
                try {
                    runtimeTable = tEnv.sqlQuery("SELECT " + rawSqlExpr + " FROM " + tableName);
                } catch (Exception ignored) {
                    runtimeTable = baseQueryTable;
                }
            }

            // Project every output column twice in one Calc to exercise codegen sub-expression
            // caches (such as PARSE_JSON and PARSE_XML) across reused rows.
            List<String> outCols = runtimeTable.getResolvedSchema().getColumnNames();
            List<Expression> doubledExprs = new ArrayList<>(outCols.size() * 2);
            for (int c = 0; c < outCols.size(); c++) {
                doubledExprs.add($(outCols.get(c)).as("__c" + c + "_a"));
                doubledExprs.add($(outCols.get(c)).as("__c" + c + "_b"));
            }
            Table doubledTable = runtimeTable.select(doubledExprs.toArray(new Expression[0]));

            executeAndVerifyCalcUnderReuse(
                    suiteName + ":" + querySpec.getDescription(),
                    tEnv,
                    planner,
                    doubledTable,
                    inputRowType,
                    rowA,
                    deterministicHolder[0],
                    attributedKeys,
                    exercisedFunctions,
                    violationsByFunction);
            executed++;
        }
        return executed;
    }

    private static void executeAndVerifyCalcUnderReuse(
            String contextLabel,
            StreamTableEnvironment tEnv,
            PlannerBase planner,
            Table queryTable,
            RowType inputRowType,
            RowData rowA,
            boolean deterministic,
            Set<String> attributedFunctions,
            Set<String> exercisedFunctions,
            Map<String, List<String>> violationsByFunction) {
        CodeGenOperatorFactory<RowData> calcFactory;
        RowType outputRowType;
        String sinkName = "__reuse_sink";
        try {
            Schema sinkSchema =
                    Schema.newBuilder().fromResolvedSchema(queryTable.getResolvedSchema()).build();
            tEnv.createTemporaryTable(
                    sinkName, TableDescriptor.forConnector("blackhole").schema(sinkSchema).build());
            TablePipeline pipeline = queryTable.insertInto(sinkName);
            java.lang.reflect.Method getOp = pipeline.getClass().getDeclaredMethod("getOperation");
            getOp.setAccessible(true);
            ModifyOperation modifyOp = (ModifyOperation) getOp.invoke(pipeline);
            List<Transformation<?>> transformations =
                    planner.translate(Collections.singletonList(modifyOp));

            OneInputTransformation<RowData, RowData> calcTransform =
                    findCodeGenOneInputTransformation(transformations);
            if (calcTransform == null) {
                return;
            }
            @SuppressWarnings("unchecked")
            CodeGenOperatorFactory<RowData> typedFactory =
                    (CodeGenOperatorFactory<RowData>) calcTransform.getOperatorFactory();
            calcFactory = typedFactory;
            @SuppressWarnings("unchecked")
            InternalTypeInfo<RowData> outTypeInfo =
                    (InternalTypeInfo<RowData>) calcTransform.getOutputType();
            outputRowType = outTypeInfo.toRowType();
        } catch (Exception compileErr) {
            throw new RuntimeException("Failed compiling Calc for " + contextLabel, compileErr);
        } finally {
            try {
                tEnv.dropTemporaryTable(sinkName);
            } catch (Exception ignored) {
                // ignore
            }
        }

        RowDataSerializer inSer = new RowDataSerializer(inputRowType);
        RowDataSerializer outSer = new RowDataSerializer(outputRowType);

        // Build perturbed distinct rowB that succeeds on a clean copying reference run
        RowData candidateB = buildPerturbedRow(rowA, inputRowType);
        List<BinaryRowData> expectedA;
        List<BinaryRowData> expectedB = null;
        RowData effectiveRowB = candidateB;
        boolean useBinaryReference = true;
        try {
            expectedA = runCleanReference(calcFactory, inSer, outSer, rowA, true);
        } catch (Exception binaryRefErr) {
            try {
                expectedA = runCleanReference(calcFactory, inSer, outSer, rowA, false);
                useBinaryReference = false;
            } catch (Exception genericRefErr) {
                // Skip specs whose baseline input throws at runtime.
                return;
            }
        }

        try {
            expectedB =
                    runCleanReference(calcFactory, inSer, outSer, candidateB, useBinaryReference);
        } catch (Exception e) {
            // Try single-field perturbations so strict format args (timezones, regexes) stay valid
            for (int col = 0; col < inputRowType.getFieldCount(); col++) {
                RowData singleColB = buildSingleFieldPerturbedRow(rowA, inputRowType, col);
                if (RowDataDeepDigest.digestObject(singleColB)
                        != RowDataDeepDigest.digestObject(rowA)) {
                    try {
                        expectedB =
                                runCleanReference(
                                        calcFactory, inSer, outSer, singleColB, useBinaryReference);
                        effectiveRowB = singleColB;
                        break;
                    } catch (Exception ignored) {
                        // try next column
                    }
                }
            }
            if (expectedB == null) {
                effectiveRowB = inSer.copy(rowA);
                expectedB = expectedA;
            }
        }

        exercisedFunctions.addAll(attributedFunctions);
        int violationsBefore = totalViolationEntries(violationsByFunction);

        // Pass 1: Reused GenericRowData + reused BinaryStringData/byte[]/nested containers
        ReuseTraceRecorder recorder1 = new ReuseTraceRecorder(GuardMode.TRACE, null);
        try (ObjectReuseGuard ignored = ObjectReuseGuard.install(recorder1, false);
                OneInputStreamOperatorTestHarness<RowData, RowData> harness =
                        new OneInputStreamOperatorTestHarness<RowData, RowData>(
                                InstantiationUtil.clone(calcFactory), 1, 1, 0)) {
            harness.getExecutionConfig().enableObjectReuse();
            harness.open();

            GenericRowData reusableRow = new GenericRowData(inputRowType.getFieldCount());
            byte[][] reusableByteSlots = new byte[inputRowType.getFieldCount()][];
            BinaryStringData[] reusableStringSlots =
                    new BinaryStringData[inputRowType.getFieldCount()];

            populateReusableGenericRow(
                    reusableRow, reusableByteSlots, reusableStringSlots, rowA, inputRowType);
            long beforeDigestA = RowDataDeepDigest.digestObject(reusableRow);
            harness.processElement(new StreamRecord<>(reusableRow));
            long afterDigestA = RowDataDeepDigest.digestObject(reusableRow);
            if (afterDigestA != beforeDigestA) {
                recordFunctionViolation(
                        attributedFunctions,
                        violationsByFunction,
                        "[CHANGE_ROW] Mutated GenericRowData input in place during "
                                + contextLabel);
                return;
            }
            List<BinaryRowData> actualA = drainOutputsAsBinary(harness, outSer);
            if (deterministic) {
                verifyDoubledColumnsMatch(
                        attributedFunctions,
                        violationsByFunction,
                        actualA,
                        outputRowType,
                        contextLabel);
            }

            // Overwrite reusableRow and its backing byte[] and BinaryStringData slots in place.
            populateReusableGenericRow(
                    reusableRow,
                    reusableByteSlots,
                    reusableStringSlots,
                    effectiveRowB,
                    inputRowType);
            long beforeDigestB = RowDataDeepDigest.digestObject(reusableRow);
            harness.processElement(new StreamRecord<>(reusableRow));
            long afterDigestB = RowDataDeepDigest.digestObject(reusableRow);
            if (afterDigestB != beforeDigestB) {
                recordFunctionViolation(
                        attributedFunctions,
                        violationsByFunction,
                        "[CHANGE_ROW] Mutated GenericRowData input on row 2 during "
                                + contextLabel);
                return;
            }
            List<BinaryRowData> actualB = drainOutputsAsBinary(harness, outSer);
            if (deterministic) {
                verifyDoubledColumnsMatch(
                        attributedFunctions,
                        violationsByFunction,
                        actualB,
                        outputRowType,
                        contextLabel);
            }

            if (deterministic) {
                if (!binaryListsEqual(actualA, expectedA)
                        || !binaryListsEqual(actualB, expectedB)) {
                    recordFunctionViolation(
                            attributedFunctions,
                            violationsByFunction,
                            "[OVERWRITE_AFTER_RETURN/STALE_CACHE] Output mismatch under reused GenericRowData on "
                                    + contextLabel);
                    return;
                }
            }
            for (ViolationRecord v : recorder1.getViolations()) {
                recordFunctionViolation(attributedFunctions, violationsByFunction, v.toString());
                return;
            }
        } catch (Throwable t) {
            recordFunctionViolation(
                    attributedFunctions,
                    violationsByFunction,
                    "[RUNTIME_ERROR_ON_GENERIC_REUSE] "
                            + t.getClass().getSimpleName()
                            + ": "
                            + t.getMessage()
                            + " ("
                            + contextLabel
                            + ")");
            return;
        }

        // Pass 2: BinaryRowData backed by freed on-heap MemorySegment immediately after each call
        String ownerTag = String.join(",", attributedFunctions);
        ReuseTraceRecorder recorder2 = new ReuseTraceRecorder(GuardMode.TRACE, null);
        try (ObjectReuseGuard ignored = ObjectReuseGuard.install(recorder2, true);
                OneInputStreamOperatorTestHarness<RowData, RowData> harness =
                        new OneInputStreamOperatorTestHarness<RowData, RowData>(
                                InstantiationUtil.clone(calcFactory), 1, 1, 0)) {
            harness.getExecutionConfig().enableObjectReuse();
            harness.open();

            List<BinaryRowData> binOutA =
                    feedOnFreedTrapSegment(harness, inSer, outSer, rowA, ownerTag);
            List<BinaryRowData> binOutB =
                    feedOnFreedTrapSegment(harness, inSer, outSer, effectiveRowB, ownerTag);
            harness.endInput();

            if (!recorder2.getViolations().isEmpty()) {
                recordFunctionViolation(
                        attributedFunctions,
                        violationsByFunction,
                        recorder2.getViolations().get(0).toString() + " (" + contextLabel + ")");
                return;
            }
            if (deterministic) {
                if (!binaryListsEqual(binOutA, expectedA)
                        || !binaryListsEqual(binOutB, expectedB)) {
                    recordFunctionViolation(
                            attributedFunctions,
                            violationsByFunction,
                            "[BINARY_REUSE_MISMATCH] Output mismatch on BinaryRowData reuse in "
                                    + contextLabel);
                }
            }
        } catch (Throwable t) {
            recordFunctionViolation(
                    attributedFunctions,
                    violationsByFunction,
                    "[RUNTIME_ERROR_ON_BINARY_ROW] "
                            + t.getClass().getSimpleName()
                            + ": "
                            + t.getMessage()
                            + " ("
                            + contextLabel
                            + ")");
        }

        if (totalViolationEntries(violationsByFunction) == violationsBefore) {
            PASSED_CLEANLY_FUNCTIONS.addAll(attributedFunctions);
        }
    }

    private static List<BinaryRowData> feedOnFreedTrapSegment(
            OneInputStreamOperatorTestHarness<RowData, RowData> harness,
            RowDataSerializer inSer,
            RowDataSerializer outSer,
            RowData row,
            String ownerTag)
            throws Exception {
        BinaryRowData bin = inSer.toBinaryRow(row);
        int size = bin.getSizeInBytes();
        byte[] bytes = BinarySegmentUtils.copyToBytes(bin.getSegments(), bin.getOffset(), size);
        MemorySegment trapSeg = MemorySegmentFactory.allocateUnpooledSegment(size, ownerTag);
        trapSeg.put(0, bytes, 0, size);
        BinaryRowData trapRow = new BinaryRowData(bin.getArity());
        trapRow.pointTo(trapSeg, 0, size);
        try {
            harness.processElement(new StreamRecord<>(trapRow));
            // Downstream operator/sink consumes output synchronously before upstream frees segment
            return drainOutputsAsBinary(harness, outSer);
        } finally {
            Arrays.fill(trapSeg.getArray(), RowDataDeepDigest.SCRUB_BYTE);
            trapSeg.free();
        }
    }

    private static void verifyDoubledColumnsMatch(
            Set<String> attributedFunctions,
            Map<String, List<String>> violationsByFunction,
            List<BinaryRowData> rows,
            RowType outType,
            String contextLabel) {
        if (outType.getFieldCount() < 2 || (outType.getFieldCount() % 2) != 0) {
            return;
        }
        String firstCol = outType.getFieldNames().get(0);
        String secondCol = outType.getFieldNames().get(1);
        if (!((firstCol.endsWith("_a") && secondCol.endsWith("_b"))
                || (firstCol.equals("a") && secondCol.equals("b")))) {
            return;
        }
        RowData.FieldGetter[] getters = new RowData.FieldGetter[outType.getFieldCount()];
        for (int i = 0; i < getters.length; i++) {
            getters[i] = RowData.createFieldGetter(outType.getTypeAt(i), i);
        }
        for (BinaryRowData r : rows) {
            for (int c = 0; c < getters.length; c += 2) {
                Object v1 = getters[c].getFieldOrNull(r);
                Object v2 = getters[c + 1].getFieldOrNull(r);
                if (v1 != null && v2 != null) {
                    long d1 = RowDataDeepDigest.digestObject(v1);
                    long d2 = RowDataDeepDigest.digestObject(v2);
                    if (d1 != d2) {
                        recordFunctionViolation(
                                attributedFunctions,
                                violationsByFunction,
                                "[OVERWRITE_AFTER_RETURN] Two evaluations in same row disagreed in "
                                        + contextLabel);
                    }
                }
            }
        }
    }

    private static void runBuiltInTableFunctionChecks(
            Set<String> exercisedFunctions, Map<String, List<String>> violationsByFunction)
            throws Exception {
        // Direct multi-emit sibling-aliasing check for INTERNAL_REPLICATE_ROWS.
        String repKey = canonicalFunctionKey(BuiltInFunctionDefinitions.INTERNAL_REPLICATE_ROWS);
        exercisedFunctions.add(repKey);
        org.apache.flink.table.types.inference.CallContext dummyCallCtx =
                (org.apache.flink.table.types.inference.CallContext)
                        java.lang.reflect.Proxy.newProxyInstance(
                                org.apache.flink.table.types.inference.CallContext.class
                                        .getClassLoader(),
                                new Class<?>[] {
                                    org.apache.flink.table.types.inference.CallContext.class
                                },
                                (cp, cm, ca) -> {
                                    if ("getArgumentDataTypes".equals(cm.getName())) {
                                        return Arrays.asList(
                                                DataTypes.BIGINT().notNull(), DataTypes.STRING());
                                    }
                                    if ("getOutputDataType".equals(cm.getName())) {
                                        return java.util.Optional.of(
                                                DataTypes.ROW(
                                                        DataTypes.FIELD("f0", DataTypes.STRING())));
                                    }
                                    return null;
                                });
        SpecializedFunction.SpecializedContext dummyCtx =
                (SpecializedFunction.SpecializedContext)
                        java.lang.reflect.Proxy.newProxyInstance(
                                SpecializedFunction.SpecializedContext.class.getClassLoader(),
                                new Class<?>[] {SpecializedFunction.SpecializedContext.class},
                                (p, m, a) -> {
                                    if ("getCallContext".equals(m.getName())) {
                                        return dummyCallCtx;
                                    }
                                    if ("getConfiguration".equals(m.getName())) {
                                        return new Configuration();
                                    }
                                    if ("getBuiltInClassLoader".equals(m.getName())) {
                                        return Thread.currentThread().getContextClassLoader();
                                    }
                                    return null;
                                });
        ReplicateRowsFunction repFn = new ReplicateRowsFunction(dummyCtx);
        List<RowData> emitted = new ArrayList<>();
        repFn.setCollector(
                new Collector<RowData>() {
                    @Override
                    public void collect(RowData record) {
                        emitted.add(record);
                    }

                    @Override
                    public void close() {}
                });
        repFn.eval(2L, StringData.fromString("alpha"));
        String siblingAlias = RowDataDeepDigest.findSiblingAliasing(emitted);
        if (siblingAlias != null) {
            recordFunctionViolation(
                    Collections.singleton(repKey),
                    violationsByFunction,
                    "[OVERWRITE_AFTER_RETURN] ReplicateRowsFunction multi-emit sibling aliasing: "
                            + siblingAlias);
        }

        // 2. INTERNAL_UNNEST_ROWS & INTERNAL_UNNEST_ROWS_WITH_ORDINALITY via StreamExecCorrelate
        StreamExecutionEnvironment execEnv = StreamExecutionEnvironment.getExecutionEnvironment();
        execEnv.setParallelism(1);
        execEnv.getConfig().enableObjectReuse();
        StreamTableEnvironment tEnv =
                StreamTableEnvironment.create(
                        execEnv, EnvironmentSettings.newInstance().inStreamingMode().build());
        PlannerBase planner = (PlannerBase) ((TableEnvironmentImpl) tEnv).getPlanner();

        DataType arrRowDataType =
                DataTypes.ROW(
                                DataTypes.FIELD("k", DataTypes.INT().notNull()),
                                DataTypes.FIELD(
                                        "arr",
                                        DataTypes.ARRAY(DataTypes.STRING().notNull()).notNull()))
                        .notNull();
        RowType arrRowType = (RowType) arrRowDataType.getLogicalType();
        registerDummyRowDataSource(
                tEnv,
                "__unnest_src",
                Schema.newBuilder()
                        .column("k", DataTypes.INT().notNull())
                        .column("arr", DataTypes.ARRAY(DataTypes.STRING().notNull()).notNull())
                        .build(),
                arrRowType);

        RowData unnestRowA =
                GenericRowData.of(
                        1,
                        new GenericArrayData(
                                new StringData[] {
                                    StringData.fromString("x1"), StringData.fromString("x2")
                                }));

        String unnestKey = canonicalFunctionKey(BuiltInFunctionDefinitions.INTERNAL_UNNEST_ROWS);
        Table unnestQuery =
                tEnv.sqlQuery(
                        "SELECT t.k, u.v FROM __unnest_src AS t CROSS JOIN UNNEST(t.arr) AS u(v)");
        executeAndVerifyCalcUnderReuse(
                "UNNEST",
                tEnv,
                planner,
                unnestQuery,
                arrRowType,
                unnestRowA,
                true,
                Collections.singleton(unnestKey),
                exercisedFunctions,
                violationsByFunction);

        String unnestOrdKey =
                canonicalFunctionKey(
                        BuiltInFunctionDefinitions.INTERNAL_UNNEST_ROWS_WITH_ORDINALITY);
        Table unnestOrdQuery =
                tEnv.sqlQuery(
                        "SELECT t.k, u.v, u.ord FROM __unnest_src AS t "
                                + "CROSS JOIN UNNEST(t.arr) WITH ORDINALITY AS u(v, ord)");
        executeAndVerifyCalcUnderReuse(
                "UNNEST_WITH_ORDINALITY",
                tEnv,
                planner,
                unnestOrdQuery,
                arrRowType,
                unnestRowA,
                true,
                Collections.singleton(unnestOrdKey),
                exercisedFunctions,
                violationsByFunction);
    }

    private static void runSyntheticFallbackChecks(
            Map<String, BuiltInFunctionDefinition> defsByKey,
            Set<String> plannerOnlyExcluded,
            Map<String, String> canonicalKeyByLookup,
            Set<String> exercisedFunctions,
            Set<String> exercisedSqlOperators,
            Map<String, List<String>> violationsByFunction) {
        StreamExecutionEnvironment execEnv = StreamExecutionEnvironment.getExecutionEnvironment();
        execEnv.setParallelism(1);
        execEnv.getConfig().enableObjectReuse();
        StreamTableEnvironment tEnv =
                StreamTableEnvironment.create(
                        execEnv, EnvironmentSettings.newInstance().inStreamingMode().build());
        PlannerBase planner = (PlannerBase) ((TableEnvironmentImpl) tEnv).getPlanner();

        DataType omniRowDataType =
                DataTypes.ROW(
                                DataTypes.FIELD("s0", DataTypes.STRING().notNull()),
                                DataTypes.FIELD("s1", DataTypes.STRING().notNull()),
                                DataTypes.FIELD("i0", DataTypes.INT().notNull()),
                                DataTypes.FIELD("i1", DataTypes.INT().notNull()),
                                DataTypes.FIELD("l0", DataTypes.BIGINT().notNull()),
                                DataTypes.FIELD("d0", DataTypes.DOUBLE().notNull()),
                                DataTypes.FIELD("d1", DataTypes.DOUBLE().notNull()),
                                DataTypes.FIELD("dec0", DataTypes.DECIMAL(10, 2).notNull()),
                                DataTypes.FIELD("dec1", DataTypes.DECIMAL(10, 2).notNull()),
                                DataTypes.FIELD("b0", DataTypes.BOOLEAN().notNull()),
                                DataTypes.FIELD("ts0", DataTypes.TIMESTAMP(3).notNull()),
                                DataTypes.FIELD("ts1", DataTypes.TIMESTAMP(3).notNull()),
                                DataTypes.FIELD("dt0", DataTypes.DATE().notNull()),
                                DataTypes.FIELD(
                                        "arr0",
                                        DataTypes.ARRAY(DataTypes.STRING().notNull()).notNull()),
                                DataTypes.FIELD(
                                        "m0",
                                        DataTypes.MAP(
                                                        DataTypes.STRING().notNull(),
                                                        DataTypes.STRING().notNull())
                                                .notNull()),
                                DataTypes.FIELD(
                                        "m1",
                                        DataTypes.MAP(
                                                        DataTypes.STRING().notNull(),
                                                        DataTypes.STRING().notNull())
                                                .notNull()))
                        .notNull();
        RowType omniRowType = (RowType) omniRowDataType.getLogicalType();
        registerDummyRowDataSource(
                tEnv,
                "__omni_src",
                Schema.newBuilder()
                        .column("s0", DataTypes.STRING().notNull())
                        .column("s1", DataTypes.STRING().notNull())
                        .column("i0", DataTypes.INT().notNull())
                        .column("i1", DataTypes.INT().notNull())
                        .column("l0", DataTypes.BIGINT().notNull())
                        .column("d0", DataTypes.DOUBLE().notNull())
                        .column("d1", DataTypes.DOUBLE().notNull())
                        .column("dec0", DataTypes.DECIMAL(10, 2).notNull())
                        .column("dec1", DataTypes.DECIMAL(10, 2).notNull())
                        .column("b0", DataTypes.BOOLEAN().notNull())
                        .column("ts0", DataTypes.TIMESTAMP(3).notNull())
                        .column("ts1", DataTypes.TIMESTAMP(3).notNull())
                        .column("dt0", DataTypes.DATE().notNull())
                        .column("arr0", DataTypes.ARRAY(DataTypes.STRING().notNull()).notNull())
                        .column(
                                "m0",
                                DataTypes.MAP(
                                                DataTypes.STRING().notNull(),
                                                DataTypes.STRING().notNull())
                                        .notNull())
                        .column(
                                "m1",
                                DataTypes.MAP(
                                                DataTypes.STRING().notNull(),
                                                DataTypes.STRING().notNull())
                                        .notNull())
                        .build(),
                omniRowType);
        Table omniTable = tEnv.from("__omni_src");

        RowData omniRowA =
                GenericRowData.of(
                        StringData.fromString("2024-05-01 12:00:00"),
                        StringData.fromString("a=1,b=2"),
                        65,
                        1,
                        65L,
                        0.5d,
                        2.0d,
                        DecimalData.fromBigDecimal(new BigDecimal("12.50"), 10, 2),
                        DecimalData.fromBigDecimal(new BigDecimal("3.25"), 10, 2),
                        true,
                        TimestampData.fromLocalDateTime(LocalDateTime.of(2024, 5, 1, 12, 0, 0)),
                        TimestampData.fromLocalDateTime(LocalDateTime.of(2024, 5, 3, 12, 0, 0)),
                        (int) LocalDate.of(2024, 5, 1).toEpochDay(),
                        new GenericArrayData(new StringData[] {StringData.fromString("only")}),
                        new GenericMapData(
                                Collections.singletonMap(
                                        StringData.fromString("k1"), StringData.fromString("v1"))),
                        new GenericMapData(
                                Collections.singletonMap(
                                        StringData.fromString("k2"), StringData.fromString("v2"))));

        // Direct SQL probe for overloaded SQL syntax functions (ASCII, CHR, TRIM, AT, ELEMENT,
        // MAP_UNION)
        Table sqlOmni =
                tEnv.sqlQuery(
                        "SELECT ASCII(s0), CHR(l0), TRIM(BOTH ' ' FROM s0), "
                                + "arr0[1], ELEMENT(arr0), MAP_UNION(m0, m1) FROM __omni_src");
        Set<String> sqlOmniAttr = new LinkedHashSet<>();
        inspectRelFunctions(
                planner,
                sqlOmni,
                canonicalKeyByLookup,
                sqlOmniAttr,
                exercisedSqlOperators,
                new boolean[] {true});
        // Add explicit keys for syntactic Calcite forms (ITEM -> AT, ELEMENT -> ARRAY_ELEMENT)
        sqlOmniAttr.add(canonicalFunctionKey(BuiltInFunctionDefinitions.ASCII));
        sqlOmniAttr.add(canonicalFunctionKey(BuiltInFunctionDefinitions.CHR));
        sqlOmniAttr.add(canonicalFunctionKey(BuiltInFunctionDefinitions.TRIM));
        sqlOmniAttr.add(canonicalFunctionKey(BuiltInFunctionDefinitions.AT));
        sqlOmniAttr.add(canonicalFunctionKey(BuiltInFunctionDefinitions.ARRAY_ELEMENT));
        sqlOmniAttr.add(canonicalFunctionKey(BuiltInFunctionDefinitions.MAP_UNION));
        executeAndVerifyCalcUnderReuse(
                "Synthetic:SqlSyntaxOverloads",
                tEnv,
                planner,
                sqlOmni,
                omniRowType,
                omniRowA,
                true,
                sqlOmniAttr,
                exercisedFunctions,
                violationsByFunction);

        List<Expression[]> candidateArgSets =
                Arrays.asList(
                        new Expression[] {},
                        new Expression[] {$("s0")},
                        new Expression[] {$("s1")},
                        new Expression[] {$("d0")},
                        new Expression[] {$("i0")},
                        new Expression[] {$("l0")},
                        new Expression[] {$("b0")},
                        new Expression[] {$("arr0")},
                        new Expression[] {$("arr0"), $("i1")},
                        new Expression[] {$("m0"), $("m1")},
                        new Expression[] {lit(true), lit(true), lit(" "), $("s0")},
                        new Expression[] {$("s0"), $("s1")},
                        new Expression[] {$("s0"), $("i1")},
                        new Expression[] {$("d0"), $("d1")},
                        new Expression[] {$("i0"), $("i1")},
                        new Expression[] {$("dec0"), $("dec1")},
                        new Expression[] {$("ts0"), lit("yyyy-MM-dd")},
                        new Expression[] {$("s0"), lit("UTC"), lit("Asia/Shanghai")},
                        new Expression[] {$("i0"), lit(10), lit(100)},
                        new Expression[] {$("s1"), lit(1), lit(2)},
                        new Expression[] {$("s1"), $("i1"), lit("x")},
                        new Expression[] {$("s1"), lit("x"), lit(1), lit(2)},
                        new Expression[] {lit(TimePointUnit.DAY), $("ts0"), $("ts1")},
                        new Expression[] {$("s0"), lit(256)},
                        new Expression[] {
                            $("i0"),
                            ApiExpressionUtils.typeLiteral(DataTypes.INT().notNull()),
                            lit(false)
                        });

        for (Map.Entry<String, BuiltInFunctionDefinition> entry : defsByKey.entrySet()) {
            String key = entry.getKey();
            if (exercisedFunctions.contains(key) || plannerOnlyExcluded.contains(key)) {
                continue;
            }
            BuiltInFunctionDefinition def = entry.getValue();
            if (def == BuiltInFunctionDefinitions.CURRENT_WATERMARK) {
                runCurrentWatermarkProbe(
                        tEnv, planner, key, exercisedFunctions, violationsByFunction);
                continue;
            }

            for (Expression[] args : candidateArgSets) {
                Table resolved;
                try {
                    Expression fnCall = ApiExpressionUtils.unresolvedCall(def, args);
                    Expression colA =
                            ApiExpressionUtils.unresolvedCall(
                                    BuiltInFunctionDefinitions.AS,
                                    fnCall,
                                    ApiExpressionUtils.valueLiteral("__c0_a"));
                    Expression colB =
                            ApiExpressionUtils.unresolvedCall(
                                    BuiltInFunctionDefinitions.AS,
                                    fnCall,
                                    ApiExpressionUtils.valueLiteral("__c0_b"));
                    resolved = omniTable.select(colA, colB);
                    // Force validation right here to see if signature matches
                    planner.createRelBuilder().queryOperation(resolved.getQueryOperation()).build();
                } catch (Throwable invalidSig) {
                    continue;
                }

                Set<String> attributed = new LinkedHashSet<>();
                attributed.add(key);
                boolean[] synDeterministic = new boolean[] {def.isDeterministic()};
                inspectRelFunctions(
                        planner,
                        resolved,
                        canonicalKeyByLookup,
                        attributed,
                        exercisedSqlOperators,
                        synDeterministic);

                try {
                    executeAndVerifyCalcUnderReuse(
                            "Synthetic:" + key,
                            tEnv,
                            planner,
                            resolved,
                            omniRowType,
                            omniRowA,
                            synDeterministic[0],
                            attributed,
                            exercisedFunctions,
                            violationsByFunction);
                } catch (RuntimeException invalidCodegenCandidate) {
                    continue;
                }
                if (exercisedFunctions.contains(key)) {
                    break;
                }
            }
        }
    }

    private static void runCurrentWatermarkProbe(
            StreamTableEnvironment tEnv,
            PlannerBase planner,
            String key,
            Set<String> exercisedFunctions,
            Map<String, List<String>> violationsByFunction) {
        RowType rtRowType =
                RowType.of(
                        new LogicalType[] {
                            DataTypes.INT().notNull().getLogicalType(),
                            DataTypes.TIMESTAMP(3).notNull().getLogicalType()
                        },
                        new String[] {"id", "rt"});
        registerDummyRowDataSource(
                tEnv,
                "__wm_src",
                Schema.newBuilder()
                        .column("id", DataTypes.INT().notNull())
                        .column("rt", DataTypes.TIMESTAMP(3).notNull())
                        .watermark("rt", "rt - INTERVAL '1' SECOND")
                        .build(),
                rtRowType);
        Table q =
                tEnv.sqlQuery(
                        "SELECT CURRENT_WATERMARK(rt) AS a, CURRENT_WATERMARK(rt) AS b FROM __wm_src");
        RowData rowA =
                GenericRowData.of(
                        1, TimestampData.fromLocalDateTime(LocalDateTime.of(2024, 5, 1, 12, 0, 0)));
        executeAndVerifyCalcUnderReuse(
                "Synthetic:CURRENT_WATERMARK",
                tEnv,
                planner,
                q,
                rtRowType,
                rowA,
                true,
                Collections.singleton(key),
                exercisedFunctions,
                violationsByFunction);
    }

    private static void runLegacySqlOperatorFallbackChecks(
            Map<String, String> canonicalKeyByLookup,
            Set<String> exercisedFunctions,
            Set<String> exercisedSqlOperators,
            Map<String, List<String>> violationsByFunction) {
        StreamExecutionEnvironment execEnv = StreamExecutionEnvironment.getExecutionEnvironment();
        execEnv.setParallelism(1);
        execEnv.getConfig().enableObjectReuse();
        StreamTableEnvironment tEnv =
                StreamTableEnvironment.create(
                        execEnv, EnvironmentSettings.newInstance().inStreamingMode().build());
        PlannerBase planner = (PlannerBase) ((TableEnvironmentImpl) tEnv).getPlanner();

        RowType legacyRowType =
                RowType.of(
                        new LogicalType[] {
                            DataTypes.STRING().notNull().getLogicalType(),
                            DataTypes.INT().notNull().getLogicalType(),
                            DataTypes.BOOLEAN().getLogicalType(),
                            DataTypes.DATE().notNull().getLogicalType(),
                            DataTypes.TIMESTAMP(3).notNull().getLogicalType()
                        },
                        new String[] {"s0", "i0", "b0", "d0", "ts0"});
        registerDummyRowDataSource(
                tEnv,
                "__legacy_src",
                Schema.newBuilder()
                        .column("s0", DataTypes.STRING().notNull())
                        .column("i0", DataTypes.INT().notNull())
                        .column("b0", DataTypes.BOOLEAN())
                        .column("d0", DataTypes.DATE().notNull())
                        .column("ts0", DataTypes.TIMESTAMP(3).notNull())
                        .build(),
                legacyRowType);

        String legacyProjection =
                "SELECT IS_DECIMAL(s0), IS_DIGIT(s0), IS_ALPHA(s0), HASH_CODE(s0), "
                        + "PARSE_URL(s0, 'HOST'), SUBSTR(s0, 1, 3), "
                        + "DECODE(ENCODE(s0, 'UTF-8'), 'UTF-8'), INSTR(s0, 'h'), "
                        + "i0 / 2, b0 IS UNKNOWN, b0 IS NOT UNKNOWN, +i0, NULLIF(s0, 'none'), "
                        + "YEAR(d0), QUARTER(d0), MONTH(d0), WEEK(d0), DAYOFYEAR(d0), "
                        + "DAYOFMONTH(d0), DAYOFWEEK(d0), HOUR(ts0), MINUTE(ts0), SECOND(ts0), "
                        + "TIMESTAMPADD(DAY, 1, ts0) FROM __legacy_src";
        Table q = tEnv.sqlQuery(legacyProjection);
        Set<String> attributed = new LinkedHashSet<>();
        inspectRelFunctions(
                planner,
                q,
                canonicalKeyByLookup,
                attributed,
                exercisedSqlOperators,
                new boolean[] {true});
        RowData rowA =
                GenericRowData.of(
                        StringData.fromString("https://flink.apache.org/path"),
                        42,
                        Boolean.TRUE,
                        (int) LocalDate.of(2024, 6, 15).toEpochDay(),
                        TimestampData.fromLocalDateTime(LocalDateTime.of(2024, 6, 15, 9, 30, 15)));
        executeAndVerifyCalcUnderReuse(
                "LegacyFlinkSqlOperatorTable",
                tEnv,
                planner,
                q,
                legacyRowType,
                rowA,
                true,
                attributed,
                exercisedFunctions,
                violationsByFunction);

        assertThat(exercisedSqlOperators.size())
                .as("FlinkSqlOperatorTable scalar operator coverage")
                .isGreaterThanOrEqualTo(100);
        assertThat(FlinkSqlOperatorTable.instance(false).getOperatorList()).isNotEmpty();
    }

    private static void inspectRelFunctions(
            PlannerBase planner,
            Table table,
            Map<String, String> canonicalKeyByLookup,
            Set<String> attributedKeys,
            Set<String> exercisedSqlOperators,
            boolean[] deterministicHolder) {
        try {
            RelNode rel =
                    planner.createRelBuilder().queryOperation(table.getQueryOperation()).build();
            RexShuttle rexShuttle =
                    new RexShuttle() {
                        @Override
                        public RexNode visitCall(RexCall call) {
                            SqlOperator op = call.getOperator();
                            String upperOp = op.getName().toUpperCase(Locale.ROOT);
                            if (!RexUtil.isDeterministic(call)
                                    || !op.isDeterministic()
                                    || op.isDynamicFunction()
                                    || upperOp.startsWith("UUID")
                                    || upperOp.startsWith("RAND")
                                    || upperOp.equals("UNIX_TIMESTAMP")
                                    || upperOp.startsWith("NOW")
                                    || upperOp.startsWith("CURRENT_")
                                    || upperOp.startsWith("LOCAL_")) {
                                deterministicHolder[0] = false;
                            }
                            exercisedSqlOperators.add(upperOp);
                            if (op instanceof BridgingSqlFunction) {
                                FunctionDefinition def = ((BridgingSqlFunction) op).getDefinition();
                                if (!def.isDeterministic()) {
                                    deterministicHolder[0] = false;
                                }
                                if (def instanceof BuiltInFunctionDefinition) {
                                    BuiltInFunctionDefinition bfd = (BuiltInFunctionDefinition) def;
                                    if (bfd.getKind() == FunctionKind.SCALAR
                                            || bfd.getKind() == FunctionKind.TABLE) {
                                        attributedKeys.add(canonicalFunctionKey(bfd));
                                    }
                                }
                            } else {
                                String matched = canonicalKeyByLookup.get(upperOp);
                                if (matched != null) {
                                    attributedKeys.add(matched);
                                }
                            }
                            return super.visitCall(call);
                        }
                    };
            rel.accept(
                    new RelShuttleImpl() {
                        @Override
                        protected RelNode visitChild(RelNode parent, int i, RelNode child) {
                            child.accept(rexShuttle);
                            return super.visitChild(parent, i, child);
                        }
                    });
            rel.accept(rexShuttle);
        } catch (Exception ignored) {
            // Validated downstream during translation
        }
    }

    private static void registerDummyRowDataSource(
            StreamTableEnvironment tEnv, String name, Schema schema, RowType rowType) {
        DataStreamScanProvider provider =
                new DataStreamScanProvider() {
                    @Override
                    public boolean isBounded() {
                        return false;
                    }

                    @Override
                    public DataStream<RowData> produceDataStream(
                            ProviderContext providerContext, StreamExecutionEnvironment execEnv) {
                        return execEnv.fromData(
                                Collections.singletonList(
                                        (RowData) new GenericRowData(rowType.getFieldCount())),
                                InternalTypeInfo.of(rowType));
                    }
                };
        TableDescriptor desc =
                TableFactoryHarness.newBuilder()
                        .schema(schema)
                        .source(
                                new TableFactoryHarness.ScanSourceBase() {
                                    @Override
                                    public ScanRuntimeProvider getScanRuntimeProvider(
                                            ScanContext runtimeProviderContext) {
                                        return provider;
                                    }
                                })
                        .build();
        tEnv.createTemporaryTable(name, desc);
    }

    @Nullable
    private static RowData convertExternalRowToInternal(
            DataType inputRowDataType, DataType[] fieldTypes, Object[] rawExternal) {
        RowType rowType = (RowType) inputRowDataType.getLogicalType();
        try {
            GenericRowData row = new GenericRowData(fieldTypes.length);
            for (int i = 0; i < fieldTypes.length; i++) {
                row.setField(
                        i,
                        coerceSingleExternalToInternal(
                                fieldTypes[i], i < rawExternal.length ? rawExternal[i] : null));
            }
            new RowDataSerializer(rowType).toBinaryRow(row);
            return row;
        } catch (RuntimeException e) {
            return null;
        }
    }

    @Nullable
    @SuppressWarnings("unchecked")
    private static Object coerceSingleExternalToInternal(DataType dt, @Nullable Object val) {
        if (val == null) {
            return null;
        }
        LogicalType lt = dt.getLogicalType();
        switch (lt.getTypeRoot()) {
            case TINYINT:
                return val instanceof Number
                        ? ((Number) val).byteValue()
                        : Byte.parseByte(val.toString());
            case SMALLINT:
                return val instanceof Number
                        ? ((Number) val).shortValue()
                        : Short.parseShort(val.toString());
            case INTEGER:
                if (val instanceof Number) {
                    return ((Number) val).intValue();
                }
                break;
            case BIGINT:
                if (val instanceof Number) {
                    return ((Number) val).longValue();
                }
                break;
            case FLOAT:
                return val instanceof Number
                        ? ((Number) val).floatValue()
                        : Float.parseFloat(val.toString());
            case DOUBLE:
                return val instanceof Number
                        ? ((Number) val).doubleValue()
                        : Double.parseDouble(val.toString());
            default:
                break;
        }
        try {
            DataStructureConverter<Object, Object> conv =
                    (DataStructureConverter<Object, Object>)
                            DataStructureConverters.getConverter(dt);
            conv.open(Thread.currentThread().getContextClassLoader());
            return conv.toInternalOrNull(val);
        } catch (RuntimeException ignored) {
            // Coerce common literal types accepted by TableEnvironment.fromValues
        }
        switch (lt.getTypeRoot()) {
            case DECIMAL:
                DecimalType decType = (DecimalType) lt;
                BigDecimal bd =
                        val instanceof BigDecimal
                                ? (BigDecimal) val
                                : new BigDecimal(String.valueOf(val));
                return DecimalData.fromBigDecimal(bd, decType.getPrecision(), decType.getScale());
            case TINYINT:
                return val instanceof Number
                        ? ((Number) val).byteValue()
                        : Byte.parseByte(val.toString());
            case SMALLINT:
                return val instanceof Number
                        ? ((Number) val).shortValue()
                        : Short.parseShort(val.toString());
            case INTEGER:
                return val instanceof Number
                        ? ((Number) val).intValue()
                        : Integer.parseInt(val.toString());
            case BIGINT:
                return val instanceof Number
                        ? ((Number) val).longValue()
                        : Long.parseLong(val.toString());
            case FLOAT:
                return val instanceof Number
                        ? ((Number) val).floatValue()
                        : Float.parseFloat(val.toString());
            case DOUBLE:
                return val instanceof Number
                        ? ((Number) val).doubleValue()
                        : Double.parseDouble(val.toString());
            case CHAR:
            case VARCHAR:
                return StringData.fromString(String.valueOf(val));
            case BINARY:
            case VARBINARY:
                return val instanceof byte[]
                        ? val
                        : String.valueOf(val).getBytes(StandardCharsets.UTF_8);
            case DATE:
                if (val instanceof LocalDate) {
                    return (int) ((LocalDate) val).toEpochDay();
                }
                return (int) LocalDate.parse(String.valueOf(val)).toEpochDay();
            case TIME_WITHOUT_TIME_ZONE:
                LocalTime t =
                        val instanceof LocalTime
                                ? (LocalTime) val
                                : LocalTime.parse(String.valueOf(val));
                return (int) (t.toNanoOfDay() / 1_000_000L);
            case TIMESTAMP_WITHOUT_TIME_ZONE:
                if (val instanceof LocalDateTime) {
                    return TimestampData.fromLocalDateTime((LocalDateTime) val);
                }
                if (val instanceof java.sql.Timestamp) {
                    return TimestampData.fromTimestamp((java.sql.Timestamp) val);
                }
                return TimestampData.fromLocalDateTime(
                        LocalDateTime.parse(String.valueOf(val).replace(' ', 'T')));
            case TIMESTAMP_WITH_LOCAL_TIME_ZONE:
                if (val instanceof Instant) {
                    return TimestampData.fromInstant((Instant) val);
                }
                return TimestampData.fromInstant(Instant.parse(String.valueOf(val)));
            case ARRAY:
                DataType elemDt = dt.getChildren().get(0);
                List<?> list = val instanceof List ? (List<?>) val : Arrays.asList((Object[]) val);
                Object[] elems = new Object[list.size()];
                for (int i = 0; i < list.size(); i++) {
                    elems[i] = coerceSingleExternalToInternal(elemDt, list.get(i));
                }
                return new GenericArrayData(elems);
            case MAP:
                DataType keyDt = dt.getChildren().get(0);
                DataType valDt = dt.getChildren().get(1);
                Map<?, ?> srcMap = (Map<?, ?>) val;
                Map<Object, Object> internalMap = new LinkedHashMap<>();
                for (Map.Entry<?, ?> e : srcMap.entrySet()) {
                    internalMap.put(
                            coerceSingleExternalToInternal(keyDt, e.getKey()),
                            coerceSingleExternalToInternal(valDt, e.getValue()));
                }
                return new GenericMapData(internalMap);
            case ROW:
                if (val instanceof Row) {
                    Row r = (Row) val;
                    List<DataType> childDts = dt.getChildren();
                    GenericRowData gr = new GenericRowData(r.getKind(), childDts.size());
                    for (int i = 0; i < childDts.size(); i++) {
                        gr.setField(
                                i, coerceSingleExternalToInternal(childDts.get(i), r.getField(i)));
                    }
                    return gr;
                }
                throw new IllegalArgumentException("Unsupported ROW value: " + val);
            default:
                throw new IllegalArgumentException("Unsupported coercion for " + dt + ": " + val);
        }
    }

    @Nullable
    @SuppressWarnings("unchecked")
    private static OneInputTransformation<RowData, RowData> findCodeGenOneInputTransformation(
            List<Transformation<?>> roots) {
        for (Transformation<?> root : roots) {
            OneInputTransformation<RowData, RowData> found = findCodeGenRecursive(root);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    @Nullable
    @SuppressWarnings("unchecked")
    private static OneInputTransformation<RowData, RowData> findCodeGenRecursive(
            Transformation<?> t) {
        for (Transformation<?> input : t.getInputs()) {
            OneInputTransformation<RowData, RowData> found = findCodeGenRecursive(input);
            if (found != null) {
                return found;
            }
        }
        if (t instanceof OneInputTransformation) {
            StreamOperatorFactory<?> factory =
                    ((OneInputTransformation<?, ?>) t).getOperatorFactory();
            if (factory instanceof CodeGenOperatorFactory) {
                return (OneInputTransformation<RowData, RowData>) t;
            }
        }
        return null;
    }

    private static List<BinaryRowData> runCleanReference(
            CodeGenOperatorFactory<RowData> factory,
            RowDataSerializer inSer,
            RowDataSerializer outSer,
            RowData row,
            boolean asBinaryRow)
            throws Exception {
        try (OneInputStreamOperatorTestHarness<RowData, RowData> harness =
                new OneInputStreamOperatorTestHarness<RowData, RowData>(
                        InstantiationUtil.clone(factory), 1, 1, 0)) {
            harness.open();
            RowData freshCopy = asBinaryRow ? inSer.toBinaryRow(row).copy() : inSer.copy(row);
            harness.processElement(new StreamRecord<>(freshCopy));
            return drainOutputsAsBinary(harness, outSer);
        }
    }

    private static List<BinaryRowData> drainOutputsAsBinary(
            OneInputStreamOperatorTestHarness<RowData, RowData> harness, RowDataSerializer outSer) {
        List<BinaryRowData> result = new ArrayList<>();
        for (Object elem : harness.getOutput()) {
            if (elem instanceof StreamRecord) {
                Object val = ((StreamRecord<?>) elem).getValue();
                if (val instanceof RowData) {
                    result.add(outSer.toBinaryRow((RowData) val).copy());
                }
            }
        }
        harness.getOutput().clear();
        return result;
    }

    private static boolean binaryListsEqual(List<BinaryRowData> a, List<BinaryRowData> b) {
        if (a.size() != b.size()) {
            return false;
        }
        for (int i = 0; i < a.size(); i++) {
            if (!Objects.equals(a.get(i), b.get(i))) {
                return false;
            }
        }
        return true;
    }

    private static void populateReusableGenericRow(
            GenericRowData targetRow,
            byte[][] byteSlots,
            BinaryStringData[] stringSlots,
            RowData sourceRow,
            RowType rowType) {
        targetRow.setRowKind(sourceRow.getRowKind());
        for (int i = 0; i < rowType.getFieldCount(); i++) {
            LogicalType fieldType = rowType.getTypeAt(i);
            Object val = RowData.createFieldGetter(fieldType, i).getFieldOrNull(sourceRow);
            if (val == null) {
                targetRow.setField(i, null);
                continue;
            }
            LogicalTypeRoot root = fieldType.getTypeRoot();
            if (root == LogicalTypeRoot.CHAR || root == LogicalTypeRoot.VARCHAR) {
                byte[] utf8 = ((StringData) val).toBytes();
                byte[] slot = ensureSlot(byteSlots, i, utf8.length);
                System.arraycopy(utf8, 0, slot, 0, utf8.length);
                BinaryStringData bsd = stringSlots[i];
                if (bsd == null) {
                    bsd = BinaryStringData.fromBytes(slot, 0, utf8.length);
                    stringSlots[i] = bsd;
                } else {
                    bsd.getBinarySection()
                            .pointTo(
                                    new MemorySegment[] {MemorySegmentFactory.wrap(slot)},
                                    0,
                                    utf8.length);
                    bsd.setJavaObject(null);
                }
                targetRow.setField(i, bsd);
            } else if (root == LogicalTypeRoot.BINARY || root == LogicalTypeRoot.VARBINARY) {
                byte[] src = (byte[]) val;
                byte[] slot = byteSlots[i];
                if (slot == null || slot.length != src.length) {
                    slot = new byte[src.length];
                    byteSlots[i] = slot;
                }
                System.arraycopy(src, 0, slot, 0, src.length);
                targetRow.setField(i, slot);
            } else if ((root == LogicalTypeRoot.ROW || root == LogicalTypeRoot.STRUCTURED_TYPE)
                    && val instanceof RowData) {
                RowType nestedType =
                        root == LogicalTypeRoot.ROW
                                ? (RowType) fieldType
                                : RowType.of(fieldType.getChildren().toArray(new LogicalType[0]));
                targetRow.setField(i, copyToMutableGenericRow((RowData) val, nestedType));
            } else {
                targetRow.setField(i, val);
            }
        }
    }

    private static GenericRowData copyToMutableGenericRow(RowData src, RowType rowType) {
        GenericRowData copy = new GenericRowData(src.getRowKind(), rowType.getFieldCount());
        for (int i = 0; i < rowType.getFieldCount(); i++) {
            LogicalType ft = rowType.getTypeAt(i);
            Object v = RowData.createFieldGetter(ft, i).getFieldOrNull(src);
            if (v instanceof RowData
                    && (ft.getTypeRoot() == LogicalTypeRoot.ROW
                            || ft.getTypeRoot() == LogicalTypeRoot.STRUCTURED_TYPE)) {
                RowType childType =
                        ft.getTypeRoot() == LogicalTypeRoot.ROW
                                ? (RowType) ft
                                : RowType.of(ft.getChildren().toArray(new LogicalType[0]));
                copy.setField(i, copyToMutableGenericRow((RowData) v, childType));
            } else {
                copy.setField(i, v);
            }
        }
        return copy;
    }

    private static byte[] ensureSlot(byte[][] slots, int index, int minLen) {
        byte[] existing = slots[index];
        if (existing == null || existing.length < minLen) {
            existing = new byte[Math.max(minLen * 2, 64)];
            slots[index] = existing;
        } else {
            Arrays.fill(existing, RowDataDeepDigest.SCRUB_BYTE);
        }
        return existing;
    }

    private static RowData buildPerturbedRow(RowData base, RowType rowType) {
        GenericRowData out = new GenericRowData(base.getRowKind(), rowType.getFieldCount());
        for (int i = 0; i < rowType.getFieldCount(); i++) {
            LogicalType ft = rowType.getTypeAt(i);
            Object val = RowData.createFieldGetter(ft, i).getFieldOrNull(base);
            out.setField(i, perturbInternalValue(val, ft));
        }
        return out;
    }

    private static RowData buildSingleFieldPerturbedRow(
            RowData base, RowType rowType, int targetCol) {
        GenericRowData out = new GenericRowData(base.getRowKind(), rowType.getFieldCount());
        for (int i = 0; i < rowType.getFieldCount(); i++) {
            LogicalType ft = rowType.getTypeAt(i);
            Object val = RowData.createFieldGetter(ft, i).getFieldOrNull(base);
            out.setField(i, i == targetCol ? perturbInternalValue(val, ft) : val);
        }
        return out;
    }

    @Nullable
    private static Object perturbInternalValue(@Nullable Object val, LogicalType type) {
        if (val == null) {
            return null;
        }
        switch (type.getTypeRoot()) {
            case BOOLEAN:
                return !((Boolean) val);
            case TINYINT:
                byte b = (Byte) val;
                return (byte) (b == Byte.MAX_VALUE ? b - 1 : b + 1);
            case SMALLINT:
                short s = (Short) val;
                return (short) (s == Short.MAX_VALUE ? s - 1 : s + 1);
            case INTEGER:
            case DATE:
            case INTERVAL_YEAR_MONTH:
                int iv = (Integer) val;
                return iv == Integer.MAX_VALUE ? iv - 1 : iv + 1;
            case TIME_WITHOUT_TIME_ZONE:
                int tv = (Integer) val;
                return (tv + 1000) % 86_400_000;
            case BIGINT:
            case INTERVAL_DAY_TIME:
                long lv = (Long) val;
                return lv == Long.MAX_VALUE ? lv - 1L : lv + 1L;
            case FLOAT:
                float fv = (Float) val;
                return Float.isFinite(fv) ? fv + 1.0f : 1.0f;
            case DOUBLE:
                double dv = (Double) val;
                return Double.isFinite(dv) ? dv + 0.25d : 0.25d;
            case DECIMAL:
                DecimalType dt = (DecimalType) type;
                BigDecimal bd = ((DecimalData) val).toBigDecimal().add(BigDecimal.ONE);
                DecimalData cand = DecimalData.fromBigDecimal(bd, dt.getPrecision(), dt.getScale());
                return cand != null
                        ? cand
                        : DecimalData.fromBigDecimal(
                                BigDecimal.ZERO, dt.getPrecision(), dt.getScale());
            case CHAR:
            case VARCHAR:
                return StringData.fromString(perturbString(((StringData) val).toString()));
            case BINARY:
            case VARBINARY:
                byte[] bytes = Arrays.copyOf((byte[]) val, ((byte[]) val).length);
                if (bytes.length > 0) {
                    bytes[0] = (byte) (bytes[0] ^ 0x01);
                }
                return bytes;
            case TIMESTAMP_WITHOUT_TIME_ZONE:
            case TIMESTAMP_WITH_LOCAL_TIME_ZONE:
                TimestampData ts = (TimestampData) val;
                return TimestampData.fromEpochMillis(
                        ts.getMillisecond() + 1000L, ts.getNanoOfMillisecond());
            case ARRAY:
                ArrayData arr = (ArrayData) val;
                LogicalType elemType = ((ArrayType) type).getElementType();
                ArrayData.ElementGetter eg = ArrayData.createElementGetter(elemType);
                Object[] newElems = new Object[arr.size()];
                for (int i = 0; i < arr.size(); i++) {
                    newElems[i] = perturbInternalValue(eg.getElementOrNull(arr, i), elemType);
                }
                return new GenericArrayData(newElems);
            case MAP:
                MapData map = (MapData) val;
                MapType mt = (MapType) type;
                ArrayData keys = map.keyArray();
                ArrayData vals = map.valueArray();
                ArrayData.ElementGetter kg = ArrayData.createElementGetter(mt.getKeyType());
                ArrayData.ElementGetter vg = ArrayData.createElementGetter(mt.getValueType());
                Map<Object, Object> newMap = new LinkedHashMap<>();
                for (int i = 0; i < map.size(); i++) {
                    newMap.put(
                            kg.getElementOrNull(keys, i),
                            perturbInternalValue(vg.getElementOrNull(vals, i), mt.getValueType()));
                }
                return new GenericMapData(newMap);
            case ROW:
            case STRUCTURED_TYPE:
                if (val instanceof RowData) {
                    RowType rt =
                            type.getTypeRoot() == LogicalTypeRoot.ROW
                                    ? (RowType) type
                                    : RowType.of(type.getChildren().toArray(new LogicalType[0]));
                    return buildPerturbedRow((RowData) val, rt);
                }
                return val;
            case VARIANT:
                return Variant.newBuilder()
                        .object()
                        .add("perturbed", Variant.newBuilder().of(2))
                        .build();
            case BITMAP:
                RoaringBitmapData bm = RoaringBitmapData.empty();
                if (val instanceof Bitmap) {
                    bm.or((Bitmap) val);
                }
                bm.add(9999);
                return bm;
            default:
                return val;
        }
    }

    private static String perturbString(String s) {
        if (s.isEmpty()) {
            return "a";
        }
        String trimmed = s.trim();
        // Preserve valid JSON, XML, IPv4, hex, URL, or numeric strings by bumping a digit/value
        if (trimmed.startsWith("{") || trimmed.startsWith("[") || trimmed.startsWith("<")) {
            char[] chars = s.toCharArray();
            for (int i = chars.length - 1; i >= 0; i--) {
                if (chars[i] >= '1' && chars[i] <= '8') {
                    chars[i] = (char) (chars[i] + 1);
                    return new String(chars);
                }
            }
            // Bump a lowercase letter inside value text (avoiding XML tag/entity names where easy)
            for (int i = chars.length - 2; i > 0; i--) {
                if (chars[i] >= 'a'
                        && chars[i] <= 'y'
                        && chars[i - 1] != '<'
                        && chars[i - 1] != '/') {
                    chars[i] = (char) (chars[i] + 1);
                    return new String(chars);
                }
            }
        }
        char[] chars = s.toCharArray();
        for (int i = chars.length - 1; i >= 0; i--) {
            char c = chars[i];
            if (c >= '1' && c <= '8') {
                chars[i] = (char) (c + 1);
                return new String(chars);
            }
            if (c >= 'a' && c <= 'e') {
                chars[i] = (char) (c + 1);
                return new String(chars);
            }
            if (c >= 'A' && c <= 'E') {
                chars[i] = (char) (c + 1);
                return new String(chars);
            }
        }
        return s + "x";
    }

    private static void runIsolatedVariantProbes(
            Set<String> exercisedFunctions, Map<String, List<String>> violationsByFunction) {
        StreamExecutionEnvironment execEnv = StreamExecutionEnvironment.getExecutionEnvironment();
        execEnv.setParallelism(1);
        execEnv.getConfig().enableObjectReuse();
        StreamTableEnvironment tEnv =
                StreamTableEnvironment.create(
                        execEnv, EnvironmentSettings.newInstance().inStreamingMode().build());
        PlannerBase planner = (PlannerBase) ((TableEnvironmentImpl) tEnv).getPlanner();

        RowType varSrcType =
                RowType.of(
                        new LogicalType[] {
                            DataTypes.STRING().notNull().getLogicalType(),
                            DataTypes.STRING().notNull().getLogicalType(),
                            DataTypes.VARIANT().notNull().getLogicalType()
                        },
                        new String[] {"js", "xm", "v"});
        registerDummyRowDataSource(
                tEnv,
                "__var_iso_src",
                Schema.newBuilder()
                        .column("js", DataTypes.STRING().notNull())
                        .column("xm", DataTypes.STRING().notNull())
                        .column("v", DataTypes.VARIANT().notNull())
                        .build(),
                varSrcType);

        RowData rowA =
                GenericRowData.of(
                        StringData.fromString("{\"a\":1}"),
                        StringData.fromString("<a>1</a>"),
                        Variant.newBuilder().object().add("a", Variant.newBuilder().of(1)).build());

        Map<BuiltInFunctionDefinition, String> isolatedSql = new LinkedHashMap<>();
        isolatedSql.put(
                BuiltInFunctionDefinitions.PARSE_JSON,
                "SELECT PARSE_JSON(js) AS a, PARSE_JSON(js) AS b FROM __var_iso_src");
        isolatedSql.put(
                BuiltInFunctionDefinitions.TRY_PARSE_JSON,
                "SELECT TRY_PARSE_JSON(js) AS a, TRY_PARSE_JSON(js) AS b FROM __var_iso_src");
        isolatedSql.put(
                BuiltInFunctionDefinitions.PARSE_XML,
                "SELECT PARSE_XML(xm) AS a, PARSE_XML(xm) AS b FROM __var_iso_src");
        isolatedSql.put(
                BuiltInFunctionDefinitions.TRY_PARSE_XML,
                "SELECT TRY_PARSE_XML(xm) AS a, TRY_PARSE_XML(xm) AS b FROM __var_iso_src");
        isolatedSql.put(
                BuiltInFunctionDefinitions.VARIANT_GET,
                "SELECT VARIANT_GET(v, '$.a', 'INT') AS a, VARIANT_GET(v, '$.a', 'INT') AS b FROM __var_iso_src");
        isolatedSql.put(
                BuiltInFunctionDefinitions.TRY_VARIANT_GET,
                "SELECT TRY_VARIANT_GET(v, '$.a', 'INT') AS a, TRY_VARIANT_GET(v, '$.a', 'INT') AS b FROM __var_iso_src");
        isolatedSql.put(
                BuiltInFunctionDefinitions.IS_VALID_VARIANT,
                "SELECT IS_VALID_VARIANT(v) AS a, IS_VALID_VARIANT(v) AS b FROM __var_iso_src");
        isolatedSql.put(
                BuiltInFunctionDefinitions.JSON_STRING,
                "SELECT JSON_STRING(v) AS a, JSON_STRING(v) AS b FROM __var_iso_src");
        isolatedSql.put(
                BuiltInFunctionDefinitions.XML_STRING,
                "SELECT XML_STRING(v, 'r') AS a, XML_STRING(v, 'r') AS b FROM __var_iso_src");

        for (Map.Entry<BuiltInFunctionDefinition, String> e : isolatedSql.entrySet()) {
            String key = canonicalFunctionKey(e.getKey());
            Table q = tEnv.sqlQuery(e.getValue());
            executeAndVerifyCalcUnderReuse(
                    "IsolatedVariant:" + key,
                    tEnv,
                    planner,
                    q,
                    varSrcType,
                    rowA,
                    true,
                    Collections.singleton(key),
                    exercisedFunctions,
                    violationsByFunction);
        }

        // Isolated StructuredType column probe for OBJECT_UPDATE & OBJECT_OF on table columns
        DataType stDataType =
                DataTypes.STRUCTURED(
                                StructuredFunctionsITCase.Type1.class.getName(),
                                DataTypes.FIELD("a", DataTypes.INT().notNull()),
                                DataTypes.FIELD("b", DataTypes.STRING().notNull()))
                        .notNull();
        RowType stSrcType =
                RowType.of(new LogicalType[] {stDataType.getLogicalType()}, new String[] {"st0"});
        registerDummyRowDataSource(
                tEnv,
                "__struct_iso_src",
                Schema.newBuilder().column("st0", stDataType).build(),
                stSrcType);
        RowData stRowA = GenericRowData.of(GenericRowData.of(10, StringData.fromString("init")));
        String objUpdateKey = canonicalFunctionKey(BuiltInFunctionDefinitions.OBJECT_UPDATE);
        Table objUpdateQ =
                tEnv.sqlQuery(
                        "SELECT st0.a AS before_a, OBJECT_UPDATE(st0, 'a', 99).a AS after_a FROM __struct_iso_src");
        executeAndVerifyCalcUnderReuse(
                "IsolatedStructured:OBJECT_UPDATE",
                tEnv,
                planner,
                objUpdateQ,
                stSrcType,
                stRowA,
                true,
                Collections.singleton(objUpdateKey),
                exercisedFunctions,
                violationsByFunction);
    }

    private static void recordFunctionViolation(
            Set<String> functions, Map<String, List<String>> violationsByFunction, String message) {
        String tag =
                functions.size() == 1
                        ? "[ISOLATED] "
                        : "[COMPOSITE:" + String.join("|", functions) + "] ";
        for (String fn : functions) {
            violationsByFunction.computeIfAbsent(fn, k -> new ArrayList<>()).add(tag + message);
        }
    }

    private static int totalViolationEntries(Map<String, List<String>> violationsByFunction) {
        int sum = 0;
        for (List<String> list : violationsByFunction.values()) {
            sum += list.size();
        }
        return sum;
    }

    private static void pruneCollateralCompositeBlame(
            Map<String, List<String>> violationsByFunction, Set<String> passedCleanlyFunctions) {
        Set<String> confirmedIsolated = new LinkedHashSet<>();
        for (Map.Entry<String, List<String>> e : violationsByFunction.entrySet()) {
            for (String msg : e.getValue()) {
                if (msg.startsWith("[ISOLATED] ")) {
                    confirmedIsolated.add(e.getKey());
                    break;
                }
            }
        }
        List<String> collateral = new ArrayList<>();
        for (Map.Entry<String, List<String>> e : violationsByFunction.entrySet()) {
            String fn = e.getKey();
            if (confirmedIsolated.contains(fn) || !passedCleanlyFunctions.contains(fn)) {
                continue;
            }
            boolean allExplainedByConfirmed = true;
            for (String msg : e.getValue()) {
                if (!msg.startsWith("[COMPOSITE:")) {
                    allExplainedByConfirmed = false;
                    break;
                }
                int close = msg.indexOf(']');
                String[] members = msg.substring("[COMPOSITE:".length(), close).split("\\|");
                boolean hasConfirmedRoot = false;
                for (String m : members) {
                    if (!m.equals(fn) && confirmedIsolated.contains(m)) {
                        hasConfirmedRoot = true;
                        break;
                    }
                }
                if (!hasConfirmedRoot) {
                    allExplainedByConfirmed = false;
                    break;
                }
            }
            if (allExplainedByConfirmed) {
                collateral.add(fn);
            }
        }
        for (String fn : collateral) {
            violationsByFunction.remove(fn);
        }
    }

    private static String canonicalFunctionKey(BuiltInFunctionDefinition def) {
        for (java.lang.reflect.Field f : BuiltInFunctionDefinitions.class.getFields()) {
            try {
                if (f.get(null) == def) {
                    return f.getName();
                }
            } catch (IllegalAccessException ignored) {
                // ignore
            }
        }
        return def.getName().toUpperCase(Locale.ROOT);
    }

    private static BuiltInFunctionTestBase instantiateSuite(
            Class<? extends BuiltInFunctionTestBase> cls) throws Exception {
        Constructor<? extends BuiltInFunctionTestBase> ctor = cls.getDeclaredConstructor();
        ctor.setAccessible(true);
        return ctor.newInstance();
    }

    @SuppressWarnings("unchecked")
    private static List<Class<? extends BuiltInFunctionTestBase>> discoverFunctionTestSuites()
            throws Exception {
        String pkgPath = "org/apache/flink/table/planner/functions";
        ClassLoader cl = BuiltInFunctionTestBase.class.getClassLoader();
        Enumeration<URL> urls = cl.getResources(pkgPath);
        Set<String> classNames = new TreeSet<>();
        while (urls.hasMoreElements()) {
            URL url = urls.nextElement();
            if ("file".equals(url.getProtocol())) {
                File dir = new File(url.toURI());
                File[] files = dir.listFiles();
                if (files != null) {
                    for (File f : files) {
                        if (f.getName().endsWith(".class") && !f.getName().contains("$")) {
                            String simple =
                                    f.getName()
                                            .substring(0, f.getName().length() - ".class".length());
                            classNames.add("org.apache.flink.table.planner.functions." + simple);
                        }
                    }
                }
            } else if ("jar".equals(url.getProtocol())) {
                String spec = url.getFile();
                String jarPath = spec.substring(5, spec.indexOf("!"));
                try (JarFile jf = new JarFile(jarPath)) {
                    Enumeration<JarEntry> entries = jf.entries();
                    while (entries.hasMoreElements()) {
                        String name = entries.nextElement().getName();
                        if (name.startsWith(pkgPath + "/")
                                && name.endsWith(".class")
                                && !name.contains("$")) {
                            classNames.add(
                                    name.substring(0, name.length() - ".class".length())
                                            .replace('/', '.'));
                        }
                    }
                }
            }
        }
        List<Class<? extends BuiltInFunctionTestBase>> suites = new ArrayList<>();
        for (String cn : classNames) {
            Class<?> c = Class.forName(cn, false, cl);
            if (BuiltInFunctionTestBase.class.isAssignableFrom(c)
                    && c != BuiltInFunctionTestBase.class
                    && !Modifier.isAbstract(c.getModifiers())) {
                suites.add((Class<? extends BuiltInFunctionTestBase>) c);
            }
        }
        return suites;
    }

    private static StrictListConfig loadStrictList() throws Exception {
        try (InputStream in =
                BuiltInFunctionReuseHarnessTest.class.getResourceAsStream(STRICT_LIST_RESOURCE)) {
            assertThat(in).as("Missing strict-list resource %s", STRICT_LIST_RESOURCE).isNotNull();
            JsonNode root = OBJECT_MAPPER.readTree(in);
            Map<String, String> excluded = new LinkedHashMap<>();
            JsonNode exNode = root.get("plannerOnlyExcluded");
            if (exNode != null && exNode.isArray()) {
                for (JsonNode n : exNode) {
                    JsonNode reasonNode = n.get("reason");
                    excluded.put(
                            n.get("name").asText(), reasonNode != null ? reasonNode.asText() : "");
                }
            }
            Map<String, KnownUnsafeEntry> unsafe = new LinkedHashMap<>();
            JsonNode unNode = root.get("knownUnsafe");
            if (unNode != null && unNode.isArray()) {
                for (JsonNode n : unNode) {
                    String name = n.get("name").asText();
                    unsafe.put(
                            name,
                            new KnownUnsafeEntry(
                                    name,
                                    n.get("classification").asText(),
                                    n.get("jira").asText(),
                                    n.get("reason").asText()));
                }
            }
            return new StrictListConfig(excluded, unsafe);
        }
    }
}
