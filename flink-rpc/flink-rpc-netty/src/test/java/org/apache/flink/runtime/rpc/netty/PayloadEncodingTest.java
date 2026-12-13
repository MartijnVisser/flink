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
import org.apache.flink.runtime.rpc.exceptions.RpcException;
import org.apache.flink.runtime.rpc.messages.RemoteRpcInvocation;
import org.apache.flink.runtime.rpc.netty.NettyRpcTestUtils.EchoEndpoint;
import org.apache.flink.runtime.rpc.netty.NettyRpcTestUtils.EchoGateway;
import org.apache.flink.testutils.logging.LoggerAuditingExtension;
import org.apache.flink.util.InstantiationUtil;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.slf4j.event.Level;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Tests the field of a frame that names the encoding of its payload. */
class PayloadEncodingTest {

    private static final byte UNKNOWN_ENCODING = 99;

    @RegisterExtension
    private final LoggerAuditingExtension transportLog =
            new LoggerAuditingExtension(Transport.class, Level.WARN);

    private NettyRpcService service;
    private EchoEndpoint endpoint;

    @BeforeEach
    void startService() throws Exception {
        service = NettyRpcTestUtils.startRemoteService();
        endpoint = new EchoEndpoint(service, "echo");
        endpoint.start();
    }

    @AfterEach
    void stopService() throws Exception {
        service.closeAsync().get(30, TimeUnit.SECONDS);
    }

    @Test
    void askWithUnknownEncodingFailsAndTheConnectionStaysUsable() throws Exception {
        try (RawPeer peer = RawPeer.dial(service.getPort())) {
            final String wireName = connect(peer);

            peer.send(Frame.ASK, UNKNOWN_ENCODING, 2L, wireName, new byte[] {1, 2, 3});
            final Frame failure = peer.receive();
            assertThat(failure.type).isEqualTo(Frame.FAILURE);
            assertThat(failure.id).isEqualTo(2L);
            assertThat(failure.encoding).isEqualTo(RawPeer.JAVA_SERIALIZATION);
            final Throwable cause =
                    InstantiationUtil.deserializeObject(
                            failure.payload, getClass().getClassLoader());
            assertThat(cause)
                    .isInstanceOf(RpcException.class)
                    .hasMessageContaining("unknown payload encoding 99");

            peer.send(Frame.ASK, 3L, wireName, invocation("echo", "still usable"));
            final Frame response = peer.receive();
            assertThat(response.type).isEqualTo(Frame.RESPONSE);
            assertThat(response.id).isEqualTo(3L);
            assertThat(response.encoding).isEqualTo(RawPeer.JAVA_SERIALIZATION);
            assertThat(
                            InstantiationUtil.<String>deserializeObject(
                                    response.payload, getClass().getClassLoader()))
                    .isEqualTo("still usable");
        }
    }

    @Test
    void oneWayCallWithUnknownEncodingIsLoggedAndTheConnectionStaysUsable() throws Exception {
        try (RawPeer peer = RawPeer.dial(service.getPort())) {
            final String wireName = connect(peer);

            peer.send(Frame.TELL, UNKNOWN_ENCODING, 0L, wireName, new byte[] {1, 2, 3});
            peer.send(Frame.TELL, 0L, wireName, invocation("record", "still usable"));

            CommonTestUtils.waitUtil(
                    () -> !endpoint.recorded.isEmpty(),
                    Duration.ofSeconds(30),
                    "The call after the unreadable one did not arrive.");
            assertThat(endpoint.recorded).containsExactly("still usable");
            assertThat(transportLog.getMessages())
                    .singleElement()
                    .asString()
                    .contains("one-way RPC sent to " + wireName)
                    .contains("unknown payload encoding 99");
        }
    }

    @Test
    void responseWithUnknownEncodingFailsTheCallAndTheConnectionStaysUsable() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            final CompletableFuture<Void> acceptorDone = new CompletableFuture<>();
            final Thread acceptor =
                    new Thread(
                            () -> {
                                try (RawPeer peer = RawPeer.accept(server)) {
                                    assertThat(peer.receive().type).isEqualTo(Frame.HELLO);
                                    peer.send(Frame.HELLO, 0L, "peer", RawPeer.versions(1, 1));
                                    final Frame connect = peer.receive();
                                    peer.send(
                                            Frame.CONNECT_OK,
                                            connect.id,
                                            "",
                                            "echo#1".getBytes(StandardCharsets.UTF_8));
                                    final Frame firstAsk = peer.receive();
                                    peer.send(
                                            Frame.RESPONSE,
                                            UNKNOWN_ENCODING,
                                            firstAsk.id,
                                            "",
                                            new byte[] {1, 2, 3});
                                    final Frame secondAsk = peer.receive();
                                    peer.send(
                                            Frame.RESPONSE,
                                            secondAsk.id,
                                            "",
                                            InstantiationUtil.serializeObject("still usable"));
                                    // the caller closes the connection when its service stops
                                    assertThat(peer.receive()).isNull();
                                    acceptorDone.complete(null);
                                } catch (Throwable t) {
                                    acceptorDone.completeExceptionally(t);
                                }
                            },
                            "peer");
            acceptor.setDaemon(true);
            acceptor.start();

            final NettyRpcService caller = NettyRpcTestUtils.startRemoteService();
            try {
                final EchoGateway gateway =
                        caller.connect(
                                        "flink-rpc://localhost:" + server.getLocalPort() + "/echo",
                                        EchoGateway.class)
                                .get(30, TimeUnit.SECONDS);

                assertThatThrownBy(() -> gateway.echo("first").get(30, TimeUnit.SECONDS))
                        .hasCauseInstanceOf(RpcException.class)
                        .hasMessageContaining("unknown payload encoding 99");
                assertThat(gateway.echo("second").get(30, TimeUnit.SECONDS))
                        .isEqualTo("still usable");
            } finally {
                caller.closeAsync().get(30, TimeUnit.SECONDS);
            }
            acceptorDone.get(30, TimeUnit.SECONDS);
        }
    }

    /** Performs the handshake and returns the name under which the endpoint takes calls. */
    private static String connect(RawPeer peer) throws Exception {
        peer.send(Frame.HELLO, 0L, "peer", RawPeer.versions(1, 1));
        assertThat(peer.receive().type).isEqualTo(Frame.HELLO);
        peer.send(
                Frame.CONNECT,
                1L,
                "echo",
                EchoGateway.class.getName().getBytes(StandardCharsets.UTF_8));
        final Frame connected = peer.receive();
        assertThat(connected.type).isEqualTo(Frame.CONNECT_OK);
        return new String(connected.payload, StandardCharsets.UTF_8);
    }

    private static byte[] invocation(String method, String argument) throws Exception {
        return InstantiationUtil.serializeObject(
                new RemoteRpcInvocation(
                        EchoGateway.class.getSimpleName(),
                        method,
                        new Class<?>[] {String.class},
                        new Object[] {argument}));
    }
}
