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

import org.apache.flink.core.testutils.CommonTestUtils;
import org.apache.flink.runtime.rpc.exceptions.HandshakeException;
import org.apache.flink.runtime.rpc.netty.NettyRpcTestUtils.EchoGateway;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Tests that a dial does not wait for the answer to its handshake without a bound. */
class HandshakeTimeoutTest {

    private NettyRpcService service;

    @BeforeEach
    void startService() throws Exception {
        service = NettyRpcTestUtils.startRemoteService();
        service.getTransport().setHandshakeTimeoutMillis(300L);
    }

    @AfterEach
    void stopService() throws Exception {
        service.closeAsync().get(30, TimeUnit.SECONDS);
    }

    /**
     * A peer that reads the announcement and says nothing is what an RPC service with the wire
     * format before the versioned handshake does: it never answered a HELLO.
     */
    @ParameterizedTest(name = "the peer reads the announcement: {0}")
    @ValueSource(booleans = {true, false})
    void dialGivesUpOnAPeerThatAcceptsAndStaysSilent(boolean peerReads) throws Exception {
        final AtomicInteger accepted = new AtomicInteger();
        try (ServerSocket server = new ServerSocket(0, 2, InetAddress.getLoopbackAddress())) {
            final Thread silentPeer =
                    new Thread(
                            () -> {
                                final List<RawPeer> peers = new ArrayList<>();
                                try {
                                    while (true) {
                                        final RawPeer peer = RawPeer.accept(server);
                                        peers.add(peer);
                                        accepted.incrementAndGet();
                                        if (peerReads) {
                                            peer.receive();
                                        }
                                    }
                                } catch (IOException e) {
                                    // the test is over and has closed the server socket
                                } finally {
                                    for (RawPeer peer : peers) {
                                        try {
                                            peer.close();
                                        } catch (IOException e) {
                                            // nothing to do about it
                                        }
                                    }
                                }
                            },
                            "silent-peer");
            silentPeer.setDaemon(true);
            silentPeer.start();
            final String address = "flink-rpc://localhost:" + server.getLocalPort() + "/echo";
            final NettyRpcUrl url = NettyRpcUrl.parse(address);
            final Transport transport = service.getTransport();

            // a one-way call and an attempt to connect a gateway wait for the answer
            final Connection silent = transport.connection(url);
            silent.send(new Frame(Frame.TELL, 0L, "echo#0", new byte[100]), null);
            final CompletableFuture<EchoGateway> gateway =
                    service.connect(address, EchoGateway.class);

            assertThatThrownBy(() -> gateway.get(30, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(HandshakeException.class)
                    .hasMessageContaining("did not answer the handshake");
            // what waited has been let go of
            assertThat(silent.isClosed()).isTrue();
            assertThat(silent.getOutboundBytes()).isZero();
            CommonTestUtils.waitUtil(
                    () -> silent.getPendingRequests() == 0,
                    Duration.ofSeconds(30),
                    "The failed attempt is still kept.");

            // and the next call dials again
            assertThat(transport.connection(url)).isNotSameAs(silent);
            CommonTestUtils.waitUtil(
                    () -> accepted.get() >= 2,
                    Duration.ofSeconds(30),
                    "The peer was not dialed again.");
        }
    }
}
