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

package org.apache.flink.runtime.rpc.contract;

import org.apache.flink.configuration.Configuration;
import org.apache.flink.configuration.RpcOptions;
import org.apache.flink.runtime.rpc.AddressResolution;
import org.apache.flink.runtime.rpc.RpcEndpoint;
import org.apache.flink.runtime.rpc.RpcGateway;
import org.apache.flink.runtime.rpc.RpcService;
import org.apache.flink.runtime.rpc.RpcSystem;
import org.apache.flink.runtime.rpc.exceptions.RpcConnectionException;
import org.apache.flink.util.ExceptionUtils;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.fail;

/**
 * Lifecycle of the RPC system under test and helpers of the {@link RpcContractTestSuite}.
 *
 * <p>Every test gets its own {@link RpcSystem} and its own services, which are closed after the
 * test. The class-level timeout turns a hang of an implementation into a test failure.
 */
@Timeout(value = 5, unit = TimeUnit.MINUTES)
@ExtendWith(KnownGaps.class)
abstract class RpcContractTestBase {

    public static final String RECORD_PREFIX = "RPC-CONTRACT-RECORD";

    /** Upper bound of every wait for something that is expected to happen. */
    static final Duration TIMEOUT = Duration.ofSeconds(30L);

    /** Tolerance on top of a configured timeout. */
    static final Duration SLACK = Duration.ofSeconds(2L);

    static final int SMALL_FRAME_SIZE = 32000;

    final List<RpcService> services = new ArrayList<>();

    final List<ExecutorService> executors = new ArrayList<>();

    RpcSystem rpcSystem;

    /** Creates the RPC system under test. Called once per test. */
    protected abstract RpcSystem createRpcSystem();

    /** Configuration with which every RPC service of the suite is created. */
    protected Configuration baseConfiguration() {
        return new Configuration();
    }

    /**
     * Tests that the RPC system under test is known to fail, as {@code NestedClass.testMethod},
     * with the reason. A failure of such a test is reported as skipped with the reason.
     */
    protected Map<String, String> knownGaps() {
        return Collections.emptyMap();
    }

    @BeforeEach
    void createRpcSystemUnderTest() {
        rpcSystem = createRpcSystem();
    }

    @AfterEach
    void closeRpcSystemUnderTest() throws Exception {
        for (ExecutorService executor : executors) {
            executor.shutdownNow();
        }
        final List<CompletableFuture<Void>> terminations = new ArrayList<>();
        for (RpcService service : services) {
            terminations.add(service.closeAsync().exceptionally(ignored -> null));
        }
        try {
            CompletableFuture.allOf(terminations.toArray(new CompletableFuture<?>[0]))
                    .get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
        } finally {
            rpcSystem.close();
        }
    }

    // ------------------------------------------------------------------------
    //  Helpers
    // ------------------------------------------------------------------------

    /** The service which hosts the endpoint and the service which calls it. */
    static final class ServicePair {
        final RpcService server;
        final RpcService client;

        ServicePair(RpcService server, RpcService client) {
            this.server = server;
            this.client = client;
        }
    }

    Configuration configuration() {
        final Configuration configuration = new Configuration(baseConfiguration());
        // Flink's CI forces serialization of local calls in every test JVM with a system property;
        // the tests of this suite choose it per test
        if (!configuration.contains(RpcOptions.FORCE_RPC_INVOCATION_SERIALIZATION)) {
            configuration.set(RpcOptions.FORCE_RPC_INVOCATION_SERIALIZATION, false);
        }
        return configuration;
    }

    ServicePair services(Topology topology) throws Exception {
        return services(topology, configuration());
    }

    ServicePair services(Topology topology, Configuration configuration) throws Exception {
        switch (topology) {
            case LOCAL:
                final RpcService local = localService(configuration);
                return new ServicePair(local, local);
            case SELF:
                final RpcService self = remoteService(configuration);
                return new ServicePair(self, self);
            case REMOTE:
                return new ServicePair(remoteService(configuration), remoteService(configuration));
            case REMOTE_FORCED_SERIALIZATION:
                final Configuration forced = new Configuration(configuration);
                forced.set(RpcOptions.FORCE_RPC_INVOCATION_SERIALIZATION, true);
                return new ServicePair(remoteService(forced), remoteService(forced));
            default:
                throw new IllegalArgumentException(String.valueOf(topology));
        }
    }

    RpcService localService() throws Exception {
        return localService(configuration());
    }

    RpcService localService(Configuration configuration) throws Exception {
        return register(rpcSystem.localServiceBuilder(configuration).createAndStart());
    }

    RpcService remoteService() throws Exception {
        return remoteService(configuration());
    }

    RpcService remoteService(Configuration configuration) throws Exception {
        return register(
                rpcSystem.remoteServiceBuilder(configuration, "localhost", "0").createAndStart());
    }

    /** Starts a remotely reachable service on a port which another service just released. */
    RpcService remoteServiceOnPort(Configuration configuration, int port) throws Exception {
        final long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (true) {
            try {
                return register(
                        rpcSystem
                                .remoteServiceBuilder(
                                        configuration, "localhost", String.valueOf(port))
                                .createAndStart());
            } catch (Exception e) {
                if (System.nanoTime() > deadline) {
                    throw e;
                }
                // the port may not be released yet
                Thread.sleep(20L);
            }
        }
    }

    RpcService register(RpcService service) {
        services.add(service);
        return service;
    }

    ExecutorService executor(int threads) {
        final ExecutorService executor = Executors.newFixedThreadPool(threads);
        executors.add(executor);
        return executor;
    }

    String rpcUrl(RpcService service, String endpointName) throws UnknownHostException {
        return rpcSystem.getRpcUrl(
                service.getAddress(),
                service.getPort(),
                endpointName,
                AddressResolution.NO_ADDRESS_RESOLUTION,
                configuration());
    }

    static <C extends RpcGateway> C connect(
            ServicePair pair, RpcEndpoint endpoint, Class<C> gatewayType) throws Exception {
        return await(pair.client.connect(endpoint.getAddress(), gatewayType));
    }

    /**
     * Connects, retrying while the connection is refused. For tests whose subject is what happens
     * once the connection exists, not how soon it can be established.
     */
    static <C extends RpcGateway> C connectEventually(
            RpcService client, String address, Class<C> gatewayType) throws Exception {
        final long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (true) {
            try {
                return await(client.connect(address, gatewayType));
            } catch (ExecutionException e) {
                if (!(ExceptionUtils.stripExecutionException(e) instanceof RpcConnectionException)
                        || System.nanoTime() > deadline) {
                    throw e;
                }
                Thread.sleep(20L);
            }
        }
    }

    static <T> T await(CompletableFuture<T> future) throws Exception {
        return future.get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
    }

    /** Waits for the future to fail and returns the failure without the future wrappers. */
    static Throwable awaitFailure(CompletableFuture<?> future) throws Exception {
        try {
            future.get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (ExecutionException e) {
            return ExceptionUtils.stripExecutionException(e);
        }
        return fail("The future completed normally but was expected to fail.");
    }

    /** Closes a service which a test no longer needs, so that long tests do not pile them up. */
    void closeAndForget(RpcService service) throws Exception {
        closeService(service);
        services.remove(service);
    }

    static void closeService(RpcService service) throws Exception {
        service.closeAsync().get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
    }

    static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    static Duration elapsedSince(long startNanos) {
        return Duration.ofNanos(System.nanoTime() - startNanos);
    }

    static String describe(Throwable failure, Duration elapsed) {
        final StringBuilder chain = new StringBuilder();
        for (Throwable t = failure; t != null; t = t.getCause()) {
            if (chain.length() > 0) {
                chain.append(" <- ");
            }
            chain.append(t.getClass().getName());
        }
        return "failed after " + elapsed.toMillis() + " ms with " + chain;
    }

    void record(String what, String outcome) {
        System.out.println(
                RECORD_PREFIX
                        + " | "
                        + getClass().getSimpleName()
                        + " | "
                        + what
                        + " | "
                        + outcome);
    }

    static boolean assertionsEnabled() {
        try {
            assert false;
            return false;
        } catch (AssertionError expected) {
            return true;
        }
    }
}
