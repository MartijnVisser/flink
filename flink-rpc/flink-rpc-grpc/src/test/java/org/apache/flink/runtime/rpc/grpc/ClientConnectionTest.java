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
import org.apache.flink.runtime.rpc.exceptions.RpcRuntimeException;
import org.apache.flink.util.InstantiationUtil;

import io.grpc.CallOptions;
import io.grpc.ClientCall;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Tests for {@link ClientConnection} against a stream which the test controls. */
class ClientConnectionTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(10L);
    private static final long MAXIMUM_WAITING_BYTES = 10_000L;

    private GRpcService service;
    private TestCall call;
    private ClientConnection connection;

    @BeforeEach
    void setUp() throws Exception {
        service =
                (GRpcService)
                        new GRpcSystem().localServiceBuilder(new Configuration()).createAndStart();
        call = new TestCall();
        connection = new ClientConnection(service, "remote:1", new TestChannel(call), 1L << 20);
    }

    @AfterEach
    void tearDown() throws Exception {
        service.closeAsync().get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
    }

    @Test
    void queuesOfEndpointsAreDroppedOnceTheirCallsAreSent() throws Exception {
        for (int endpoint = 0; endpoint < 20; endpoint++) {
            for (int message = 0; message < 5; message++) {
                connection.tell("endpoint-" + endpoint, message);
            }
        }

        waitUntil(() -> call.numberOfSent() == 100 && connection.getNumberOfSenders() == 0);

        // the calls to one endpoint were sent in the order they were made
        for (int endpoint = 0; endpoint < 20; endpoint++) {
            assertThat(call.sentTo("endpoint-" + endpoint)).containsExactly(0, 1, 2, 3, 4);
        }
    }

    @Test
    void messagesWaitUntilTheStreamIsReady() throws Exception {
        call.ready = false;
        for (int message = 0; message < 3; message++) {
            connection.tell("endpoint", message);
        }
        waitUntil(() -> connection.getNumberOfSenders() == 0);

        assertThat(call.numberOfSent()).isZero();
        assertThat(connection.getWaitingBytes()).isPositive();

        call.ready = true;
        connection.onReady();

        assertThat(call.sentTo("endpoint")).containsExactly(0, 1, 2);
        assertThat(connection.getWaitingBytes()).isZero();
    }

    @Test
    void callsFailWhileTooMuchIsWaitingToBeSent() throws Exception {
        connection =
                new ClientConnection(
                        service, "remote:1", new TestChannel(call), MAXIMUM_WAITING_BYTES);
        call.ready = false;
        int accepted = 0;
        while (connection.getWaitingBytes() <= MAXIMUM_WAITING_BYTES) {
            connection.tell("endpoint", new byte[1024]);
            accepted++;
            // the size of a message is only known once it is serialized
            waitUntil(() -> connection.getNumberOfSenders() == 0);
        }

        assertThatThrownBy(() -> connection.tell("endpoint", new byte[1024]))
                .isInstanceOf(RpcRuntimeException.class)
                .hasMessageContaining("waiting to be sent to remote:1");
        final CompletableFuture<Object> response =
                connection.ask(Frame.ASK, "endpoint", new byte[1024]);
        assertThat(response)
                .failsWithin(TIMEOUT)
                .withThrowableOfType(ExecutionException.class)
                .withCauseInstanceOf(RpcRuntimeException.class);
        assertThat(call.numberOfSent()).isZero();

        call.ready = true;
        connection.onReady();

        assertThat(call.numberOfSent()).isEqualTo(accepted);
        assertThat(connection.getWaitingBytes()).isZero();
        connection.tell("endpoint", new byte[1024]);
        final int expected = accepted + 1;
        waitUntil(() -> call.numberOfSent() == expected);
    }

    private static void waitUntil(BooleanSupplier condition) throws InterruptedException {
        final long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(10L);
        }
        assertThat(condition.getAsBoolean()).isTrue();
    }

    /** The stream of the connection: records what is sent. */
    private static final class TestCall extends ClientCall<Frame, Frame> {

        private final List<Frame> sent = new ArrayList<>();
        private volatile boolean ready = true;

        @Override
        public boolean isReady() {
            return ready;
        }

        synchronized int numberOfSent() {
            return sent.size();
        }

        synchronized List<Object> sentTo(String target) throws Exception {
            final List<Object> messages = new ArrayList<>();
            for (Frame frame : sent) {
                if (frame.target.equals(target)) {
                    messages.add(
                            InstantiationUtil.deserializeObject(
                                    frame.payload, getClass().getClassLoader()));
                }
            }
            return messages;
        }

        @Override
        public void start(Listener<Frame> listener, Metadata headers) {}

        @Override
        public void request(int numMessages) {}

        @Override
        public void cancel(String message, Throwable cause) {}

        @Override
        public void halfClose() {}

        @Override
        public synchronized void sendMessage(Frame frame) {
            sent.add(frame);
        }
    }

    private static final class TestChannel extends ManagedChannel {

        private final TestCall call;

        TestChannel(TestCall call) {
            this.call = call;
        }

        @Override
        @SuppressWarnings("unchecked")
        public <ReqT, RespT> ClientCall<ReqT, RespT> newCall(
                MethodDescriptor<ReqT, RespT> method, CallOptions options) {
            return (ClientCall<ReqT, RespT>) call;
        }

        @Override
        public String authority() {
            return "remote:1";
        }

        @Override
        public ManagedChannel shutdown() {
            return this;
        }

        @Override
        public ManagedChannel shutdownNow() {
            return this;
        }

        @Override
        public boolean isShutdown() {
            return true;
        }

        @Override
        public boolean isTerminated() {
            return true;
        }

        @Override
        public boolean awaitTermination(long timeout, TimeUnit unit) {
            return true;
        }
    }
}
