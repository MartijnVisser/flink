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
import org.apache.flink.runtime.rpc.messages.RemoteRpcInvocation;
import org.apache.flink.runtime.rpc.netty.NettyRpcTestUtils.EchoEndpoint;
import org.apache.flink.runtime.rpc.netty.NettyRpcTestUtils.EchoGateway;
import org.apache.flink.util.InstantiationUtil;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Tests a service whose peer dials while the connection on which that peer sent its calls before is
 * still open. A peer does that after a break which only its own end of the connection saw.
 */
class ReplacedConnectionTest {

    private static final String PEER = "peer";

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
    void callsOfTheNewConnectionArriveAndTheEarlierConnectionIsClosed() throws Exception {
        try (RawPeer earlier = RawPeer.dial(service.getPort())) {
            final String wireName = connect(earlier);
            earlier.send(Frame.TELL, 0L, wireName, invocation("record", "earlier"));
            waitUntilRecorded("earlier");

            try (RawPeer replacement = RawPeer.dial(service.getPort())) {
                assertThat(connect(replacement)).isEqualTo(wireName);
                replacement.send(Frame.TELL, 0L, wireName, invocation("record", "replacement"));
                waitUntilRecorded("replacement");

                assertThat(endpoint.recorded).containsExactly("earlier", "replacement");
                assertThat(earlier.receive()).isNull();
            }
        }
    }

    @Test
    void callsOfTheEarlierConnectionDoNotRunAfterThoseOfTheNewOne() throws Exception {
        final int calls = 200;
        try (RawPeer earlier = RawPeer.dial(service.getPort())) {
            final String wireName = connect(earlier);
            for (int call = 0; call < calls; call++) {
                earlier.send(Frame.TELL, 0L, wireName, invocation("record", String.valueOf(call)));
            }

            try (RawPeer replacement = RawPeer.dial(service.getPort())) {
                connect(replacement);
                replacement.send(Frame.TELL, 0L, wireName, invocation("record", "replacement"));
                // the answer shows that the endpoint has run the call before it
                replacement.send(Frame.ASK, 2L, wireName, invocation("echo", "done"));
                assertThat(replacement.receive().type).isEqualTo(Frame.RESPONSE);
            }
        }

        // the service drops what it had not read from the earlier connection, and the rest ran
        // first
        final List<String> recorded = new ArrayList<>(endpoint.recorded);
        final int fromEarlier = recorded.size() - 1;
        assertThat(recorded.get(fromEarlier)).isEqualTo("replacement");
        assertThat(recorded.subList(0, fromEarlier))
                .containsExactlyElementsOf(
                        IntStream.range(0, fromEarlier)
                                .mapToObj(String::valueOf)
                                .collect(Collectors.toList()));
    }

    @Test
    void callsOfThisSideMoveToTheNewConnectionOfAPeerThatSharesItsConnections() throws Exception {
        // nothing is dialed at this address: the service sends its calls on the peer's connection
        final String peerAddress = "localhost:1";
        try (RawPeer earlier = RawPeer.dial(service.getPort())) {
            assertThat(offerToShare(earlier, peerAddress)).isEqualTo(Frame.HELLO_SHARED);

            try (RawPeer replacement = RawPeer.dial(service.getPort())) {
                assertThat(offerToShare(replacement, peerAddress)).isEqualTo(Frame.HELLO_SHARED);
                assertThat(earlier.receive()).isNull();

                service.getTransport()
                        .connection(
                                NettyRpcUrl.parse(NettyRpcUrl.PREFIX + peerAddress + "/endpoint"))
                        .send(new Frame(Frame.TELL, 0L, "endpoint", new byte[0]), null);
                final Frame call = replacement.receive();
                assertThat(call.type).isEqualTo(Frame.TELL);
                assertThat(call.name).isEqualTo("endpoint");
            }
        }
    }

    @Test
    void peerThatLostAConnectionOfThisSideReplacesItWithItsOwn() throws Exception {
        try (ServerSocket peer = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            final String peerAddress = "localhost:" + peer.getLocalPort();
            final NettyRpcUrl peerUrl =
                    NettyRpcUrl.parse(NettyRpcUrl.PREFIX + peerAddress + "/endpoint");
            // a dial that fails must not leave the test waiting in accept
            peer.setSoTimeout(30_000);
            final Connection ownDial = service.getTransport().connection(peerUrl);
            try (RawPeer dialedByService = RawPeer.accept(peer)) {
                assertThat(dialedByService.receive().type).isEqualTo(Frame.HELLO);
                dialedByService.send(Frame.HELLO, 0L, PEER, answer(Frame.HELLO_SHARED));
                final String wireName = requestEndpoint(dialedByService);
                dialedByService.send(Frame.TELL, 0L, wireName, invocation("record", "earlier"));
                waitUntilRecorded("earlier");

                // the peer dials as it does once it has lost the connection of the service; the
                // service has not seen that and keeps its connection
                try (RawPeer replacement = RawPeer.dial(service.getPort())) {
                    assertThat(offerToShare(replacement, peerAddress)).isEqualTo(Frame.HELLO_GO);
                    // a dial alone does not show that the peer has given the connection up
                    assertThat(service.getTransport().connection(peerUrl)).isSameAs(ownDial);
                    replacement.send(Frame.TELL, 0L, wireName, invocation("record", "replacement"));
                    waitUntilRecorded("replacement");

                    assertThat(endpoint.recorded).containsExactly("earlier", "replacement");
                    assertThat(dialedByService.receive()).isNull();
                    service.getTransport()
                            .connection(peerUrl)
                            .send(new Frame(Frame.TELL, 0L, "endpoint", new byte[0]), null);
                    assertThat(replacement.receive().type).isEqualTo(Frame.TELL);
                }
            }
        }
    }

    private static byte[] answer(byte afterVersions) {
        final byte[] versions = RawPeer.versions(1, 1);
        final byte[] payload = Arrays.copyOf(versions, versions.length + 1);
        payload[versions.length] = afterVersions;
        return payload;
    }

    /** Says HELLO as a service that accepts connections at the given address and shares them. */
    private static byte offerToShare(RawPeer peer, String address) throws Exception {
        final byte[] versions = RawPeer.versions(1, 1);
        final byte[] addressBytes = address.getBytes(StandardCharsets.UTF_8);
        final byte[] payload = Arrays.copyOf(versions, versions.length + addressBytes.length);
        System.arraycopy(addressBytes, 0, payload, versions.length, addressBytes.length);
        peer.send(Frame.HELLO, 0L, PEER, payload);
        final Frame answer = peer.receive();
        assertThat(answer.type).isEqualTo(Frame.HELLO);
        return answer.payload[ProtocolVersions.BYTES];
    }

    private void waitUntilRecorded(String value) throws Exception {
        CommonTestUtils.waitUtil(
                () -> endpoint.recorded.contains(value),
                Duration.ofSeconds(30),
                "The call did not arrive: " + value);
    }

    /** Performs the handshake and returns the name under which the endpoint takes calls. */
    private static String connect(RawPeer peer) throws Exception {
        peer.send(Frame.HELLO, 0L, PEER, RawPeer.versions(1, 1));
        assertThat(peer.receive().type).isEqualTo(Frame.HELLO);
        return requestEndpoint(peer);
    }

    /** Returns the name under which the endpoint takes calls. */
    private static String requestEndpoint(RawPeer peer) throws Exception {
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
