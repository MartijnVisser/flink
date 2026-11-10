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

import org.apache.flink.runtime.rpc.exceptions.RpcException;
import org.apache.flink.util.InstantiationUtil;

import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;

/** Target for an endpoint of another RPC service; messages are serialized by the caller. */
final class RemoteTarget implements RpcTarget {

    private static final org.slf4j.Logger LOG =
            org.slf4j.LoggerFactory.getLogger(RemoteTarget.class);

    private final NettyRpcService service;
    private final Transport transport;
    private final NettyRpcUrl url;
    private final String address;
    private final String wireName;
    private final java.util.concurrent.atomic.AtomicLong droppedTells =
            new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong lastDropLogNanos =
            new java.util.concurrent.atomic.AtomicLong(System.nanoTime() - 2_000_000_000L);

    RemoteTarget(
            NettyRpcService service,
            Transport transport,
            NettyRpcUrl url,
            String address,
            String wireName) {
        this.wireName = wireName;
        this.service = service;
        this.transport = transport;
        this.url = url;
        this.address = address;
    }

    @Override
    public boolean isLocal() {
        return false;
    }

    @Override
    public void tell(Object message) {
        final Connection connection = transport.connection(url);
        connection.sequenced(
                wireName,
                () -> serialize(message),
                (payload, failure) -> {
                    if (failure != null) {
                        // a fire-and-forget call has no future to fail
                        LOG.error("Could not send {} to {}.", message, address, failure);
                        return;
                    }
                    try {
                        checkOutboundLimit(connection, payload.length);
                    } catch (RpcException e) {
                        // delivery of fire-and-forget calls is at most once
                        final long dropped = droppedTells.incrementAndGet();
                        final long now = System.nanoTime();
                        final long last = lastDropLogNanos.get();
                        if (now - last > 1_000_000_000L
                                && lastDropLogNanos.compareAndSet(last, now)) {
                            LOG.error(
                                    "Dropping {} sent to {} ({} calls dropped so far).",
                                    message,
                                    address,
                                    dropped,
                                    e);
                        }
                        return;
                    }
                    connection.send(new Frame(Frame.TELL, 0L, wireName, payload), null);
                });
    }

    @Override
    public CompletableFuture<Object> ask(Object message, Duration timeout) {
        final CompletableFuture<Object> response = new CompletableFuture<>();
        // as with Pekko, the time to serialize the arguments counts against the timeout
        service.timeoutAfter(response, timeout, address);
        final Connection connection = transport.connection(url);
        connection.sequenced(
                wireName,
                () -> serialize(message),
                (payload, failure) -> {
                    if (response.isDone()) {
                        return;
                    }
                    if (failure == null) {
                        try {
                            checkOutboundLimit(connection, payload.length);
                        } catch (RpcException e) {
                            failure = e;
                        }
                    }
                    if (failure != null) {
                        final Throwable cause = failure;
                        service.runDetached(() -> response.completeExceptionally(cause));
                    } else {
                        connection.request(Frame.ASK, wireName, payload, response);
                    }
                });
        return response;
    }

    private byte[] serialize(Object message) throws RpcException {
        final byte[] payload;
        try {
            payload = InstantiationUtil.serializeObject(message);
        } catch (IOException e) {
            throw new RpcException(
                    "Could not serialize " + message + " sent to " + address + '.', e);
        }
        final long maximumFramesize = service.getConfiguration().maximumFramesize;
        if (payload.length > maximumFramesize) {
            throw new RpcException(
                    "The size "
                            + payload.length
                            + " of "
                            + message
                            + " sent to "
                            + address
                            + " exceeds the maximum size "
                            + maximumFramesize
                            + " .");
        }
        return payload;
    }

    private void checkOutboundLimit(Connection connection, int size) throws RpcException {
        final long limit = service.getConfiguration().outboundLimit;
        if (connection.getOutboundBytes() + size > limit) {
            throw new RpcException(
                    "More than "
                            + limit
                            + " bytes are waiting to be sent to "
                            + address
                            + ". The recipient does not read them fast enough.");
        }
    }
}
