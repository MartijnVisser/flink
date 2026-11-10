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
import org.apache.flink.configuration.SecurityOptions;
import org.apache.flink.core.testutils.FlinkAssertions;
import org.apache.flink.runtime.rpc.AddressResolution;
import org.apache.flink.runtime.rpc.RpcService;
import org.apache.flink.runtime.rpc.contract.ContractTestEndpoints.BlockingEndpoint;
import org.apache.flink.runtime.rpc.contract.ContractTestEndpoints.BlockingGateway;
import org.apache.flink.runtime.rpc.contract.ContractTestEndpoints.ClosingEndpoint;
import org.apache.flink.runtime.rpc.contract.ContractTestEndpoints.ClosingGateway;
import org.apache.flink.runtime.rpc.contract.ContractTestEndpoints.ContractTestRuntimeException;
import org.apache.flink.runtime.rpc.contract.ContractTestEndpoints.DeferredEndpoint;
import org.apache.flink.runtime.rpc.contract.ContractTestEndpoints.DeferredGateway;
import org.apache.flink.runtime.rpc.contract.ContractTestEndpoints.FencedValueGateway;
import org.apache.flink.runtime.rpc.contract.ContractTestEndpoints.MdcEndpoint;
import org.apache.flink.runtime.rpc.contract.ContractTestEndpoints.MdcGateway;
import org.apache.flink.runtime.rpc.contract.ContractTestEndpoints.MessageEndpoint;
import org.apache.flink.runtime.rpc.contract.ContractTestEndpoints.MessageGateway;
import org.apache.flink.runtime.rpc.contract.ContractTestEndpoints.MutableTokenEndpoint;
import org.apache.flink.runtime.rpc.contract.ContractTestEndpoints.NotifyEndpoint;
import org.apache.flink.runtime.rpc.contract.ContractTestEndpoints.NotifyGateway;
import org.apache.flink.runtime.rpc.contract.ContractTestEndpoints.ReplyThenNotifyEndpoint;
import org.apache.flink.runtime.rpc.contract.ContractTestEndpoints.ReplyThenNotifyGateway;
import org.apache.flink.runtime.rpc.contract.ContractTestEndpoints.SequenceEndpoint;
import org.apache.flink.runtime.rpc.contract.ContractTestEndpoints.SequenceGateway;
import org.apache.flink.runtime.rpc.contract.ContractTestEndpoints.SlowArgument;
import org.apache.flink.runtime.rpc.contract.ContractTestEndpoints.ThrowingEndpoint;
import org.apache.flink.runtime.rpc.contract.ContractTestEndpoints.ThrowingGateway;
import org.apache.flink.runtime.rpc.contract.ContractTestEndpoints.TransferEndpoint;
import org.apache.flink.runtime.rpc.contract.ContractTestEndpoints.TransferGateway;
import org.apache.flink.runtime.rpc.contract.ContractTestEndpoints.UnknownClassArgument;
import org.apache.flink.runtime.rpc.contract.ContractTestEndpoints.UnknownClassException;
import org.apache.flink.runtime.rpc.contract.ContractTestEndpoints.UntransferableEndpoint;
import org.apache.flink.runtime.rpc.contract.ContractTestEndpoints.UntransferableGateway;
import org.apache.flink.runtime.rpc.contract.ContractTestEndpoints.ValueEndpoint;
import org.apache.flink.runtime.rpc.contract.ContractTestEndpoints.ValueGateway;
import org.apache.flink.runtime.rpc.exceptions.RpcConnectionException;

import com.sun.management.UnixOperatingSystemMXBean;
import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.lang.management.ManagementFactory;
import java.lang.management.OperatingSystemMXBean;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.KeyStore;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Contract tests derived from the catalogue of RPC failure modes. Every test names its catalogue
 * entry as {@code M-NN}. Part of the {@link RpcContractTestSuite}, which extends this class.
 */
abstract class RpcContractFailureModeTests extends RpcContractTestBase {

    private static final Duration ONE_SECOND = Duration.ofSeconds(1L);

    // ------------------------------------------------------------------------
    //  Call semantics
    // ------------------------------------------------------------------------

    /** Order and multiplicity of calls beyond the per-sender order. */
    @Nested
    class CallSemantics {

        // M-02: a retry after a timed-out call does not overtake the first attempt
        @Topology.LocalAndRemote
        void retryAfterTimeoutDoesNotOvertakeFirstAttempt(Topology topology) throws Exception {
            final ServicePair pair = services(topology);
            final BlockingEndpoint endpoint = new BlockingEndpoint(pair.server);
            endpoint.start();
            final BlockingGateway gateway = connect(pair, endpoint, BlockingGateway.class);

            gateway.block(TIMEOUT);
            assertThat(endpoint.getEntered().await(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS))
                    .isTrue();
            final CompletableFuture<Integer> firstAttempt =
                    gateway.numbered(1, Duration.ofMillis(200L));
            assertThat(awaitFailure(firstAttempt)).isInstanceOf(TimeoutException.class);
            final CompletableFuture<Integer> retry = gateway.numbered(2, TIMEOUT);
            endpoint.release();

            assertThat(await(retry)).isEqualTo(2);
            assertThat(endpoint.getExecuted()).containsExactly(1, 2);
        }

        // M-04: a call which timed out at the caller is still executed, exactly once
        @Topology.LocalAndRemote
        void timedOutCallIsExecutedExactlyOnce(Topology topology) throws Exception {
            final ServicePair pair = services(topology);
            final BlockingEndpoint endpoint = new BlockingEndpoint(pair.server);
            endpoint.start();
            final BlockingGateway gateway = connect(pair, endpoint, BlockingGateway.class);

            gateway.block(TIMEOUT);
            assertThat(endpoint.getEntered().await(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS))
                    .isTrue();
            assertThat(awaitFailure(gateway.numbered(1, Duration.ofMillis(200L))))
                    .isInstanceOf(TimeoutException.class);
            endpoint.release();
            // twice the timeout later nothing may have retried the call
            assertThat(await(gateway.numbered(2, TIMEOUT))).isEqualTo(2);
            assertThat(await(gateway.numbered(3, TIMEOUT))).isEqualTo(3);

            assertThat(endpoint.getExecuted()).containsExactly(1, 2, 3);
        }

        // M-04: every one of 1,000 concurrent calls gets its own response, whatever the order
        // in which the responses complete
        @Topology.LocalAndRemote
        void concurrentCallsGetTheirOwnResponses(Topology topology) throws Exception {
            final int calls = 1_000;
            final ServicePair pair = services(topology);
            final DeferredEndpoint endpoint = new DeferredEndpoint(pair.server, calls);
            endpoint.start();
            final DeferredGateway gateway = connect(pair, endpoint, DeferredGateway.class);

            final List<CompletableFuture<Integer>> results = new ArrayList<>(calls);
            for (int i = 0; i < calls; i++) {
                results.add(gateway.echoLater(i, TIMEOUT));
            }
            assertThat(endpoint.getExpectedCalls().await(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS))
                    .isTrue();
            final List<Integer> completionOrder =
                    IntStream.range(0, calls).boxed().collect(Collectors.toList());
            Collections.shuffle(completionOrder, new Random(41389L));
            completionOrder.forEach(endpoint::complete);

            for (int i = 0; i < calls; i++) {
                assertThat(await(results.get(i))).isEqualTo(i);
            }
        }

        // M-03: a reply and a notification which the callee sends after the reply both arrive;
        // their order at the caller is recorded, not asserted
        @Test
        void replyAndLaterNotificationBothArrive() throws Exception {
            final int rounds = 500;
            final ServicePair pair = services(Topology.REMOTE);
            final List<String> events = new CopyOnWriteArrayList<>();
            final CountDownLatch allEvents = new CountDownLatch(2 * rounds);
            final NotifyEndpoint caller =
                    new NotifyEndpoint(
                            pair.client,
                            round -> {
                                events.add("notify-" + round);
                                allEvents.countDown();
                            });
            caller.start();
            final ReplyThenNotifyEndpoint callee = new ReplyThenNotifyEndpoint(pair.server);
            callee.setCallback(
                    await(pair.server.connect(caller.getAddress(), NotifyGateway.class)));
            callee.start();
            final ReplyThenNotifyGateway gateway =
                    connect(pair, callee, ReplyThenNotifyGateway.class);

            for (int round = 0; round < rounds; round++) {
                final String reply = "reply-" + round;
                gateway.replyThenNotify(round)
                        .thenRun(
                                () -> {
                                    events.add(reply);
                                    allEvents.countDown();
                                });
            }

            assertThat(allEvents.await(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)).isTrue();
            int notifyFirst = 0;
            for (int round = 0; round < rounds; round++) {
                if (events.indexOf("notify-" + round) < events.indexOf("reply-" + round)) {
                    notifyFirst++;
                }
            }
            record(
                    "rounds in which the notification sent after the reply was seen first",
                    notifyFirst + " of " + rounds);
        }

        // pins the current behaviour for requests sent right before a graceful close of the
        // sending service: whatever was sent before closeAsync is delivered
        @Test
        void callsSentBeforeGracefulCloseOfSenderAreDelivered() throws Exception {
            final int repetitions = 20;
            final int tells = 1_000;
            final RpcService server = remoteService();
            final TreeMap<String, Integer> distribution = new TreeMap<>();

            for (int repetition = 0; repetition < repetitions; repetition++) {
                final SequenceEndpoint endpoint = new SequenceEndpoint(server, tells + 1);
                endpoint.start();
                final RpcService client = remoteService();
                final SequenceGateway gateway =
                        await(client.connect(endpoint.getAddress(), SequenceGateway.class));

                for (int i = 0; i < tells; i++) {
                    gateway.tellSequence(0, i);
                }
                gateway.askSequence(0, tells);
                closeService(client);

                // wait until the number of delivered calls no longer changes
                final long deadline = System.nanoTime() + TIMEOUT.toNanos();
                int delivered = endpoint.getReceivedCalls();
                long unchangedSince = System.nanoTime();
                while (delivered < tells + 1
                        && System.nanoTime() < deadline
                        && System.nanoTime() - unchangedSince < ONE_SECOND.toNanos()) {
                    Thread.sleep(10L);
                    if (endpoint.getReceivedCalls() != delivered) {
                        delivered = endpoint.getReceivedCalls();
                        unchangedSince = System.nanoTime();
                    }
                }
                assertThat(endpoint.getReceivedCalls())
                        .as("calls delivered in repetition %s", repetition)
                        .isEqualTo(tells + 1);
                distribution.merge(
                        endpoint.getReceivedCalls() + " of " + (tells + 1), 1, Integer::sum);
                await(endpoint.closeAsync());
            }
            record(
                    "calls delivered when the sender closes right after sending ("
                            + repetitions
                            + " repetitions)",
                    distribution.toString());
        }
    }

    // ------------------------------------------------------------------------
    //  Fenced scheduling
    // ------------------------------------------------------------------------

    /** Delayed main thread tasks of an endpoint whose fencing token changes. */
    @Nested
    class FencedScheduling {

        // M-37: a runnable scheduled with scheduleRunAsync is dropped when the fencing token
        // changes before the delay elapses
        @Test
        void scheduleRunAsyncIsDroppedWhenFencingTokenChanges() throws Exception {
            final MutableTokenEndpoint endpoint =
                    new MutableTokenEndpoint(localService(), "value", UUID.randomUUID());
            endpoint.start();
            final long delayMillis = 300L;
            final CountDownLatch ran = new CountDownLatch(1);

            endpoint.scheduleInMainThread(ran::countDown, Duration.ofMillis(delayMillis));
            // the call returns after the endpoint handled the scheduling request
            await(endpoint.getSelfGateway(FencedValueGateway.class).foobar(TIMEOUT));
            endpoint.setFencingToken(UUID.randomUUID());

            assertThat(ran.await(3 * delayMillis, TimeUnit.MILLISECONDS)).isFalse();
            assertThat(await(endpoint.getSelfGateway(FencedValueGateway.class).foobar(TIMEOUT)))
                    .isEqualTo("value");
        }

        // M-37: without a change of the fencing token the scheduled runnable runs after the delay
        @Test
        void scheduleRunAsyncRunsWhenFencingTokenIsUnchanged() throws Exception {
            final MutableTokenEndpoint endpoint =
                    new MutableTokenEndpoint(localService(), "value", UUID.randomUUID());
            endpoint.start();
            final long delayMillis = 300L;
            final CompletableFuture<Long> ranAt = new CompletableFuture<>();

            final long start = System.nanoTime();
            endpoint.scheduleInMainThread(
                    () -> ranAt.complete(System.nanoTime()), Duration.ofMillis(delayMillis));

            assertThat(await(ranAt) - start)
                    .isGreaterThanOrEqualTo(Duration.ofMillis(delayMillis).toNanos());
        }

        // M-37: pins the current behaviour of the other scheduling path: a task scheduled with
        // the main thread executor is sent to the endpoint when the delay elapses and therefore
        // runs with the new fencing token
        @Test
        void mainThreadExecutorTaskRunsAfterFencingTokenChanged() throws Exception {
            final MutableTokenEndpoint endpoint =
                    new MutableTokenEndpoint(localService(), "value", UUID.randomUUID());
            endpoint.start();
            final CountDownLatch ran = new CountDownLatch(1);

            endpoint.mainThreadExecutor().schedule(ran::countDown, 300L, TimeUnit.MILLISECONDS);
            endpoint.setFencingToken(UUID.randomUUID());

            assertThat(ran.await(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)).isTrue();
        }
    }

    // ------------------------------------------------------------------------
    //  Isolation
    // ------------------------------------------------------------------------

    /** What one slow or busy party must not do to the others. */
    @Nested
    class Isolation {

        // M-50: while an endpoint is blocked in a handler, calls to it time out on time and
        // calls to another endpoint of the same service complete within one second
        @Test
        void blockedEndpointDoesNotDelayOtherEndpoints() throws Exception {
            final ServicePair pair = services(Topology.REMOTE);
            final BlockingEndpoint blocked = new BlockingEndpoint(pair.server);
            blocked.start();
            final ValueEndpoint other = new ValueEndpoint(pair.server, 7);
            other.start();
            final BlockingGateway blockedGateway = connect(pair, blocked, BlockingGateway.class);
            final ValueGateway otherGateway = connect(pair, other, ValueGateway.class);

            try {
                blockedGateway.block(TIMEOUT);
                assertThat(blocked.getEntered().await(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS))
                        .isTrue();
                final Duration callTimeout = Duration.ofMillis(500L);

                long start = System.nanoTime();
                assertThat(awaitFailure(blockedGateway.numbered(1, callTimeout)))
                        .isInstanceOf(TimeoutException.class);
                assertThat(elapsedSince(start))
                        .isBetween(
                                callTimeout.multipliedBy(9).dividedBy(10), callTimeout.plus(SLACK));

                start = System.nanoTime();
                assertThat(await(otherGateway.foobar())).isEqualTo(7);
                assertThat(elapsedSince(start)).isLessThan(ONE_SECOND);
            } finally {
                blocked.release();
            }
        }

        // M-50: while an endpoint is blocked in a handler, a peer can still connect to it within
        // one second
        @Test
        void connectToBlockedEndpointCompletes() throws Exception {
            final Configuration configuration = configuration();
            configuration.set(RpcOptions.ASK_TIMEOUT_DURATION, Duration.ofSeconds(3L));
            final ServicePair pair = services(Topology.REMOTE, configuration);
            final BlockingEndpoint blocked = new BlockingEndpoint(pair.server);
            blocked.start();
            final BlockingGateway blockedGateway = connect(pair, blocked, BlockingGateway.class);
            final RpcService peer = remoteService(configuration);

            try {
                blockedGateway.block(TIMEOUT);
                assertThat(blocked.getEntered().await(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS))
                        .isTrue();

                final long start = System.nanoTime();
                String outcome;
                try {
                    await(peer.connect(blocked.getAddress(), BlockingGateway.class));
                    outcome = "connected after " + elapsedSince(start).toMillis() + " ms";
                } catch (ExecutionException e) {
                    outcome = describe(e.getCause(), elapsedSince(start));
                }
                final Duration elapsed = elapsedSince(start);
                record("connect to an endpoint which is blocked in a handler", outcome);

                assertThat(outcome).startsWith("connected");
                assertThat(elapsed).isLessThan(ONE_SECOND);
            } finally {
                blocked.release();
            }
        }

        // M-49: while the argument of one call is being serialized, calls of the same caller to
        // another endpoint of the same peer complete within 100 ms
        @Test
        void slowArgumentSerializationDoesNotDelayOtherCalls() throws Exception {
            final ServicePair pair = services(Topology.REMOTE);
            final UntransferableEndpoint slowTarget = new UntransferableEndpoint(pair.server);
            slowTarget.start();
            final ValueEndpoint other = new ValueEndpoint(pair.server, 7);
            other.start();
            final UntransferableGateway slowGateway =
                    connect(pair, slowTarget, UntransferableGateway.class);
            final ValueGateway otherGateway = connect(pair, other, ValueGateway.class);
            assertThat(await(otherGateway.foobar())).isEqualTo(7);
            SlowArgument.reset();

            try {
                // from another thread, because an implementation may serialize in the caller
                final Future<?> slowCall =
                        executor(1).submit(() -> slowGateway.accept(new SlowArgument(), TIMEOUT));
                assertThat(
                                SlowArgument.serializationStarted.await(
                                        TIMEOUT.toMillis(), TimeUnit.MILLISECONDS))
                        .isTrue();

                final long start = System.nanoTime();
                String outcome;
                try {
                    otherGateway.foobar().get(2L, TimeUnit.SECONDS);
                    outcome = "completed after " + elapsedSince(start).toMillis() + " ms";
                } catch (TimeoutException e) {
                    outcome = "not completed after 2000 ms";
                }
                final Duration elapsed = elapsedSince(start);
                record("small call while an argument for the same peer is serialized", outcome);

                assertThat(outcome).startsWith("completed");
                assertThat(elapsed).isLessThan(Duration.ofMillis(100L));
                SlowArgument.releaseSerialization.countDown();
                slowCall.get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            } finally {
                SlowArgument.releaseSerialization.countDown();
            }
        }

        // M-49: pins the current behaviour: the time to serialize the argument counts against the
        // timeout of the call
        @Test
        void argumentSerializationCountsAgainstTimeout() throws Exception {
            final ServicePair pair = services(Topology.REMOTE);
            final UntransferableEndpoint endpoint = new UntransferableEndpoint(pair.server);
            endpoint.start();
            final UntransferableGateway gateway =
                    connect(pair, endpoint, UntransferableGateway.class);
            SlowArgument.reset();
            final Duration callTimeout = Duration.ofMillis(300L);

            try {
                final long start = System.nanoTime();
                final Future<CompletableFuture<Void>> call =
                        executor(1).submit(() -> gateway.accept(new SlowArgument(), callTimeout));
                assertThat(
                                SlowArgument.serializationStarted.await(
                                        TIMEOUT.toMillis(), TimeUnit.MILLISECONDS))
                        .isTrue();
                // the serialization is released only after the timeout of the call has passed
                assertThat(endpoint.getTerminationFuture()).as("endpoint is alive").isNotDone();
                String outcome;
                try {
                    final CompletableFuture<Void> result =
                            call.get(2 * callTimeout.toMillis(), TimeUnit.MILLISECONDS);
                    final Throwable failure = awaitFailure(result);
                    outcome = describe(failure, elapsedSince(start));
                    assertThat(failure).isInstanceOf(TimeoutException.class);
                } catch (TimeoutException e) {
                    outcome = "the gateway call did not return within twice the timeout";
                }
                record("call whose argument serializes longer than its timeout", outcome);

                assertThat(outcome).startsWith("failed after");
            } finally {
                SlowArgument.releaseSerialization.countDown();
            }
        }

        // M-24: two services which connect to and call each other at the same instant both get
        // their answers
        @Test
        void servicesConnectingToEachOtherAtTheSameInstantBothSucceed() throws Exception {
            final int iterations =
                    Integer.parseInt(
                            System.getenv()
                                    .getOrDefault("RPC_CONTRACT_SIMULTANEOUS_CONNECTS", "200"));
            final ExecutorService callers = executor(2);

            for (int iteration = 0; iteration < iterations; iteration++) {
                final RpcService first = remoteService();
                final RpcService second = remoteService();
                final ValueEndpoint firstEndpoint = new ValueEndpoint(first, 1);
                firstEndpoint.start();
                final ValueEndpoint secondEndpoint = new ValueEndpoint(second, 2);
                secondEndpoint.start();
                final CyclicBarrier sameInstant = new CyclicBarrier(2);

                final Future<Integer> firstCallsSecond =
                        callers.submit(
                                () -> {
                                    sameInstant.await();
                                    return await(
                                            await(
                                                            first.connect(
                                                                    secondEndpoint.getAddress(),
                                                                    ValueGateway.class))
                                                    .foobar());
                                });
                final Future<Integer> secondCallsFirst =
                        callers.submit(
                                () -> {
                                    sameInstant.await();
                                    return await(
                                            await(
                                                            second.connect(
                                                                    firstEndpoint.getAddress(),
                                                                    ValueGateway.class))
                                                    .foobar());
                                });

                assertThat(firstCallsSecond.get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS))
                        .as("iteration %s", iteration)
                        .isEqualTo(2);
                assertThat(secondCallsFirst.get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS))
                        .as("iteration %s", iteration)
                        .isEqualTo(1);
                closeAndForget(first);
                closeAndForget(second);
            }
        }

        // M-52: several threads start, connect to, call and stop endpoints of one service at the
        // same time
        @Test
        void serviceMethodsCanBeCalledFromSeveralThreads() throws Exception {
            final int threads = 8;
            final Duration duration = Duration.ofSeconds(5L);
            final ServicePair pair = services(Topology.REMOTE);
            final ExecutorService workers = executor(threads);
            final AtomicInteger endpoints = new AtomicInteger();
            final long deadline = System.nanoTime() + duration.toNanos();

            final List<Future<?>> done = new ArrayList<>();
            for (int thread = 0; thread < threads; thread++) {
                done.add(
                        workers.submit(
                                () -> {
                                    while (System.nanoTime() < deadline) {
                                        final int value = endpoints.incrementAndGet();
                                        final ValueEndpoint endpoint =
                                                new ValueEndpoint(pair.server, value);
                                        endpoint.start();
                                        final ValueGateway gateway =
                                                connect(pair, endpoint, ValueGateway.class);
                                        assertThat(await(gateway.foobar())).isEqualTo(value);
                                        await(endpoint.closeAsync());
                                    }
                                    return null;
                                }));
            }
            for (Future<?> future : done) {
                future.get(duration.plus(TIMEOUT).toMillis(), TimeUnit.MILLISECONDS);
            }
            record("endpoints started, called and stopped by 8 threads in 5 s", endpoints + "");

            closeService(pair.server);
            closeService(pair.client);
        }

        // M-59: services start and stop while every core is busy
        @Test
        void servicesStartAndStopUnderCpuLoad() throws Exception {
            final int services = 200;
            final int spinners = 4 * Runtime.getRuntime().availableProcessors();
            final AtomicBoolean stop = new AtomicBoolean();
            final ExecutorService load = executor(spinners);
            for (int i = 0; i < spinners; i++) {
                load.submit(
                        () -> {
                            long spins = 0;
                            while (!stop.get()) {
                                spins++;
                            }
                            return spins;
                        });
            }

            try {
                final long start = System.nanoTime();
                for (int i = 0; i < services; i++) {
                    final RpcService service = remoteService();
                    final ValueEndpoint endpoint = new ValueEndpoint(service, i);
                    endpoint.start();
                    assertThat(await(endpoint.getSelfGateway(ValueGateway.class).foobar()))
                            .isEqualTo(i);
                    closeAndForget(service);
                }
                record(
                        services
                                + " services started and stopped with "
                                + spinners
                                + " busy threads",
                        "took " + elapsedSince(start).toMillis() + " ms");
            } finally {
                stop.set(true);
            }
        }
    }

    // ------------------------------------------------------------------------
    //  Shutdown
    // ------------------------------------------------------------------------

    /** Closing endpoints and services in awkward ways. */
    @Nested
    class Shutdown {

        private final Duration fiveSeconds = Duration.ofSeconds(5L);

        // M-41: an endpoint can be closed from inside one of its RPC handlers
        @Test
        void endpointClosedFromItsHandlerTerminates() throws Exception {
            final ClosingEndpoint endpoint = new ClosingEndpoint(localService());
            endpoint.start();

            endpoint.getSelfGateway(ClosingGateway.class).closeEndpointFromHandler();

            endpoint.getTerminationFuture().get(fiveSeconds.toMillis(), TimeUnit.MILLISECONDS);
        }

        // M-41: a service can be closed from inside an RPC handler of one of its endpoints
        @Test
        void serviceClosedFromHandlerTerminates() throws Exception {
            final RpcService service = remoteService();
            final ClosingEndpoint endpoint = new ClosingEndpoint(service);
            endpoint.start();

            endpoint.getSelfGateway(ClosingGateway.class).closeServiceFromHandler();

            endpoint.getTerminationFuture().get(fiveSeconds.toMillis(), TimeUnit.MILLISECONDS);
            service.closeAsync().get(fiveSeconds.toMillis(), TimeUnit.MILLISECONDS);
        }

        // M-41: an endpoint can be closed from a task of the scheduled executor of its service
        @Test
        void endpointClosedFromExecutorTaskTerminates() throws Exception {
            final RpcService service = remoteService();
            final ClosingEndpoint endpoint = new ClosingEndpoint(service);
            endpoint.start();

            service.getScheduledExecutor().execute(endpoint::closeAsync);

            endpoint.getTerminationFuture().get(fiveSeconds.toMillis(), TimeUnit.MILLISECONDS);
        }

        // M-41: a service can be closed from a task of its scheduled executor
        @Test
        void serviceClosedFromExecutorTaskTerminates() throws Exception {
            final RpcService service = remoteService();
            final ClosingEndpoint endpoint = new ClosingEndpoint(service);
            endpoint.start();

            final CompletableFuture<CompletableFuture<Void>> serviceTermination =
                    new CompletableFuture<>();
            service.getScheduledExecutor()
                    .execute(() -> serviceTermination.complete(service.closeAsync()));

            endpoint.getTerminationFuture().get(fiveSeconds.toMillis(), TimeUnit.MILLISECONDS);
            await(serviceTermination).get(fiveSeconds.toMillis(), TimeUnit.MILLISECONDS);
        }

        // contract: when a service is closed right after one of its endpoints, the termination
        // futures of the endpoint and of the service both complete
        @Topology.SameService
        void endpointClosedRightBeforeItsServiceTerminates(Topology topology) throws Exception {
            final RpcService service = services(topology).server;
            final ClosingEndpoint endpoint = new ClosingEndpoint(service);
            endpoint.start();

            final CompletableFuture<Void> endpointTermination = endpoint.closeAsync();
            final CompletableFuture<Void> serviceTermination = service.closeAsync();

            serviceTermination.get(fiveSeconds.toMillis(), TimeUnit.MILLISECONDS);
            endpointTermination.get(fiveSeconds.toMillis(), TimeUnit.MILLISECONDS);
        }

        // M-44: every callAsync submitted right before or right after closeAsync completes or
        // fails within one second after the endpoint terminated
        @Test
        void callAsyncAroundCloseCompletesOrFails() throws Exception {
            final int calls = 200;
            final ValueEndpoint endpoint = new ValueEndpoint(localService(), 1);
            endpoint.start();
            final List<CompletableFuture<Integer>> results = new ArrayList<>();
            int thrown = 0;

            for (int i = 0; i < calls; i++) {
                final int value = i;
                results.add(endpoint.callInMainThread(() -> value, TIMEOUT));
                endpoint.runInMainThread(() -> {});
            }
            final CompletableFuture<Void> termination = endpoint.closeAsync();
            for (int i = 0; i < calls; i++) {
                final int value = i;
                try {
                    results.add(endpoint.callInMainThread(() -> value, TIMEOUT));
                    endpoint.runInMainThread(() -> {});
                } catch (RuntimeException e) {
                    thrown++;
                }
            }

            await(termination);
            final long deadline = System.nanoTime() + ONE_SECOND.toNanos();
            int pending = 0;
            int completed = 0;
            int failed = 0;
            for (CompletableFuture<Integer> result : results) {
                try {
                    result.get(Math.max(1L, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
                    completed++;
                } catch (ExecutionException e) {
                    failed++;
                } catch (TimeoutException e) {
                    pending++;
                }
            }
            record(
                    "callAsync around closeAsync, one second after termination",
                    "completed="
                            + completed
                            + " failed="
                            + failed
                            + " thrown="
                            + thrown
                            + " pending="
                            + pending);

            assertThat(pending).isZero();
        }

        // M-46: two connected services with calls in flight terminate normally and log nothing
        // at WARN or above with a stack trace
        @Test
        void servicesWithCallsInFlightTerminateQuietly() throws Exception {
            try (LogCapture log = LogCapture.atOrAbove(Level.WARN)) {
                final ServicePair pair = services(Topology.REMOTE);
                final DeferredEndpoint onServer = new DeferredEndpoint(pair.server, 10);
                onServer.start();
                final DeferredEndpoint onClient = new DeferredEndpoint(pair.client, 10);
                onClient.start();
                final DeferredGateway toServer =
                        await(pair.client.connect(onServer.getAddress(), DeferredGateway.class));
                final DeferredGateway toClient =
                        await(pair.server.connect(onClient.getAddress(), DeferredGateway.class));
                for (int i = 0; i < 10; i++) {
                    toServer.echoLater(i, TIMEOUT);
                    toClient.echoLater(i, TIMEOUT);
                }
                assertThat(
                                onServer.getExpectedCalls()
                                        .await(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS))
                        .isTrue();
                assertThat(
                                onClient.getExpectedCalls()
                                        .await(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS))
                        .isTrue();

                final CompletableFuture<Void> serverTermination = pair.server.closeAsync();
                final CompletableFuture<Void> clientTermination = pair.client.closeAsync();
                await(serverTermination);
                await(clientTermination);

                assertThat(
                                log.linesAtOrAbove(Level.WARN).stream()
                                        .filter(LogCapture.Line::hasStackTrace)
                                        .collect(Collectors.toList()))
                        .isEmpty();
            }
        }

        // M-47: a service which fails to start because its port is taken leaves no thread behind
        @Test
        void failedStartLeavesNoThreadBehind() throws Exception {
            // start and stop one service first so that lazily created shared threads exist
            closeAndForget(remoteService());
            final Set<Thread> threadsBefore = new HashSet<>(Thread.getAllStackTraces().keySet());

            try (ServerSocket occupied = new ServerSocket()) {
                occupied.bind(new InetSocketAddress(InetAddress.getByName("0.0.0.0"), 0));
                final int port = occupied.getLocalPort();

                assertThatThrownBy(
                                () ->
                                        register(
                                                rpcSystem
                                                        .remoteServiceBuilder(
                                                                configuration(),
                                                                "localhost",
                                                                String.valueOf(port))
                                                        .createAndStart()))
                        .isInstanceOf(Exception.class);
            }

            final long deadline = System.nanoTime() + fiveSeconds.toNanos();
            Set<Thread> leftBehind = newLiveThreads(threadsBefore);
            while (!leftBehind.isEmpty() && System.nanoTime() < deadline) {
                Thread.sleep(50L);
                leftBehind = newLiveThreads(threadsBefore);
            }
            record(
                    "threads alive 5 s after a failed start of a service",
                    String.valueOf(leftBehind.size()));

            assertThat(leftBehind).isEmpty();
        }

        private Set<Thread> newLiveThreads(Set<Thread> threadsBefore) {
            final Set<Thread> threads = new HashSet<>(Thread.getAllStackTraces().keySet());
            threads.removeAll(threadsBefore);
            threads.removeIf(thread -> !thread.isAlive());
            return threads;
        }
    }

    // ------------------------------------------------------------------------
    //  Error reporting
    // ------------------------------------------------------------------------

    /** What callers and logs learn about calls that cannot be transferred or that fail. */
    @Nested
    class ErrorReporting {

        // M-17: a call whose argument the receiver cannot deserialize fails within one second
        // and names the missing class; the next call works
        @Topology.TwoServices
        void undeserializableArgumentFailsTheCallExplicitly(Topology topology) throws Exception {
            final ServicePair pair = services(topology);
            final UntransferableEndpoint endpoint = new UntransferableEndpoint(pair.server);
            endpoint.start();
            final UntransferableGateway gateway =
                    connect(pair, endpoint, UntransferableGateway.class);

            final long start = System.nanoTime();
            final Throwable failure =
                    awaitFailure(
                            gateway.accept(new UnknownClassArgument(), Duration.ofSeconds(3L)));
            final Duration elapsed = elapsedSince(start);
            record(
                    "argument which the receiver cannot deserialize (" + topology + ")",
                    describe(failure, elapsed));

            assertThat(await(gateway.ping())).isEqualTo(1);
            assertThat(endpoint.getAccepted()).isZero();
            assertThat(failure)
                    .satisfies(FlinkAssertions.anyCauseMatches(UnknownClassArgument.MISSING_CLASS));
            assertThat(elapsed).isLessThan(ONE_SECOND);
        }

        // M-17: a call whose failure cause the caller cannot deserialize fails within one second
        // and names the missing class; the next call works
        @Topology.TwoServices
        void undeserializableFailureCauseFailsTheCallExplicitly(Topology topology)
                throws Exception {
            final ServicePair pair = services(topology);
            final UntransferableEndpoint endpoint = new UntransferableEndpoint(pair.server);
            endpoint.start();
            final UntransferableGateway gateway =
                    connect(pair, endpoint, UntransferableGateway.class);

            final long start = System.nanoTime();
            final Throwable failure =
                    awaitFailure(gateway.failWithUnknownClass(Duration.ofSeconds(3L)));
            final Duration elapsed = elapsedSince(start);
            record(
                    "failure cause which the caller cannot deserialize (" + topology + ")",
                    describe(failure, elapsed));

            assertThat(await(gateway.ping())).isEqualTo(1);
            assertThat(failure)
                    .satisfies(
                            FlinkAssertions.anyCauseMatches(UnknownClassException.MISSING_CLASS));
            assertThat(elapsed).isLessThan(ONE_SECOND);
        }

        // M-68: a fire-and-forget call above the frame size is not delivered, and the caller
        // gets an exception or one ERROR log line which names the method
        @Test
        void oversizedFireAndForgetCallIsReported() throws Exception {
            try (LogCapture log = LogCapture.atOrAbove(Level.ERROR)) {
                final Configuration configuration = configuration();
                configuration.set(RpcOptions.FRAMESIZE, SMALL_FRAME_SIZE + "b");
                final ServicePair pair = services(Topology.REMOTE, configuration);
                final MessageEndpoint endpoint = new MessageEndpoint(pair.server, "message");
                endpoint.start();
                final MessageGateway gateway = connect(pair, endpoint, MessageGateway.class);

                boolean thrown = false;
                try {
                    gateway.tellPayload(new byte[SMALL_FRAME_SIZE + 1]);
                } catch (Throwable thrownByCall) {
                    thrown = true;
                }
                gateway.tellPayload(new byte[10]);
                // everything sent before this call was handled when it returns
                assertThat(await(gateway.messageAsync())).isEqualTo("message");
                // the log line of the dropped call may be written asynchronously
                final long deadline = System.nanoTime() + Duration.ofSeconds(2L).toNanos();
                while (!thrown
                        && log.linesAtOrAbove(Level.ERROR).isEmpty()
                        && System.nanoTime() < deadline) {
                    Thread.sleep(20L);
                }
                final List<LogCapture.Line> errorsNamingMethod =
                        log.linesAtOrAbove(Level.ERROR).stream()
                                .filter(line -> line.mentions("tellPayload"))
                                .collect(Collectors.toList());
                record(
                        "fire-and-forget call above the frame size",
                        "thrown="
                                + thrown
                                + " errorLinesNamingTheMethod="
                                + errorsNamingMethod.size()
                                + " errorLines="
                                + log.linesAtOrAbove(Level.ERROR).size());

                assertThat(endpoint.getToldLengths()).containsExactly(10);
                assertThat(thrown || errorsNamingMethod.size() == 1)
                        .as(
                                "the caller got an exception or exactly one ERROR line names the method")
                        .isTrue();
            }
        }

        // M-70: a RuntimeException thrown by a runnable of runAsync is logged at ERROR and the
        // endpoint keeps working
        @Test
        void exceptionInRunAsyncIsLoggedAndEndpointKeepsWorking() throws Exception {
            try (LogCapture log = LogCapture.atOrAbove(Level.ERROR)) {
                final ThrowingEndpoint endpoint = new ThrowingEndpoint(localService());
                endpoint.start();

                endpoint.runInMainThread(
                        () -> {
                            throw new ContractTestRuntimeException("thrown by runAsync");
                        });

                assertThat(await(endpoint.getSelfGateway(ThrowingGateway.class).ping()))
                        .isEqualTo(1);
                assertThat(endpoint.getTerminationFuture()).isNotDone();
                assertThat(waitForLine(log, "thrown by runAsync")).isTrue();
            }
        }

        // M-70: a RuntimeException thrown by a void RPC method is logged at ERROR and the
        // endpoint keeps working
        @Topology.LocalAndRemote
        void exceptionInVoidRpcIsLoggedAndEndpointKeepsWorking(Topology topology) throws Exception {
            try (LogCapture log = LogCapture.atOrAbove(Level.ERROR)) {
                final ServicePair pair = services(topology);
                final ThrowingEndpoint endpoint = new ThrowingEndpoint(pair.server);
                endpoint.start();
                final ThrowingGateway gateway = connect(pair, endpoint, ThrowingGateway.class);

                gateway.throwInVoidMethod();

                assertThat(await(gateway.ping())).isEqualTo(1);
                assertThat(endpoint.getTerminationFuture()).isNotDone();
                assertThat(waitForLine(log, "thrown by a void RPC method")).isTrue();
            }
        }

        // M-72: calls to a stopped remote service do not throw on the calling thread
        @Topology.TwoServices
        void callsToStoppedServiceDoNotThrow(Topology topology) throws Exception {
            final ServicePair pair = services(topology);
            final TransferEndpoint endpoint = new TransferEndpoint(pair.server);
            endpoint.start();
            final TransferGateway gateway = connect(pair, endpoint, TransferGateway.class);
            closeService(pair.server);

            for (int i = 0; i < 100; i++) {
                gateway.send(i);
                final CompletableFuture<Object> result = gateway.echo(i);
                assertThat(result).isNotNull();
            }
            awaitFailure(gateway.echo(0));
        }

        // M-72: calls to an endpoint which does not process them do not throw on the calling
        // thread
        @Test
        void callsToBusyPeerDoNotThrow() throws Exception {
            final ServicePair pair = services(Topology.REMOTE);
            final BlockingEndpoint endpoint = new BlockingEndpoint(pair.server);
            endpoint.start();
            final BlockingGateway gateway = connect(pair, endpoint, BlockingGateway.class);
            final int calls = 20_000;

            try {
                gateway.block(TIMEOUT);
                assertThat(endpoint.getEntered().await(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS))
                        .isTrue();
                CompletableFuture<Integer> last = null;
                for (int i = 0; i < calls; i++) {
                    gateway.tellNumbered(i, new byte[1024]);
                    if (i % 20 == 0) {
                        last = gateway.numbered(i, TIMEOUT);
                    }
                }
                endpoint.release();

                assertThat(await(last)).isEqualTo(calls - 20);
            } finally {
                endpoint.release();
            }
        }

        // M-77: the logging context of an endpoint is set for its RPCs, runAsync, callAsync,
        // onStart and onStop, and another endpoint of the service does not inherit it
        @Topology.SameService
        void loggingContextIsSetForEndpointCodeOnly(Topology topology) throws Exception {
            final RpcService service = services(topology).server;
            final MdcEndpoint withContext =
                    new MdcEndpoint(service, Collections.singletonMap("flink-job-id", "x"));
            final MdcEndpoint withoutContext = new MdcEndpoint(service, Collections.emptyMap());
            withContext.start();
            withoutContext.start();
            final MdcGateway gatewayWithContext = withContext.getSelfGateway(MdcGateway.class);
            final MdcGateway gatewayWithoutContext =
                    withoutContext.getSelfGateway(MdcGateway.class);

            for (int i = 0; i < 100; i++) {
                assertThat(await(gatewayWithContext.jobIdInRpc())).isEqualTo("x");
                assertThat(await(gatewayWithoutContext.jobIdInRpc())).isEqualTo("null");
            }
            assertThat(await(withContext.jobIdInRunAsync())).isEqualTo("x");
            assertThat(await(withContext.jobIdInCallAsync())).isEqualTo("x");
            assertThat(await(withoutContext.jobIdInRunAsync())).isEqualTo("null");
            assertThat(await(withContext.getJobIdInOnStart())).isEqualTo("x");
            await(withContext.closeAsync());
            assertThat(await(withContext.getJobIdInOnStop())).isEqualTo("x");
            assertThat(await(gatewayWithoutContext.jobIdInRpc())).isEqualTo("null");
        }

        private boolean waitForLine(LogCapture log, String text) throws InterruptedException {
            final long deadline = System.nanoTime() + Duration.ofSeconds(5L).toNanos();
            while (System.nanoTime() < deadline) {
                if (log.linesAtOrAbove(Level.ERROR).stream()
                        .anyMatch(line -> line.mentions(text))) {
                    return true;
                }
                Thread.sleep(20L);
            }
            return false;
        }
    }

    // ------------------------------------------------------------------------
    //  Addresses
    // ------------------------------------------------------------------------

    /** Addresses which differ from what the server calls itself, and unusual host names. */
    @Nested
    class Addresses {

        // M-53: a service advertised as localhost which is dialled under another name of the same
        // host is reached, or the connect fails within one second and names both addresses
        @ParameterizedTest
        @ValueSource(strings = {"127.0.0.1", "LOCALHOST", "::1"})
        void dialledAddressDiffersFromAdvertisedAddress(String dialledHost) throws Exception {
            final Configuration configuration = configuration();
            configuration.set(RpcOptions.ASK_TIMEOUT_DURATION, Duration.ofSeconds(3L));
            final ServicePair pair = services(Topology.REMOTE, configuration);
            final ValueEndpoint endpoint = new ValueEndpoint(pair.server, "addressed", 9);
            endpoint.start();
            final String dialled =
                    rpcSystem.getRpcUrl(
                            dialledHost,
                            pair.server.getPort(),
                            "addressed",
                            AddressResolution.NO_ADDRESS_RESOLUTION,
                            configuration);

            final long start = System.nanoTime();
            Throwable failure = null;
            String outcome;
            try {
                final ValueGateway gateway =
                        await(pair.client.connect(dialled, ValueGateway.class));
                assertThat(await(gateway.foobar())).isEqualTo(9);
                outcome = "connected and called after " + elapsedSince(start).toMillis() + " ms";
            } catch (ExecutionException e) {
                failure = e.getCause();
                outcome = describe(failure, elapsedSince(start));
            }
            final Duration elapsed = elapsedSince(start);
            record("service advertised as localhost, dialled as " + dialledHost, outcome);

            if (failure != null) {
                assertThat(elapsed).isLessThan(ONE_SECOND);
                assertThat(failure)
                        .satisfies(FlinkAssertions.anyCauseMatches(dialledHost))
                        .satisfies(FlinkAssertions.anyCauseMatches(endpoint.getAddress()));
            }
        }

        // M-54: host names with a digit after a dot, a leading digit or an underscore survive the
        // round trip through an RPC URL
        @ParameterizedTest
        @ValueSource(strings = {"flink-session.1047-asm", "1abc", "a_b"})
        void unusualHostNameRoundTripsThroughRpcUrl(String host) throws Exception {
            final String url =
                    rpcSystem.getRpcUrl(
                            host,
                            6123,
                            "endpoint",
                            AddressResolution.NO_ADDRESS_RESOLUTION,
                            configuration());

            final InetSocketAddress socketAddress = rpcSystem.getInetSocketAddressFromRpcUrl(url);

            assertThat(socketAddress.getHostString()).isEqualTo(host);
            assertThat(socketAddress.getPort()).isEqualTo(6123);
        }

        // M-54: a connect to a host name with a digit after a dot, a leading digit or an
        // underscore fails with an RpcConnectionException which names the host
        @ParameterizedTest
        @ValueSource(strings = {"flink-session.1047-asm", "1abc", "a_b"})
        void connectToUnusualHostNameFailsNamingTheHost(String host) throws Exception {
            final Configuration configuration = configuration();
            configuration.set(RpcOptions.ASK_TIMEOUT_DURATION, Duration.ofSeconds(5L));
            final RpcService service = remoteService(configuration);
            final String url =
                    rpcSystem.getRpcUrl(
                            host,
                            6123,
                            "endpoint",
                            AddressResolution.NO_ADDRESS_RESOLUTION,
                            configuration);

            assertThat(awaitFailure(service.connect(url, ValueGateway.class)))
                    .isInstanceOf(RpcConnectionException.class)
                    .hasMessageContaining(host);
        }
    }

    // ------------------------------------------------------------------------
    //  Transport security
    // ------------------------------------------------------------------------

    /** TLS details; only runs when the base configuration enables internal SSL. */
    @Nested
    class TransportSecurity {

        @TempDir Path temporaryFolder;

        // M-62: a connect between services without a common TLS protocol version fails with an
        // SSLHandshakeException in the cause chain, on the first and on the tenth attempt
        @Test
        void disjointProtocolsFailWithHandshakeException() throws Exception {
            assumeTrue(SecurityOptions.isInternalSSLEnabled(baseConfiguration()));
            final Configuration serverConfiguration = configuration();
            serverConfiguration.set(SecurityOptions.SSL_PROTOCOL, "TLSv1.2");
            serverConfiguration.set(
                    SecurityOptions.SSL_ALGORITHMS, "TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256");
            final Configuration clientConfiguration = configuration();
            clientConfiguration.set(SecurityOptions.SSL_PROTOCOL, "TLSv1.3");
            clientConfiguration.set(SecurityOptions.SSL_ALGORITHMS, "TLS_AES_128_GCM_SHA256");
            final RpcService server = remoteService(serverConfiguration);
            final RpcService client = remoteService(clientConfiguration);
            final ValueEndpoint endpoint = new ValueEndpoint(server, 1);
            endpoint.start();

            final List<Throwable> failures = new ArrayList<>();
            for (int attempt = 1; attempt <= 10; attempt++) {
                final long start = System.nanoTime();
                final Throwable failure =
                        awaitFailure(client.connect(endpoint.getAddress(), ValueGateway.class));
                failures.add(failure);
                if (attempt == 1 || attempt == 10) {
                    record(
                            "connect without a common TLS protocol version, attempt " + attempt,
                            describe(failure, elapsedSince(start)));
                }
            }

            assertThat(failures.get(0))
                    .satisfies(FlinkAssertions.anyCauseMatches(SSLHandshakeException.class));
            assertThat(failures.get(9))
                    .satisfies(FlinkAssertions.anyCauseMatches(SSLHandshakeException.class));
        }

        // M-62: a TLS client which only offers a cipher suite that is not configured is refused
        @Test
        void clientWithUnlistedCipherSuiteIsRefused() throws Exception {
            assumeTrue(SecurityOptions.isInternalSSLEnabled(baseConfiguration()));
            final Configuration configuration = configuration();
            configuration.set(SecurityOptions.SSL_PROTOCOL, "TLSv1.2");
            configuration.set(
                    SecurityOptions.SSL_ALGORITHMS, "TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256");
            final RpcService server = remoteService(configuration);

            final SSLContext sslContext = clientSslContext(configuration);
            try (SSLSocket socket =
                    (SSLSocket)
                            sslContext
                                    .getSocketFactory()
                                    .createSocket("localhost", server.getPort())) {
                socket.setSoTimeout((int) TIMEOUT.toMillis());
                socket.setEnabledProtocols(new String[] {"TLSv1.2"});
                socket.setEnabledCipherSuites(
                        new String[] {"TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384"});

                assertThatThrownBy(socket::startHandshake).isInstanceOf(IOException.class);
            }
        }

        // M-63: a keystore password with a double quote, a backslash and a dollar sign works
        @Test
        void keystorePasswordWithSpecialCharactersWorks() throws Exception {
            assumeTrue(SecurityOptions.isInternalSSLEnabled(baseConfiguration()));
            final String password = "pa\"ss\\wo$rd";
            final Path keystore =
                    SslTestUtils.generateInternalKeystore(
                            temporaryFolder, "special.keystore", password);
            final Configuration configuration = configuration();
            configuration.set(SecurityOptions.SSL_INTERNAL_KEYSTORE, keystore.toString());
            configuration.set(SecurityOptions.SSL_INTERNAL_TRUSTSTORE, keystore.toString());
            configuration.set(SecurityOptions.SSL_INTERNAL_KEYSTORE_PASSWORD, password);
            configuration.set(SecurityOptions.SSL_INTERNAL_TRUSTSTORE_PASSWORD, password);
            configuration.set(SecurityOptions.SSL_INTERNAL_KEY_PASSWORD, password);

            final ServicePair pair = services(Topology.REMOTE, configuration);
            final ValueEndpoint endpoint = new ValueEndpoint(pair.server, 5);
            endpoint.start();

            assertThat(await(connect(pair, endpoint, ValueGateway.class).foobar())).isEqualTo(5);
        }

        // M-63: the DEBUG log of a service with internal SSL does not contain the store password
        @Test
        void debugLogDoesNotContainStorePassword() throws Exception {
            assumeTrue(SecurityOptions.isInternalSSLEnabled(baseConfiguration()));
            final String password =
                    baseConfiguration().get(SecurityOptions.SSL_INTERNAL_KEYSTORE_PASSWORD);
            try (LogCapture log = LogCapture.atOrAbove(Level.DEBUG)) {
                final ServicePair pair = services(Topology.REMOTE);
                final ValueEndpoint endpoint = new ValueEndpoint(pair.server, 5);
                endpoint.start();
                assertThat(await(connect(pair, endpoint, ValueGateway.class).foobar()))
                        .isEqualTo(5);
                closeService(pair.client);
                closeService(pair.server);

                assertThat(log.lines()).isNotEmpty();
                assertThat(
                                log.lines().stream()
                                        .filter(line -> line.mentions(password))
                                        .map(line -> line.logger)
                                        .collect(Collectors.toList()))
                        .isEmpty();
            }
        }

        // M-64: a client which the server keeps refusing and which keeps retrying does not leak
        // file descriptors
        @Test
        void refusedPeerWhichRetriesDoesNotLeakFileDescriptors() throws Exception {
            assumeTrue(SecurityOptions.isInternalSSLEnabled(baseConfiguration()));
            final OperatingSystemMXBean os = ManagementFactory.getOperatingSystemMXBean();
            assumeTrue(os instanceof UnixOperatingSystemMXBean);
            final UnixOperatingSystemMXBean unix = (UnixOperatingSystemMXBean) os;
            final int attempts = 10_000;
            final Configuration trusted = configuration();
            trusted.set(RpcOptions.ASK_TIMEOUT_DURATION, Duration.ofSeconds(5L));
            final Configuration untrusted = new Configuration(trusted);
            untrusted.set(
                    SecurityOptions.SSL_INTERNAL_KEYSTORE,
                    SslTestUtils.generateInternalKeystore(temporaryFolder, "untrusted.keystore")
                            .toString());
            final RpcService server = remoteService(trusted);
            final RpcService client = remoteService(untrusted);
            final ValueEndpoint endpoint = new ValueEndpoint(server, 1);
            endpoint.start();
            // the first refusals open whatever is opened once
            for (int attempt = 0; attempt < 100; attempt++) {
                awaitFailure(client.connect(endpoint.getAddress(), ValueGateway.class));
            }

            final long descriptorsBefore = unix.getOpenFileDescriptorCount();
            for (int attempt = 0; attempt < attempts; attempt++) {
                awaitFailure(client.connect(endpoint.getAddress(), ValueGateway.class));
            }
            final long descriptorsAfter = unix.getOpenFileDescriptorCount();
            record(
                    "open file descriptors over " + attempts + " refused connects",
                    "before=" + descriptorsBefore + " after=" + descriptorsAfter);

            assertThat(descriptorsAfter - descriptorsBefore).isLessThan(100L);
        }

        private SSLContext clientSslContext(Configuration configuration) throws Exception {
            final char[] password =
                    configuration.get(SecurityOptions.SSL_INTERNAL_KEYSTORE_PASSWORD).toCharArray();
            final KeyStore keyStore = KeyStore.getInstance("PKCS12");
            try (InputStream in =
                    Files.newInputStream(
                            Paths.get(configuration.get(SecurityOptions.SSL_INTERNAL_KEYSTORE)))) {
                keyStore.load(in, password);
            }
            final KeyManagerFactory keyManagers =
                    KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            keyManagers.init(keyStore, password);
            final TrustManagerFactory trustManagers =
                    TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            trustManagers.init(keyStore);
            final SSLContext sslContext = SSLContext.getInstance("TLS");
            sslContext.init(keyManagers.getKeyManagers(), trustManagers.getTrustManagers(), null);
            return sslContext;
        }
    }

    // ------------------------------------------------------------------------
    //  Resources
    // ------------------------------------------------------------------------

    /** Resources per gateway, per call and per foreign connection. */
    @Nested
    class Resources {

        // M-65: gateways own no threads: 100,000 connects to 100 endpoints of one peer leave the
        // thread count flat
        @Test
        void gatewaysDoNotOwnThreads() throws Exception {
            final int endpoints = 100;
            final int connectsPerEndpoint = 1_000;
            final ServicePair pair = services(Topology.REMOTE);
            final List<String> addresses = new ArrayList<>();
            for (int i = 0; i < endpoints; i++) {
                final ValueEndpoint endpoint = new ValueEndpoint(pair.server, i);
                endpoint.start();
                addresses.add(endpoint.getAddress());
            }
            // connect to every endpoint once so that the connection and its threads exist
            for (String address : addresses) {
                await(pair.client.connect(address, ValueGateway.class));
            }
            final int threadsBefore = ManagementFactory.getThreadMXBean().getThreadCount();

            final long start = System.nanoTime();
            for (int round = 0; round < connectsPerEndpoint; round++) {
                final List<CompletableFuture<ValueGateway>> connects = new ArrayList<>(endpoints);
                for (String address : addresses) {
                    connects.add(pair.client.connect(address, ValueGateway.class));
                }
                for (CompletableFuture<ValueGateway> connect : connects) {
                    await(connect);
                }
            }
            final int threadsAfter = ManagementFactory.getThreadMXBean().getThreadCount();
            record(
                    "live threads over " + endpoints * connectsPerEndpoint + " connects",
                    "before="
                            + threadsBefore
                            + " after="
                            + threadsAfter
                            + " took "
                            + elapsedSince(start).toMillis()
                            + " ms");

            assertThat(
                            await(
                                    await(
                                                    pair.client.connect(
                                                            addresses.get(42), ValueGateway.class))
                                            .foobar()))
                    .isEqualTo(42);
            // a thread per gateway or per connect would add at least 100
            assertThat(threadsAfter - threadsBefore).isLessThan(50);
        }

        // M-66: local gateway methods and timed-out calls leave nothing behind: the heap after a
        // garbage collection is recorded and may not grow by more than 32 MiB
        @Test
        void timedOutCallsAreNotRetained() throws Exception {
            final int timedOutCalls = 10_000;
            final ServicePair pair = services(Topology.REMOTE);
            final DeferredEndpoint endpoint = new DeferredEndpoint(pair.server, 0);
            endpoint.start();
            final DeferredGateway gateway = connect(pair, endpoint, DeferredGateway.class);
            timeOut(gateway, 1_000);
            final long heapBefore = usedHeapAfterGc();

            for (int i = 0; i < 1_000_000; i++) {
                gateway.getAddress();
            }
            timeOut(gateway, timedOutCalls);
            // calls which timed out at the caller may still be on their way to the endpoint
            final long deadline = System.nanoTime() + TIMEOUT.toNanos();
            while (endpoint.getNeverCalls() < timedOutCalls + 1_000
                    && System.nanoTime() < deadline) {
                Thread.sleep(20L);
            }
            final long heapAfter = usedHeapAfterGc();
            record(
                    "used heap after GC over " + timedOutCalls + " timed-out calls",
                    "before=" + heapBefore / 1024 + " KiB after=" + heapAfter / 1024 + " KiB");

            assertThat(endpoint.getNeverCalls()).isEqualTo(timedOutCalls + 1_000);
            assertThat(heapAfter - heapBefore).isLessThan(32L * 1024 * 1024);
        }

        // M-75: foreign bytes on the port of a service close only the sockets which sent them;
        // calls between services keep completing
        @Test
        void foreignBytesOnThePortAreContained() throws Exception {
            final ServicePair pair = services(Topology.REMOTE);
            final ValueEndpoint endpoint = new ValueEndpoint(pair.server, 3);
            endpoint.start();
            final ValueGateway gateway = connect(pair, endpoint, ValueGateway.class);
            final byte[] randomBytes = new byte[1024 * 1024];
            new Random(40788L).nextBytes(randomBytes);
            final List<byte[]> payloads = new ArrayList<>();
            payloads.add(
                    "GET / HTTP/1.1\r\nHost: localhost\r\n\r\n"
                            .getBytes(StandardCharsets.US_ASCII));
            payloads.add(new byte[] {0x7f, (byte) 0xff, (byte) 0xff, (byte) 0xff, 1, 2, 3, 4});
            payloads.add(randomBytes);

            final List<String> socketOutcomes = new ArrayList<>();
            boolean allClosed = true;
            for (byte[] payload : payloads) {
                try (Socket socket = new Socket("localhost", pair.server.getPort())) {
                    socket.setSoTimeout(10_000);
                    String outcome;
                    try {
                        socket.getOutputStream().write(payload);
                        socket.getOutputStream().flush();
                        for (int i = 0; i < 100; i++) {
                            assertThat(await(gateway.foobar())).isEqualTo(3);
                        }
                        final InputStream in = socket.getInputStream();
                        final byte[] buffer = new byte[4096];
                        int read;
                        do {
                            read = in.read(buffer);
                        } while (read >= 0);
                        outcome = "closed by the service";
                    } catch (SocketTimeoutException e) {
                        outcome = "still open after 10 s";
                        allClosed = false;
                    } catch (IOException e) {
                        outcome = "reset by the service";
                    }
                    socketOutcomes.add(payload.length + " bytes: " + outcome);
                }
            }
            record(
                    "sockets which sent foreign bytes to the port of a service",
                    socketOutcomes + "");

            for (int i = 0; i < 100; i++) {
                assertThat(await(gateway.foobar())).isEqualTo(3);
            }
            assertThat(allClosed).isTrue();
        }

        private void timeOut(DeferredGateway gateway, int calls) throws Exception {
            final List<CompletableFuture<Integer>> results = new ArrayList<>(calls);
            for (int i = 0; i < calls; i++) {
                results.add(gateway.never(Duration.ofMillis(200L)));
            }
            for (CompletableFuture<Integer> result : results) {
                assertThat(awaitFailure(result)).isInstanceOf(TimeoutException.class);
            }
        }

        private long usedHeapAfterGc() {
            long used = Long.MAX_VALUE;
            for (int i = 0; i < 5; i++) {
                System.gc();
                used =
                        Math.min(
                                used,
                                ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed());
            }
            return used;
        }
    }
}
