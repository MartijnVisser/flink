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
import org.apache.flink.runtime.rpc.RpcService;

import io.grpc.CallOptions;
import io.grpc.ClientCall;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Status;
import io.grpc.netty.NettyChannelBuilder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.annotation.Nullable;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** Tests that a service refuses streams which do not speak its version of the protocol. */
class GRpcProtocolVersionTest {

    private RpcService service;
    private ManagedChannel channel;

    /** Completes when the service answers the stream which was opened last. */
    private CompletableFuture<Void> accepted;

    @BeforeEach
    void setUp() throws Exception {
        service =
                new GRpcSystem()
                        .remoteServiceBuilder(new Configuration(), "localhost", "0")
                        .createAndStart();
        channel =
                NettyChannelBuilder.forAddress("localhost", service.getPort())
                        .usePlaintext()
                        .build();
    }

    @AfterEach
    void tearDown() throws Exception {
        channel.shutdownNow();
        service.closeAsync().get(10L, TimeUnit.SECONDS);
    }

    @Test
    void streamOfAnotherVersionIsRefused() throws Exception {
        final Status status = open("0").get(10L, TimeUnit.SECONDS);

        assertThat(status.getCode()).isEqualTo(Status.Code.FAILED_PRECONDITION);
        assertThat(status.getDescription()).contains("version 1").contains("version 0");
    }

    @Test
    void streamWithoutVersionIsRefused() throws Exception {
        assertThat(open(null).get(10L, TimeUnit.SECONDS).getCode())
                .isEqualTo(Status.Code.FAILED_PRECONDITION);
    }

    @Test
    void streamOfTheSameVersionIsAccepted() {
        final CompletableFuture<Status> closed = open(GRpcServerSpec.VERSION);

        assertThat(accepted).succeedsWithin(Duration.ofSeconds(10L));
        assertThat(closed).isNotDone();
    }

    /** Opens a stream; the future completes with the status the stream ends with. */
    private CompletableFuture<Status> open(@Nullable String version) {
        final CompletableFuture<Status> closed = new CompletableFuture<>();
        accepted = new CompletableFuture<>();
        final Metadata headers = new Metadata();
        if (version != null) {
            headers.put(GRpcServerSpec.VERSION_KEY, version);
        }
        final ClientCall<Frame, Frame> call =
                channel.newCall(GRpcServerSpec.METHOD, CallOptions.DEFAULT);
        call.start(
                new ClientCall.Listener<Frame>() {
                    @Override
                    public void onHeaders(Metadata answer) {
                        accepted.complete(null);
                    }

                    @Override
                    public void onClose(Status status, Metadata trailers) {
                        closed.complete(status);
                    }
                },
                headers);
        call.request(1);
        return closed;
    }
}
