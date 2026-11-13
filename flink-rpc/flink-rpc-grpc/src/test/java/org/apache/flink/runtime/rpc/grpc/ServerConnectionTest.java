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
import org.apache.flink.runtime.rpc.RpcEndpoint;
import org.apache.flink.runtime.rpc.RpcGateway;
import org.apache.flink.runtime.rpc.RpcService;
import org.apache.flink.runtime.rpc.messages.RemoteRpcInvocation;
import org.apache.flink.util.InstantiationUtil;

import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.ServerCall;
import io.grpc.Status;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** Tests for {@link ServerConnection} against a stream which the test controls. */
class ServerConnectionTest {

    private static final long MAXIMUM_QUEUED_BYTES = 10_000L;

    /** What a connection requests when it is created. */
    private static final int INITIAL_REQUEST = 16;

    @Test
    void messagesAreNotRequestedWhileAnEndpointDoesNotTakeThem() throws Exception {
        final GRpcService service =
                (GRpcService)
                        new GRpcSystem().localServiceBuilder(new Configuration()).createAndStart();
        final HoldingEndpoint endpoint = new HoldingEndpoint(service);
        try {
            endpoint.start();
            final String wireName = service.handshake("holding", HoldingGateway.class.getName());
            final TestCall call = new TestCall();
            final ServerConnection connection =
                    new ServerConnection(service, call, MAXIMUM_QUEUED_BYTES);
            assertThat(call.requested.get()).isEqualTo(INITIAL_REQUEST);

            // the endpoint takes the first call and does not return from it
            connection.onMessage(call(wireName, 0));
            assertThat(endpoint.entered.await(10L, TimeUnit.SECONDS)).isTrue();
            // more than the limit: every call carries 1024 bytes
            for (int sequence = 1; sequence <= 40; sequence++) {
                connection.onMessage(call(wireName, sequence));
            }

            // 41 messages were delivered; at most the first 16 fit under the limit
            assertThat(call.requested.get()).isLessThanOrEqualTo(INITIAL_REQUEST + 16);

            endpoint.release.countDown();
            final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10L);
            while (call.requested.get() < INITIAL_REQUEST + 40 && System.nanoTime() < deadline) {
                Thread.sleep(10L);
            }

            assertThat(call.requested.get()).isEqualTo(INITIAL_REQUEST + 40);
            assertThat(endpoint.getSelfGateway(HoldingGateway.class).received().get())
                    .hasSize(41)
                    .isSorted();
        } finally {
            endpoint.release.countDown();
            service.closeAsync().get(10L, TimeUnit.SECONDS);
        }
    }

    private static Frame call(String wireName, int sequence) throws Exception {
        return new Frame(
                Frame.TELL,
                0L,
                wireName,
                InstantiationUtil.serializeObject(
                        new RemoteRpcInvocation(
                                HoldingGateway.class.getSimpleName(),
                                "hold",
                                new Class<?>[] {int.class, byte[].class},
                                new Object[] {sequence, new byte[1024]})));
    }

    /** Gateway of {@link HoldingEndpoint}. */
    public interface HoldingGateway extends RpcGateway {
        void hold(int sequence, byte[] payload);

        CompletableFuture<List<Integer>> received();
    }

    /** Does not return from a call until it is released. */
    private static final class HoldingEndpoint extends RpcEndpoint implements HoldingGateway {

        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
        private final List<Integer> received = new ArrayList<>();

        HoldingEndpoint(RpcService rpcService) {
            super(rpcService, "holding");
        }

        @Override
        public void hold(int sequence, byte[] payload) {
            received.add(sequence);
            entered.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        @Override
        public CompletableFuture<List<Integer>> received() {
            return CompletableFuture.completedFuture(new ArrayList<>(received));
        }
    }

    /** The stream of the connection: counts the messages which are requested. */
    private static final class TestCall extends ServerCall<Frame, Frame> {

        private final AtomicInteger requested = new AtomicInteger();

        @Override
        public void request(int numMessages) {
            requested.addAndGet(numMessages);
        }

        @Override
        public void sendHeaders(Metadata headers) {}

        @Override
        public void sendMessage(Frame message) {}

        @Override
        public void close(Status status, Metadata trailers) {}

        @Override
        public boolean isCancelled() {
            return false;
        }

        @Override
        public MethodDescriptor<Frame, Frame> getMethodDescriptor() {
            return GRpcServerSpec.METHOD;
        }
    }
}
