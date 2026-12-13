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

import org.apache.flink.runtime.rpc.exceptions.HandshakeException;
import org.apache.flink.runtime.rpc.netty.NettyRpcTestUtils.EchoEndpoint;
import org.apache.flink.runtime.rpc.netty.NettyRpcTestUtils.EchoGateway;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Tests the negotiation of the protocol version when a connection is established. */
class HandshakeTest {

    private NettyRpcService service;

    @BeforeEach
    void startService() throws Exception {
        service = NettyRpcTestUtils.startRemoteService();
        new EchoEndpoint(service, "echo").start();
    }

    @AfterEach
    void stopService() throws Exception {
        service.closeAsync().get(30, TimeUnit.SECONDS);
    }

    @Test
    void dialerWithNewerVersionsIsServedWithTheHighestCommonVersion() throws Exception {
        try (RawPeer peer = RawPeer.dial(service.getPort())) {
            peer.send(Frame.HELLO, 0L, "newer-peer", RawPeer.versions(1, 5));

            final Frame hello = peer.receive();
            assertThat(hello.type).isEqualTo(Frame.HELLO);
            assertThat(hello.payload).startsWith(RawPeer.versions(1, 1));

            peer.send(
                    Frame.CONNECT,
                    1L,
                    "echo",
                    EchoGateway.class.getName().getBytes(StandardCharsets.UTF_8));
            final Frame connected = peer.receive();
            assertThat(connected.type).isEqualTo(Frame.CONNECT_OK);
            assertThat(connected.id).isEqualTo(1L);
        }
    }

    @Test
    void dialerWithoutCommonVersionLearnsTheRangeAndIsDisconnected() throws Exception {
        try (RawPeer peer = RawPeer.dial(service.getPort())) {
            peer.send(Frame.HELLO, 0L, "future-peer", RawPeer.versions(2, 3));

            final Frame hello = peer.receive();
            assertThat(hello.type).isEqualTo(Frame.HELLO);
            assertThat(hello.payload).startsWith(RawPeer.versions(1, 1));
            assertThat(peer.receive()).isNull();
        }
    }

    @Test
    void connectionWithoutAnnouncementIsClosed() throws Exception {
        try (RawPeer peer = RawPeer.dial(service.getPort())) {
            peer.send(
                    Frame.CONNECT,
                    1L,
                    "echo",
                    EchoGateway.class.getName().getBytes(StandardCharsets.UTF_8));

            assertThat(peer.receive()).isNull();
        }
    }

    @Test
    void connectFailsNamingBothRangesIfTheAcceptorHasNoCommonVersion() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            final CompletableFuture<Frame> receivedHello = new CompletableFuture<>();
            final CompletableFuture<Void> testDone = new CompletableFuture<>();
            final Thread acceptor =
                    new Thread(
                            () -> {
                                try (RawPeer peer = RawPeer.accept(server)) {
                                    receivedHello.complete(peer.receive());
                                    peer.send(
                                            Frame.HELLO, 0L, "future-peer", RawPeer.versions(2, 3));
                                    testDone.get(30, TimeUnit.SECONDS);
                                } catch (Throwable t) {
                                    receivedHello.completeExceptionally(t);
                                }
                            },
                            "future-peer");
            acceptor.setDaemon(true);
            acceptor.start();

            final CompletableFuture<EchoGateway> gateway =
                    service.connect(
                            "flink-rpc://localhost:" + server.getLocalPort() + "/echo",
                            EchoGateway.class);

            assertThatThrownBy(() -> gateway.get(30, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(HandshakeException.class)
                    .hasMessageContaining("this side speaks versions 1 to 1")
                    .hasMessageContaining("speaks versions 2 to 3");
            assertThat(receivedHello.get(30, TimeUnit.SECONDS).payload)
                    .startsWith(RawPeer.versions(1, 1));
            testDone.complete(null);
        }
    }
}
