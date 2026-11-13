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

package org.apache.flink.runtime.rpc.grpc;

import org.apache.flink.configuration.Configuration;
import org.apache.flink.runtime.rpc.RpcEndpoint;
import org.apache.flink.runtime.rpc.RpcGateway;
import org.apache.flink.runtime.rpc.RpcService;
import org.apache.flink.runtime.rpc.RpcSystem;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** Tests that endpoints run on the threads of their RPC service instead of on their own. */
class GRpcEndpointThreadsTest {

    private static final int POOL_SIZE = 4;

    @Test
    void endpointsRunOnTheThreadsOfTheService() throws Exception {
        final RpcService service = startService();
        try {
            final Set<String> threads = new HashSet<>();
            for (int i = 0; i < 50; i++) {
                final ThreadEndpoint endpoint = new ThreadEndpoint(service, "endpoint-" + i);
                endpoint.start();
                threads.add(
                        endpoint.getSelfGateway(ThreadGateway.class)
                                .threadName()
                                .get(10L, TimeUnit.SECONDS));
            }

            assertThat(threads).hasSizeLessThanOrEqualTo(POOL_SIZE);
            assertThat(threads).allMatch(name -> name.startsWith("flink-rpc-pool"));
        } finally {
            service.closeAsync().get(10L, TimeUnit.SECONDS);
        }
    }

    @Test
    void blockedEndpointsLeaveTheOtherThreadsToTheOthers() throws Exception {
        final RpcService service = startService();
        final CountDownLatch entered = new CountDownLatch(POOL_SIZE - 1);
        final CountDownLatch release = new CountDownLatch(1);
        try {
            final List<CompletableFuture<String>> blocked = new ArrayList<>();
            for (int i = 0; i < POOL_SIZE - 1; i++) {
                final ThreadEndpoint endpoint = new ThreadEndpoint(service, "blocked-" + i);
                endpoint.start();
                blocked.add(endpoint.getSelfGateway(ThreadGateway.class).await(entered, release));
            }
            assertThat(entered.await(10L, TimeUnit.SECONDS)).isTrue();
            final ThreadEndpoint other = new ThreadEndpoint(service, "other");
            other.start();

            assertThat(
                            other.getSelfGateway(ThreadGateway.class)
                                    .threadName()
                                    .get(10L, TimeUnit.SECONDS))
                    .startsWith("flink-rpc-pool");
            assertThat(blocked).noneMatch(CompletableFuture::isDone);
        } finally {
            release.countDown();
            service.closeAsync().get(10L, TimeUnit.SECONDS);
        }
    }

    private static RpcService startService() throws Exception {
        return new GRpcSystem()
                .localServiceBuilder(new Configuration())
                .withExecutorConfiguration(
                        new RpcSystem.FixedThreadPoolExecutorConfiguration(
                                POOL_SIZE, POOL_SIZE, Thread.NORM_PRIORITY))
                .createAndStart();
    }

    /** Gateway of {@link ThreadEndpoint}. */
    public interface ThreadGateway extends RpcGateway {
        CompletableFuture<String> threadName();

        CompletableFuture<String> await(CountDownLatch entered, CountDownLatch release);
    }

    private static final class ThreadEndpoint extends RpcEndpoint implements ThreadGateway {

        ThreadEndpoint(RpcService rpcService, String endpointId) {
            super(rpcService, endpointId);
        }

        @Override
        public CompletableFuture<String> threadName() {
            return CompletableFuture.completedFuture(Thread.currentThread().getName());
        }

        @Override
        public CompletableFuture<String> await(CountDownLatch entered, CountDownLatch release) {
            entered.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return threadName();
        }
    }
}
