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

package org.apache.flink.runtime.rpc.netty;

import org.apache.flink.configuration.Configuration;
import org.apache.flink.core.testutils.CommonTestUtils;
import org.apache.flink.runtime.rpc.RpcEndpoint;
import org.apache.flink.runtime.rpc.RpcGateway;
import org.apache.flink.runtime.rpc.RpcService;
import org.apache.flink.runtime.rpc.messages.RemoteRpcInvocation;
import org.apache.flink.runtime.rpc.netty.NettyRpcTestUtils.EchoEndpoint;
import org.apache.flink.runtime.rpc.netty.NettyRpcTestUtils.EchoGateway;
import org.apache.flink.util.InstantiationUtil;

import org.apache.flink.shaded.netty4.io.netty.channel.Channel;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Tests that two RPC services share one connection for the calls in both directions. */
class SharedConnectionTest {

    private final List<NettyRpcService> services = new ArrayList<>();

    @AfterEach
    void stopServices() throws Exception {
        for (NettyRpcService service : services) {
            service.closeAsync().get(30, TimeUnit.SECONDS);
        }
    }

    @ParameterizedTest(name = "sharing enabled by the caller: {0}, by the callee: {1}")
    @CsvSource({"true, true, 1", "true, false, 2", "false, true, 2", "false, false, 2"})
    void calleeCallsBackOnTheConnectionOfTheCallerIfBothShare(
            boolean callerShares, boolean calleeShares, int expectedConnections) throws Exception {
        final Peer caller = startPeer(callerShares);
        final Peer callee = startPeer(calleeShares);

        assertThat(caller.connectTo(callee).echo("there").get(30, TimeUnit.SECONDS))
                .isEqualTo("there");
        assertThat(callee.connectTo(caller).echo("back").get(30, TimeUnit.SECONDS))
                .isEqualTo("back");

        assertThat(caller.openConnections()).isEqualTo(expectedConnections);
        assertThat(callee.openConnections()).isEqualTo(expectedConnections);
        assertThat(callee.connectionTo(caller).isDialedByPeer())
                .isEqualTo(expectedConnections == 1);
    }

    @Test
    void servicesDialingEachOtherAtOnceKeepTheConnectionOfTheSmallerAddress() throws Exception {
        for (int iteration = 0; iteration < 50; iteration++) {
            final Peer first = startPeer(true);
            final Peer second = startPeer(true);
            final Peer smaller = first.hostPort.compareTo(second.hostPort) < 0 ? first : second;
            final Peer larger = smaller == first ? second : first;
            // both dials exist before either goes ahead
            final CountDownLatch dial = new CountDownLatch(1);
            first.holdLookups(dial, null);
            second.holdLookups(dial, null);

            final CompletableFuture<EchoGateway> firstToSecond = first.connectAsync(second);
            final CompletableFuture<EchoGateway> secondToFirst = second.connectAsync(first);
            dial.countDown();

            assertThat(firstToSecond.get(30, TimeUnit.SECONDS).echo("a").get(30, TimeUnit.SECONDS))
                    .as("iteration %s", iteration)
                    .isEqualTo("a");
            assertThat(secondToFirst.get(30, TimeUnit.SECONDS).echo("b").get(30, TimeUnit.SECONDS))
                    .as("iteration %s", iteration)
                    .isEqualTo("b");
            waitForOneConnection(first, second);
            assertThat(smaller.connectionTo(larger).isDialedByPeer())
                    .as("iteration %s", iteration)
                    .isFalse();
            assertThat(larger.connectionTo(smaller).isDialedByPeer())
                    .as("iteration %s", iteration)
                    .isTrue();

            first.service.closeAsync().get(30, TimeUnit.SECONDS);
            second.service.closeAsync().get(30, TimeUnit.SECONDS);
        }
    }

    @Test
    void connectionOfThePeerWaitsForTheDialOfTheSmallerAddressAndTakesOverIfItFails()
            throws Exception {
        final Peer[] peers = startPeersInOrderOfAddress();
        final Peer smaller = peers[0];
        final Peer larger = peers[1];
        final CountDownLatch lookupStarted = new CountDownLatch(1);
        final CountDownLatch failLookup = new CountDownLatch(1);
        smaller.holdLookups(failLookup, lookupStarted);
        smaller.failLookups = true;
        // longer than the test takes
        smaller.service.getTransport().setParkMillis(600_000L);

        final CompletableFuture<EchoGateway> smallerToLarger = smaller.connectAsync(larger);
        assertThat(lookupStarted.await(30, TimeUnit.SECONDS)).isTrue();
        final CompletableFuture<EchoGateway> largerToSmaller = larger.connectAsync(smaller);

        // the smaller address is still dialing, so the connection of the larger one has to wait
        CommonTestUtils.waitUtil(
                () -> smaller.openConnections() == 1,
                Duration.ofSeconds(30),
                "The connection was not accepted.");
        assertThatThrownBy(() -> largerToSmaller.get(500, TimeUnit.MILLISECONDS))
                .isInstanceOf(TimeoutException.class);
        assertThat(smallerToLarger).isNotDone();

        failLookup.countDown();

        // the calls that waited for the failed dial travel on the connection of the peer
        assertThat(smallerToLarger.get(30, TimeUnit.SECONDS).echo("a").get(30, TimeUnit.SECONDS))
                .isEqualTo("a");
        assertThat(largerToSmaller.get(30, TimeUnit.SECONDS).echo("b").get(30, TimeUnit.SECONDS))
                .isEqualTo("b");
        waitForOneConnection(smaller, larger);
        assertThat(smaller.connectionTo(larger).isDialedByPeer()).isTrue();
        assertThat(larger.connectionTo(smaller).isDialedByPeer()).isFalse();
    }

    @Test
    void connectionOfThePeerDoesNotWaitLongForASlowDial() throws Exception {
        final Peer[] peers = startPeersInOrderOfAddress();
        final Peer smaller = peers[0];
        final Peer larger = peers[1];
        final CountDownLatch lookupStarted = new CountDownLatch(1);
        final CountDownLatch finishLookup = new CountDownLatch(1);
        smaller.holdLookups(finishLookup, lookupStarted);
        smaller.service.getTransport().setParkMillis(50L);

        final CompletableFuture<EchoGateway> smallerToLarger = smaller.connectAsync(larger);
        assertThat(lookupStarted.await(30, TimeUnit.SECONDS)).isTrue();

        try {
            // the dial of the smaller address has not got anywhere, the larger one goes ahead
            assertThat(larger.connectTo(smaller).echo("a").get(30, TimeUnit.SECONDS))
                    .isEqualTo("a");
            assertThat(smallerToLarger).isNotDone();
        } finally {
            finishLookup.countDown();
        }

        // each side then keeps the connection it dialed
        assertThat(smallerToLarger.get(30, TimeUnit.SECONDS).echo("b").get(30, TimeUnit.SECONDS))
                .isEqualTo("b");
        assertThat(smaller.connectionTo(larger).isDialedByPeer()).isFalse();
        assertThat(larger.connectionTo(smaller).isDialedByPeer()).isFalse();
        assertThat(smaller.openConnections()).isEqualTo(2);
        assertThat(larger.openConnections()).isEqualTo(2);
    }

    @Test
    void dialOfTheLargerAddressGivesWayToTheConnectionOfThePeer() throws Exception {
        final Peer[] peers = startPeersInOrderOfAddress();
        final Peer smaller = peers[0];
        final Peer larger = peers[1];
        final CountDownLatch lookupStarted = new CountDownLatch(1);
        final CountDownLatch finishLookup = new CountDownLatch(1);
        larger.holdLookups(finishLookup, lookupStarted);

        final CompletableFuture<EchoGateway> largerToSmaller = larger.connectAsync(smaller);
        assertThat(lookupStarted.await(30, TimeUnit.SECONDS)).isTrue();
        final CompletableFuture<EchoGateway> smallerToLarger = smaller.connectAsync(larger);

        try {
            // the calls of the larger address do not wait for its own dial
            assertThat(
                            largerToSmaller
                                    .get(30, TimeUnit.SECONDS)
                                    .echo("a")
                                    .get(30, TimeUnit.SECONDS))
                    .isEqualTo("a");
            assertThat(
                            smallerToLarger
                                    .get(30, TimeUnit.SECONDS)
                                    .echo("b")
                                    .get(30, TimeUnit.SECONDS))
                    .isEqualTo("b");
        } finally {
            finishLookup.countDown();
        }

        // the dial that was not needed leaves no second connection behind
        waitForOneConnection(smaller, larger);
        assertThat(larger.connectionTo(smaller).isDialedByPeer()).isTrue();
        assertThat(larger.connectTo(smaller).echo("c").get(30, TimeUnit.SECONDS)).isEqualTo("c");
        assertThat(smaller.openConnections()).isEqualTo(1);
    }

    @ParameterizedTest(name = "sharing enabled: {0}")
    @ValueSource(booleans = {true, false})
    void callsOnANewConnectionWaitForThoseOfTheLostOne(boolean shared) throws Exception {
        final int calls = 100;
        final Configuration configuration = new Configuration();
        configuration.set(NettyRpcConfiguration.SHARED_CONNECTIONS, shared);
        // with one thread the receiver handles the calls of a connection in batches, between which
        // those of another connection would slip in
        final NettyRpcService receiver =
                NettyRpcTestUtils.startRemoteServiceWithOneDispatcherThread(configuration);
        services.add(receiver);
        final HoldingEndpoint endpoint = new HoldingEndpoint(receiver);
        endpoint.start();
        final Peer sender = startPeer(shared);
        if (shared) {
            // the calls of the sender then travel on a connection which the receiver dialed
            assertThat(
                            receiver.connect(sender.endpoint.getAddress(), EchoGateway.class)
                                    .get(30, TimeUnit.SECONDS)
                                    .echo("up")
                                    .get(30, TimeUnit.SECONDS))
                    .isEqualTo("up");
        }
        final HoldingGateway gateway =
                sender.service
                        .connect(endpoint.getAddress(), HoldingGateway.class)
                        .get(30, TimeUnit.SECONDS);
        final NettyRpcUrl receiverUrl = NettyRpcUrl.parse(endpoint.getAddress());
        final Connection lost = sender.service.getTransport().connection(receiverUrl);
        assertThat(lost.isDialedByPeer()).isEqualTo(shared);

        try {
            gateway.hold();
            assertThat(endpoint.holding.await(30, TimeUnit.SECONDS)).isTrue();
            for (int call = 0; call < calls; call++) {
                gateway.record(String.valueOf(call));
            }
            // the calls have left the sender and wait at the receiver, whose thread is held
            waitUntilSent(lost);
            closeChannel(lost);
            CommonTestUtils.waitUtil(
                    lost::isClosed, Duration.ofSeconds(30), "The connection was not closed.");

            gateway.record(String.valueOf(calls));
            CommonTestUtils.waitUtil(
                    () -> {
                        final Connection replacement =
                                sender.service.getTransport().connection(receiverUrl);
                        return replacement != lost && replacement.isEstablished();
                    },
                    Duration.ofSeconds(30),
                    "The connection was not replaced.");
            waitUntilSent(sender.service.getTransport().connection(receiverUrl));
        } finally {
            endpoint.release.countDown();
        }

        CommonTestUtils.waitUtil(
                () -> endpoint.recorded.contains(String.valueOf(calls)),
                Duration.ofSeconds(30),
                "The call on the new connection did not arrive.");
        assertThat(endpoint.recorded)
                .containsExactlyElementsOf(
                        IntStream.rangeClosed(0, calls)
                                .mapToObj(String::valueOf)
                                .collect(Collectors.toList()));
    }

    @Test
    void unreadCallsAreDroppedIfThePeerReplacesASharedConnectionBeforeTheyAreRead()
            throws Exception {
        final Peer dialer = startPeer(true);
        final Peer sender = startPeer(true);
        // the calls of the sender then travel on a connection which the dialer dialed
        assertThat(dialer.connectTo(sender).echo("up").get(30, TimeUnit.SECONDS)).isEqualTo("up");
        final Connection shared = sender.connectionTo(dialer);
        assertThat(shared.isDialedByPeer()).isTrue();
        final String endpointName = dialer.service.lookup("echo").getWireName();

        // the dialer does not get to read its connection for now
        final Channel dialed = dialer.connectionTo(sender).channel();
        dialed.eventLoop()
                .submit(
                        () -> {
                            dialed.config().setAutoRead(false);
                        })
                .get(30, TimeUnit.SECONDS);
        for (int call = 0; call < 3; call++) {
            shared.send(new Frame(Frame.TELL, 0L, endpointName, recordInvocation(call)), null);
        }
        waitUntilSent(shared);
        closeChannel(shared);
        CommonTestUtils.waitUtil(
                shared::isClosed, Duration.ofSeconds(30), "The connection was not closed.");

        // the sender dials for its next call, which is at the dialer before the first three
        final Connection replacement =
                sender.service
                        .getTransport()
                        .connection(NettyRpcUrl.parse(dialer.endpoint.getAddress()));
        assertThat(replacement).isNotSameAs(shared);
        replacement.send(new Frame(Frame.TELL, 0L, endpointName, recordInvocation(3)), null);
        CommonTestUtils.waitUtil(
                replacement::isEstablished, Duration.ofSeconds(30), "The sender did not dial.");
        waitUntilSent(replacement);

        // the sender has given the shared connection up, so the dialer closes it when the call on
        // the new one arrives. What it had not read from it is dropped and cannot run afterwards
        CommonTestUtils.waitUtil(
                () -> !dialed.isOpen(),
                Duration.ofSeconds(30),
                "The dialer did not close the connection which the sender gave up.");
        CommonTestUtils.waitUtil(
                () -> dialer.endpoint.recorded.contains("3"),
                Duration.ofSeconds(30),
                "The call on the new connection did not arrive.");
        assertThat(dialer.endpoint.recorded).containsExactly("3");
    }

    private static byte[] recordInvocation(int call) throws Exception {
        return InstantiationUtil.serializeObject(
                new RemoteRpcInvocation(
                        EchoGateway.class.getSimpleName(),
                        "record",
                        new Class<?>[] {String.class},
                        new Object[] {String.valueOf(call)}));
    }

    private static void waitUntilSent(Connection connection) throws Exception {
        connection.drained().get(30, TimeUnit.SECONDS);
        CommonTestUtils.waitUtil(
                () -> connection.getOutboundBytes() == 0,
                Duration.ofSeconds(30),
                "The calls were not written.");
    }

    @ParameterizedTest(name = "sharing enabled: {0}")
    @ValueSource(booleans = {true, false})
    void callsArriveInOrderAgainAfterTheConnectionIsLostAtEitherEnd(boolean shared)
            throws Exception {
        final int calls = 3000;
        final Peer dialer = startPeer(shared);
        final Peer sender = startPeer(shared);
        // with sharing, the sender's calls travel on the connection of the dialer
        assertThat(dialer.connectTo(sender).echo("up").get(30, TimeUnit.SECONDS)).isEqualTo("up");
        final EchoGateway gateway = sender.connectTo(dialer);

        for (int call = 0; call < calls; call++) {
            gateway.record(String.valueOf(call));
            if (call == calls / 3) {
                // lost at the receiving end
                closeChannel(dialer.connectionTo(sender));
            } else if (call == 2 * calls / 3) {
                // lost at the sending end
                closeChannel(sender.connectionTo(dialer));
            }
        }

        // calls made while a connection breaks may be lost, later ones arrive again
        CommonTestUtils.waitUtil(
                () -> {
                    gateway.record(String.valueOf(Integer.MAX_VALUE));
                    return dialer.endpoint.recorded.contains(String.valueOf(Integer.MAX_VALUE));
                },
                Duration.ofSeconds(30),
                "Calls did not arrive any more after the connection was replaced.");
        final List<Integer> received =
                dialer.endpoint.recorded.stream()
                        .map(Integer::valueOf)
                        .filter(call -> call != Integer.MAX_VALUE)
                        .collect(Collectors.toList());
        assertThat(received).isNotEmpty().isSorted().doesNotHaveDuplicates();
        if (shared) {
            waitForOneConnection(dialer, sender);
        }
    }

    private static void closeChannel(Connection connection) {
        final Channel channel = connection.channel();
        if (channel != null) {
            channel.close();
        }
    }

    private static void waitForOneConnection(Peer first, Peer second) throws Exception {
        CommonTestUtils.waitUtil(
                () -> first.openConnections() == 1 && second.openConnections() == 1,
                Duration.ofSeconds(30),
                "The services did not end up with one connection.");
    }

    private Peer[] startPeersInOrderOfAddress() throws Exception {
        final Peer first = startPeer(true);
        final Peer second = startPeer(true);
        return first.hostPort.compareTo(second.hostPort) < 0
                ? new Peer[] {first, second}
                : new Peer[] {second, first};
    }

    private Peer startPeer(boolean shared) throws Exception {
        final Configuration configuration = new Configuration();
        configuration.set(NettyRpcConfiguration.SHARED_CONNECTIONS, shared);
        final NettyRpcService service = NettyRpcTestUtils.startRemoteService(configuration);
        services.add(service);
        return new Peer(service);
    }

    /** Gateway of {@link HoldingEndpoint}. */
    interface HoldingGateway extends RpcGateway {

        void hold();

        void record(String value);
    }

    /** Records its calls, and can be made to keep the thread that handles them. */
    static final class HoldingEndpoint extends RpcEndpoint implements HoldingGateway {

        final List<String> recorded = new CopyOnWriteArrayList<>();
        final CountDownLatch holding = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);

        HoldingEndpoint(RpcService service) {
            super(service, "holding");
        }

        @Override
        public void hold() {
            holding.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        @Override
        public void record(String value) {
            recorded.add(value);
        }
    }

    /** An RPC service with an endpoint. */
    private static final class Peer {

        private final NettyRpcService service;
        private final EchoEndpoint endpoint;
        private final String hostPort;
        private volatile boolean failLookups;

        private Peer(NettyRpcService service) {
            this.service = service;
            this.endpoint = new EchoEndpoint(service, "echo");
            this.endpoint.start();
            this.hostPort = service.getHostPort();
        }

        private CompletableFuture<EchoGateway> connectAsync(Peer other) {
            return service.connect(other.endpoint.getAddress(), EchoGateway.class);
        }

        private EchoGateway connectTo(Peer other) throws Exception {
            return connectAsync(other).get(30, TimeUnit.SECONDS);
        }

        /** The connection on which this service sends its calls to the other one. */
        private Connection connectionTo(Peer other) throws Exception {
            return service.getTransport()
                    .connection(NettyRpcUrl.parse(other.endpoint.getAddress()));
        }

        private int openConnections() {
            return service.getTransport().getOpenConnections();
        }

        /** Makes the lookups of host names wait for the latch, and then fail if asked to. */
        private void holdLookups(CountDownLatch release, CountDownLatch started) {
            service.getTransport()
                    .setHostResolver(
                            host -> {
                                if (started != null) {
                                    started.countDown();
                                }
                                try {
                                    release.await();
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                }
                                if (failLookups) {
                                    throw new UnknownHostException(host);
                                }
                                return InetAddress.getByName(host);
                            });
        }
    }
}
