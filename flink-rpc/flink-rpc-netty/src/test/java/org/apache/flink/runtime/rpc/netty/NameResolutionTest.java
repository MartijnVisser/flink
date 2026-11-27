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
import org.apache.flink.runtime.rpc.RpcSystem;
import org.apache.flink.runtime.rpc.exceptions.RpcConnectionException;
import org.apache.flink.runtime.rpc.netty.NettyRpcTestUtils.EchoEndpoint;
import org.apache.flink.runtime.rpc.netty.NettyRpcTestUtils.EchoGateway;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Tests that the lookup of a host name does not hold up the connections to other peers. */
class NameResolutionTest {

    private static final String SLOW_HOST = "slow-lookup.invalid";

    private final List<NettyRpcService> services = new ArrayList<>();

    @AfterEach
    void stopServices() throws Exception {
        for (NettyRpcService service : services) {
            service.closeAsync().get(30, TimeUnit.SECONDS);
        }
    }

    @Test
    void slowLookupDoesNotDelayOtherConnections() throws Exception {
        final NettyRpcService caller = startService();
        // as many established connections as there are I/O threads, so that every I/O thread
        // serves one of them
        final EchoGateway first = connect(caller, startPeer());
        final EchoGateway second = connect(caller, startPeer());
        final String newPeer = startPeer();

        final CountDownLatch lookupStarted = new CountDownLatch(1);
        final CountDownLatch finishLookup = new CountDownLatch(1);
        caller.getTransport()
                .setHostResolver(
                        host -> {
                            if (!host.equals(SLOW_HOST)) {
                                return InetAddress.getByName(host);
                            }
                            lookupStarted.countDown();
                            try {
                                finishLookup.await();
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                            }
                            throw new UnknownHostException(host);
                        });
        final CompletableFuture<EchoGateway> slow =
                caller.connect("flink-rpc://" + SLOW_HOST + ":6123/echo", EchoGateway.class);
        assertThat(lookupStarted.await(30, TimeUnit.SECONDS)).isTrue();

        try {
            assertThat(first.echo("first").get(5, TimeUnit.SECONDS)).isEqualTo("first");
            assertThat(second.echo("second").get(5, TimeUnit.SECONDS)).isEqualTo("second");
            assertThat(connect(caller, newPeer).echo("new").get(5, TimeUnit.SECONDS))
                    .isEqualTo("new");
            assertThat(slow).isNotDone();
        } finally {
            finishLookup.countDown();
        }

        assertThatThrownBy(() -> slow.get(30, TimeUnit.SECONDS))
                .hasCauseInstanceOf(RpcConnectionException.class)
                .hasRootCauseInstanceOf(UnknownHostException.class);
    }

    @Test
    void slowLookupDoesNotHoldTheThreadOfTheEndpoints() throws Exception {
        // one thread for the endpoints of the caller and for the calls it makes: a lookup on that
        // thread would stop both
        final NettyRpcService caller =
                (NettyRpcService)
                        new NettyRpcSystem()
                                .remoteServiceBuilder(new Configuration(), "localhost", "0")
                                .withBindAddress("localhost")
                                .withExecutorConfiguration(
                                        new RpcSystem.FixedThreadPoolExecutorConfiguration(
                                                1, 1, Thread.NORM_PRIORITY))
                                .createAndStart();
        services.add(caller);
        final EchoGateway established = connect(caller, startPeer());
        final CountDownLatch finishLookups = new CountDownLatch(1);
        final List<String> lookupThreads = holdSlowLookups(caller, finishLookups);

        final CompletableFuture<EchoGateway> slow =
                caller.connect(slowAddress(0), EchoGateway.class);
        waitForLookups(lookupThreads, 1);

        try {
            assertThat(established.echo("served").get(5, TimeUnit.SECONDS)).isEqualTo("served");
            assertThat(lookupThreads)
                    .allMatch(thread -> thread.startsWith("flink-rpc-resolver-thread-"));
            assertThat(slow).isNotDone();
        } finally {
            finishLookups.countDown();
        }

        assertThatThrownBy(() -> slow.get(30, TimeUnit.SECONDS))
                .hasRootCauseInstanceOf(UnknownHostException.class);
    }

    @Test
    void lookupsInFlightDoNotDelayAPeerThatNeedsNoLookup() throws Exception {
        final NettyRpcService caller = startService();
        final String peer = startPeer();
        final CountDownLatch finishLookups = new CountDownLatch(1);
        final List<String> lookupThreads = holdSlowLookups(caller, finishLookups);

        // more lookups than there are threads for them
        final List<CompletableFuture<EchoGateway>> slow = new ArrayList<>();
        for (int host = 0; host < NettyRpcService.RESOLVER_THREADS + 2; host++) {
            slow.add(caller.connect(slowAddress(host), EchoGateway.class));
        }
        waitForLookups(lookupThreads, NettyRpcService.RESOLVER_THREADS);

        try {
            // an address instead of a host name
            final String peerByAddress = peer.replace("//localhost:", "//127.0.0.1:");
            assertThat(connect(caller, peerByAddress).echo("no lookup").get(5, TimeUnit.SECONDS))
                    .isEqualTo("no lookup");
            assertThat(slow).noneMatch(CompletableFuture::isDone);
        } finally {
            finishLookups.countDown();
        }

        for (CompletableFuture<EchoGateway> attempt : slow) {
            assertThatThrownBy(() -> attempt.get(30, TimeUnit.SECONDS))
                    .hasRootCauseInstanceOf(UnknownHostException.class);
        }
    }

    /**
     * Makes the lookups of the hosts of {@link #slowAddress} wait for the latch and then fail.
     *
     * @return the names of the threads that look up, added as each lookup starts
     */
    private static List<String> holdSlowLookups(NettyRpcService service, CountDownLatch finish) {
        final List<String> lookupThreads = new CopyOnWriteArrayList<>();
        service.getTransport()
                .setHostResolver(
                        host -> {
                            if (!host.endsWith(".invalid")) {
                                return InetAddress.getByName(host);
                            }
                            lookupThreads.add(Thread.currentThread().getName());
                            try {
                                finish.await();
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                            }
                            throw new UnknownHostException(host);
                        });
        return lookupThreads;
    }

    private static void waitForLookups(List<String> lookupThreads, int count) throws Exception {
        CommonTestUtils.waitUtil(
                () -> lookupThreads.size() >= count,
                Duration.ofSeconds(30),
                "The lookups did not start.");
    }

    private static String slowAddress(int host) {
        return "flink-rpc://slow-" + host + ".invalid:6123/echo";
    }

    private NettyRpcService startService() throws Exception {
        final NettyRpcService service = NettyRpcTestUtils.startRemoteService();
        services.add(service);
        return service;
    }

    /** Starts a service with an endpoint and returns the address of the endpoint. */
    private String startPeer() throws Exception {
        final EchoEndpoint endpoint = new EchoEndpoint(startService(), "echo");
        endpoint.start();
        return endpoint.getAddress();
    }

    private static EchoGateway connect(NettyRpcService caller, String address) throws Exception {
        return caller.connect(address, EchoGateway.class).get(5, TimeUnit.SECONDS);
    }
}
