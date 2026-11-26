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
import org.apache.flink.runtime.rpc.netty.NettyRpcTestUtils.EchoEndpoint;
import org.apache.flink.runtime.rpc.netty.NettyRpcTestUtils.EchoGateway;
import org.apache.flink.testutils.logging.LoggerAuditingExtension;

import org.apache.logging.log4j.core.LogEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.slf4j.event.Level;

import java.net.ServerSocket;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/** Tests that a lost connection is reported once, with the peer and the cause. */
class ConnectionLossLogTest {

    private static final int ATTEMPTS = 20;

    @RegisterExtension
    private final LoggerAuditingExtension lossLog =
            new LoggerAuditingExtension(ConnectionLossLog.class, Level.WARN);

    private NettyRpcService service;

    @BeforeEach
    void startService() throws Exception {
        service = NettyRpcTestUtils.startRemoteService();
    }

    @AfterEach
    void stopService() throws Exception {
        service.closeAsync().get(30, TimeUnit.SECONDS);
    }

    @Test
    void lostConnectionIsReportedOnceAlthoughThePeerIsDialedAgainByEveryCall() throws Exception {
        final NettyRpcService peer = NettyRpcTestUtils.startRemoteService();
        final String peerHostPort = "localhost:" + peer.getPort();
        final EchoGateway gateway;
        try {
            new EchoEndpoint(peer, "echo").start();
            gateway =
                    service.connect("flink-rpc://" + peerHostPort + "/echo", EchoGateway.class)
                            .get(30, TimeUnit.SECONDS);
            assertThat(gateway.echo("up").get(30, TimeUnit.SECONDS)).isEqualTo("up");
        } finally {
            peer.closeAsync().get(30, TimeUnit.SECONDS);
        }
        waitForReports(1);

        callAndExpectFailures(gateway);

        final LogEvent report = singleReport();
        assertThat(report.getMessage().getFormattedMessage())
                .startsWith("Lost the RPC connection to " + peerHostPort + ": ");
        assertThat(report.getThrown()).isNull();
    }

    @Test
    void peerThatCannotBeReachedIsReportedOnce() throws Exception {
        final int unusedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            unusedPort = socket.getLocalPort();
        }
        final String address = "flink-rpc://localhost:" + unusedPort + "/echo";

        final List<CompletableFuture<EchoGateway>> attempts = new ArrayList<>();
        for (int i = 0; i < ATTEMPTS; i++) {
            final CompletableFuture<EchoGateway> attempt =
                    service.connect(address, EchoGateway.class);
            attempts.add(attempt);
            // one after the other, so that every attempt dials
            attempt.handle((gateway, failure) -> null).get(30, TimeUnit.SECONDS);
        }

        assertThat(attempts).allMatch(CompletableFuture::isCompletedExceptionally);
        final LogEvent report = singleReport();
        assertThat(report.getMessage().getFormattedMessage())
                .startsWith("Could not connect to the RPC service at localhost:" + unusedPort)
                .contains("Connection refused");
        assertThat(report.getThrown()).isNull();
    }

    @Test
    void connectionLostByTheAcceptingSideIsReportedButAPortProbeIsNot() throws Exception {
        // connects and leaves, as a liveness probe does
        RawPeer.dial(service.getPort()).close();

        for (int i = 0; i < 2; i++) {
            try (RawPeer peer = RawPeer.dial(service.getPort())) {
                peer.send(Frame.HELLO, 0L, "peer-" + i, RawPeer.versions(1, 1));
                assertThat(peer.receive().type).isEqualTo(Frame.HELLO);
            }
        }
        waitForReports(2);

        assertThat(lossLog.getMessages())
                .hasSize(2)
                .allMatch(message -> message.startsWith("Lost the RPC connection from /127.0.0.1:"))
                .allMatch(message -> message.endsWith("the peer closed the connection"));
        assertThat(lossLog.getEvents()).allMatch(event -> event.getThrown() == null);
    }

    @Test
    void perPeerOneLossIsReportedPerInterval() {
        final AtomicLong clock = new AtomicLong(42L);
        final ConnectionLossLog log = new ConnectionLossLog(clock::get);

        assertThat(log.leftOutIfDue("a")).isZero();
        assertThat(log.leftOutIfDue("a")).isEqualTo(-1L);
        clock.addAndGet(ConnectionLossLog.INTERVAL_NANOS - 1);
        assertThat(log.leftOutIfDue("a")).isEqualTo(-1L);
        // another peer has its own limit
        assertThat(log.leftOutIfDue("b")).isZero();

        clock.addAndGet(1);
        assertThat(log.leftOutIfDue("a")).isEqualTo(2L);
        assertThat(log.leftOutIfDue("a")).isEqualTo(-1L);

        // a peer that has been quiet is forgotten and reported at once
        clock.addAndGet(10 * ConnectionLossLog.INTERVAL_NANOS);
        assertThat(log.leftOutIfDue("b")).isZero();
        assertThat(log.leftOutIfDue("a")).isZero();
    }

    private void callAndExpectFailures(EchoGateway gateway) throws Exception {
        for (int i = 0; i < ATTEMPTS; i++) {
            final CompletableFuture<String> call = gateway.echo("down");
            // one after the other, so that every call dials
            call.handle((value, failure) -> null).get(30, TimeUnit.SECONDS);
            assertThat(call).isCompletedExceptionally();
        }
    }

    private void waitForReports(int count) throws Exception {
        CommonTestUtils.waitUtil(
                () -> lossLog.getEvents().size() >= count,
                Duration.ofSeconds(30),
                "Expected " + count + " reports of lost connections.");
    }

    private LogEvent singleReport() {
        final List<LogEvent> reports = lossLog.getEvents();
        assertThat(reports).hasSize(1);
        assertThat(reports.get(0).getLevel().name()).isEqualTo("WARN");
        return reports.get(0);
    }
}
