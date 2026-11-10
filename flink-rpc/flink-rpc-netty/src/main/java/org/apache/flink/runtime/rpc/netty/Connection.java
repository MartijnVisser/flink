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

import org.apache.flink.runtime.rpc.exceptions.RecipientUnreachableException;

import org.apache.flink.shaded.netty4.io.netty.channel.ChannelFuture;
import org.apache.flink.shaded.netty4.io.netty.channel.ChannelFutureListener;

import javax.annotation.Nullable;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;

/**
 * The outgoing connection to one remote RPC service. Requests are written in the order they are
 * made, also while the connection is still being established. Once the connection fails or closes
 * every open request fails and the connection is dropped, so that the next request dials again.
 */
final class Connection {

    private final NettyRpcService service;
    private final String remoteHostPort;
    private final Map<Long, CompletableFuture<Object>> pending = new ConcurrentHashMap<>();
    private final AtomicLong nextId = new AtomicLong();

    /** Calls per endpoint which are being serialized or wait for an earlier call. */
    private final Map<String, ArrayDeque<Slot>> outbound = new HashMap<>();

    @Nullable private CompletableFuture<Void> drained;

    private final AtomicLong outboundBytes = new AtomicLong();
    private volatile ChannelFuture channelFuture;
    private volatile boolean closed;

    Connection(NettyRpcService service, String remoteHostPort) {
        this.service = service;
        this.remoteHostPort = remoteHostPort;
    }

    void setChannelFuture(ChannelFuture channelFuture) {
        this.channelFuture = channelFuture;
    }

    String getRemoteHostPort() {
        return remoteHostPort;
    }

    boolean isClosed() {
        return closed;
    }

    long getOutboundBytes() {
        return outboundBytes.get();
    }

    int getPendingRequests() {
        return pending.size();
    }

    /** Sends a request whose answer completes the given future. */
    void request(
            byte type, String endpointName, byte[] payload, CompletableFuture<Object> response) {
        final long id = nextId.incrementAndGet();
        pending.put(id, response);
        response.whenComplete((ignored, failure) -> pending.remove(id));
        send(new Frame(type, id, endpointName, payload), response);
    }

    /**
     * Serializes a call outside of the caller's thread and hands the result to the sender. The
     * senders of one endpoint run in the order of the calls to this method, so a call that
     * serializes slowly holds back later calls to its endpoint, but not calls to other endpoints.
     */
    void sequenced(
            String endpointName,
            Callable<byte[]> serializer,
            BiConsumer<byte[], Throwable> sender) {
        final Slot slot = new Slot(sender);
        synchronized (outbound) {
            outbound.computeIfAbsent(endpointName, ignored -> new ArrayDeque<>()).add(slot);
        }
        service.runDetached(
                () -> {
                    try {
                        slot.payload = serializer.call();
                    } catch (Throwable t) {
                        slot.failure = t;
                    }
                    synchronized (outbound) {
                        slot.ready = true;
                        final ArrayDeque<Slot> queue = outbound.get(endpointName);
                        Slot head;
                        while ((head = queue.peek()) != null && head.ready) {
                            queue.poll();
                            head.sender.accept(head.payload, head.failure);
                        }
                        if (queue.isEmpty()) {
                            outbound.remove(endpointName);
                            if (outbound.isEmpty() && drained != null) {
                                drained.complete(null);
                                drained = null;
                            }
                        }
                    }
                });
    }

    /** Completes once no call is being serialized or waits for an earlier call. */
    CompletableFuture<Void> drained() {
        synchronized (outbound) {
            if (outbound.isEmpty()) {
                return CompletableFuture.completedFuture(null);
            }
            if (drained == null) {
                drained = new CompletableFuture<>();
            }
            return drained;
        }
    }

    private static final class Slot {
        private final BiConsumer<byte[], Throwable> sender;
        private byte[] payload;
        private Throwable failure;
        private boolean ready;

        private Slot(BiConsumer<byte[], Throwable> sender) {
            this.sender = sender;
        }
    }

    void send(Frame frame, @Nullable CompletableFuture<Object> response) {
        final int size = frame.payload.length;
        outboundBytes.addAndGet(size);
        channelFuture.addListener(
                (ChannelFutureListener)
                        connected -> {
                            if (!connected.isSuccess()) {
                                outboundBytes.addAndGet(-size);
                                fail(response, connected.cause());
                                return;
                            }
                            connected
                                    .channel()
                                    .writeAndFlush(frame)
                                    .addListener(
                                            written -> {
                                                outboundBytes.addAndGet(-size);
                                                if (!written.isSuccess()) {
                                                    fail(response, written.cause());
                                                }
                                            });
                        });
    }

    /** Completes the request a response frame belongs to. Late responses are dropped. */
    void complete(long id, @Nullable Object value, @Nullable Throwable failure) {
        final CompletableFuture<Object> response = pending.remove(id);
        if (response != null) {
            if (failure != null) {
                response.completeExceptionally(failure);
            } else {
                response.complete(value);
            }
        }
    }

    /** Called once the channel is gone, or could not be established. */
    void close(@Nullable Throwable cause) {
        closed = true;
        for (CompletableFuture<Object> response : pending.values()) {
            fail(response, cause);
        }
    }

    private void fail(@Nullable CompletableFuture<Object> response, @Nullable Throwable cause) {
        if (response != null && !response.isDone()) {
            final RecipientUnreachableException exception =
                    new RecipientUnreachableException(
                            service.getAddress() + ':' + service.getPort(),
                            remoteHostPort,
                            cause == null ? "connection closed" : String.valueOf(cause));
            if (cause != null) {
                exception.initCause(cause);
            }
            service.runDetached(() -> response.completeExceptionally(exception));
        }
    }
}
