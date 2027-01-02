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

package org.apache.flink.table.planner.delegation;

import org.apache.flink.api.common.RuntimeExecutionMode;
import org.apache.flink.api.dag.Pipeline;
import org.apache.flink.api.dag.Transformation;
import org.apache.flink.configuration.Configuration;
import org.apache.flink.configuration.ExecutionOptions;
import org.apache.flink.configuration.PipelineOptions;
import org.apache.flink.streaming.api.environment.StreamExecutionEnvironment;
import org.apache.flink.streaming.api.functions.sink.v2.DiscardingSink;
import org.apache.flink.streaming.api.graph.GlobalStreamExchangeMode;
import org.apache.flink.streaming.api.graph.StreamGraph;
import org.apache.flink.table.api.EnvironmentSettings;
import org.apache.flink.table.api.TableEnvironment;
import org.apache.flink.table.api.internal.TableEnvironmentImpl;
import org.apache.flink.table.delegation.Executor;
import org.apache.flink.table.planner.plan.nodes.exec.ExecNodeConfig;
import org.apache.flink.table.planner.plan.nodes.exec.utils.ExecNodeUtil;
import org.apache.flink.table.planner.runtime.utils.AdaptiveBatchTestBase;
import org.apache.flink.table.planner.runtime.utils.BatchTestBase;

import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Tests for {@link DefaultExecutor} and planner object-reuse configuration alignment. */
class DefaultExecutorTest {

    @Test
    void testJobName() {
        final StreamExecutionEnvironment env = StreamExecutionEnvironment.getExecutionEnvironment();
        final Executor executor = new DefaultExecutor(env);
        final List<Transformation<?>> dummyTransformations =
                Collections.singletonList(
                        env.fromData(1, 2, 3).sinkTo(new DiscardingSink<>()).getTransformation());

        final Configuration configuration = new Configuration();
        configuration.set(PipelineOptions.NAME, "Custom Name");

        testJobName(
                executor.createPipeline(dummyTransformations, new Configuration(), "Default Name"),
                "Default Name");

        testJobName(
                executor.createPipeline(dummyTransformations, configuration, "Default Name"),
                "Custom Name");

        env.configure(configuration);
        testJobName(
                executor.createPipeline(dummyTransformations, new Configuration(), "Default Name"),
                "Custom Name");
    }

    @Test
    void testDefaultBatchProperties() {
        final StreamExecutionEnvironment env = StreamExecutionEnvironment.getExecutionEnvironment();
        final Executor executor = new DefaultExecutor(env);

        final List<Transformation<?>> dummyTransformations =
                Collections.singletonList(
                        env.fromData(1, 2, 3).sinkTo(new DiscardingSink<>()).getTransformation());

        final Configuration configuration = new Configuration();
        configuration.set(ExecutionOptions.RUNTIME_MODE, RuntimeExecutionMode.BATCH);

        final StreamGraph streamGraph =
                (StreamGraph)
                        executor.createPipeline(
                                dummyTransformations, configuration, "Default Name");

        assertThat(streamGraph.getExecutionConfig().isObjectReuseEnabled()).isTrue();
        assertThat(streamGraph.getExecutionConfig().getLatencyTrackingInterval()).isEqualTo(0);
        assertThat(streamGraph.isChainingEnabled()).isTrue();
        assertThat(streamGraph.isAllVerticesInSameSlotSharingGroupByDefault()).isFalse();
        assertThat(streamGraph.getCheckpointConfig().isCheckpointingEnabled()).isFalse();
        assertThat(streamGraph.getGlobalStreamExchangeMode())
                .isEqualTo(GlobalStreamExchangeMode.ALL_EDGES_BLOCKING);
    }

    @Test
    void testBatchDefaultsToObjectReuseWhenUnset() {
        Configuration envConfig = new Configuration();
        envConfig.set(ExecutionOptions.RUNTIME_MODE, RuntimeExecutionMode.BATCH);
        StreamExecutionEnvironment env = new StreamExecutionEnvironment(envConfig);
        DefaultExecutor executor = new DefaultExecutor(env);

        StreamGraph streamGraph =
                (StreamGraph)
                        executor.createPipeline(
                                Collections.singletonList(env.fromData(1).getTransformation()),
                                new Configuration(),
                                "batch-default");

        assertThat(streamGraph.getExecutionConfig().isObjectReuseEnabled()).isTrue();
    }

    @Test
    void testBatchHonorsExplicitObjectReuseFalseInTableConfig() {
        Configuration envConfig = new Configuration();
        envConfig.set(ExecutionOptions.RUNTIME_MODE, RuntimeExecutionMode.BATCH);
        StreamExecutionEnvironment env = new StreamExecutionEnvironment(envConfig);
        DefaultExecutor executor = new DefaultExecutor(env);

        Configuration tableConfig = new Configuration();
        tableConfig.set(PipelineOptions.OBJECT_REUSE, false);

        StreamGraph streamGraph =
                (StreamGraph)
                        executor.createPipeline(
                                Collections.singletonList(env.fromData(1).getTransformation()),
                                tableConfig,
                                "batch-table-false");

        assertThat(streamGraph.getExecutionConfig().isObjectReuseEnabled()).isFalse();
    }

    @Test
    void testBatchHonorsExplicitObjectReuseFalseInRootAndExecutionConfig() {
        Configuration rootConfig = new Configuration();
        rootConfig.set(ExecutionOptions.RUNTIME_MODE, RuntimeExecutionMode.BATCH);
        rootConfig.set(PipelineOptions.OBJECT_REUSE, false);
        StreamExecutionEnvironment envFromRoot = new StreamExecutionEnvironment(rootConfig);
        DefaultExecutor executorFromRoot = new DefaultExecutor(envFromRoot);

        StreamGraph graphFromRoot =
                (StreamGraph)
                        executorFromRoot.createPipeline(
                                Collections.singletonList(
                                        envFromRoot.fromData(1).getTransformation()),
                                new Configuration(),
                                "batch-root-false");
        assertThat(graphFromRoot.getExecutionConfig().isObjectReuseEnabled()).isFalse();

        Configuration batchOnly = new Configuration();
        batchOnly.set(ExecutionOptions.RUNTIME_MODE, RuntimeExecutionMode.BATCH);
        StreamExecutionEnvironment envDisabled = new StreamExecutionEnvironment(batchOnly);
        envDisabled.getConfig().disableObjectReuse();
        DefaultExecutor executorDisabled = new DefaultExecutor(envDisabled);

        StreamGraph graphDisabled =
                (StreamGraph)
                        executorDisabled.createPipeline(
                                Collections.singletonList(
                                        envDisabled.fromData(1).getTransformation()),
                                new Configuration(),
                                "batch-exec-false");
        assertThat(graphDisabled.getExecutionConfig().isObjectReuseEnabled()).isFalse();
    }

    @Test
    void testPlannerResolvesEffectiveObjectReuseInBatchAndStreaming() {
        TableEnvironment batchTEnv = TableEnvironment.create(EnvironmentSettings.inBatchMode());
        PlannerBase batchPlanner = (PlannerBase) ((TableEnvironmentImpl) batchTEnv).getPlanner();
        ExecNodeConfig batchNodeConfig = ExecNodeConfig.ofNodeConfig(new Configuration(), false);

        // Before createPipeline runs, ExecEnv has no explicit OBJECT_REUSE setting, so planner
        // codegen must resolve the batch default to true unless explicitly disabled.
        assertThat(
                        batchPlanner
                                .getExecEnv()
                                .getConfiguration()
                                .getOptional(PipelineOptions.OBJECT_REUSE))
                .isEmpty();
        assertThat(ExecNodeUtil.isObjectReuseEnabled(batchNodeConfig, batchPlanner)).isTrue();

        batchTEnv.getConfig().set(PipelineOptions.OBJECT_REUSE, false);
        assertThat(ExecNodeUtil.isObjectReuseEnabled(batchNodeConfig, batchPlanner)).isFalse();

        TableEnvironment streamTEnv =
                TableEnvironment.create(EnvironmentSettings.inStreamingMode());
        PlannerBase streamPlanner = (PlannerBase) ((TableEnvironmentImpl) streamTEnv).getPlanner();
        ExecNodeConfig streamNodeConfig = ExecNodeConfig.ofNodeConfig(new Configuration(), false);
        assertThat(ExecNodeUtil.isObjectReuseEnabled(streamNodeConfig, streamPlanner)).isFalse();

        streamTEnv.getConfig().set(PipelineOptions.OBJECT_REUSE, true);
        assertThat(ExecNodeUtil.isObjectReuseEnabled(streamNodeConfig, streamPlanner)).isTrue();
    }

    @Test
    void testBatchTestBasesMatchUserPreTranslationEnvironment() throws Exception {
        TableEnvironment userBatchEnv = TableEnvironment.create(EnvironmentSettings.inBatchMode());
        PlannerBase userPlanner = (PlannerBase) ((TableEnvironmentImpl) userBatchEnv).getPlanner();

        BatchTestBase batchTestBase = new BatchTestBase();
        batchTestBase.setupEnv();
        assertThat(
                        batchTestBase
                                .planner()
                                .getExecEnv()
                                .getConfiguration()
                                .getOptional(PipelineOptions.OBJECT_REUSE))
                .isEqualTo(
                        userPlanner
                                .getExecEnv()
                                .getConfiguration()
                                .getOptional(PipelineOptions.OBJECT_REUSE));

        AdaptiveBatchTestBase adaptiveBatchTestBase = new AdaptiveBatchTestBase() {};
        adaptiveBatchTestBase.setupEnv();
        PlannerBase adaptivePlanner =
                (PlannerBase) ((TableEnvironmentImpl) adaptiveBatchTestBase.tEnv()).getPlanner();
        assertThat(
                        adaptivePlanner
                                .getExecEnv()
                                .getConfiguration()
                                .getOptional(PipelineOptions.OBJECT_REUSE))
                .isEqualTo(
                        userPlanner
                                .getExecEnv()
                                .getConfiguration()
                                .getOptional(PipelineOptions.OBJECT_REUSE));
    }

    private void testJobName(Pipeline pipeline, String expectedJobName) {
        assertThat(((StreamGraph) pipeline).getJobName()).isEqualTo(expectedJobName);
    }
}
