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
import org.apache.flink.runtime.rpc.exceptions.RecipientUnreachableException;

import org.apache.flink.shaded.netty4.io.netty.channel.Channel;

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
 * The connection on which this RPC service sends its requests to one remote RPC service: one that
 * it dialed, or one that the remote service dialed and that both share. Requests are written in the
 * order they are made; those made while the connection is still being established wait until both
 * sides have agreed on a protocol version. Once the connection fails or closes every open request
 * fails and the connection is dropped, so that the next request dials again.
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

    private final Object sendLock = new Object();

    /** Frames which wait for the handshake, in the order they were sent; null afterwards. */
    @Nullable private ArrayDeque<Waiting> waiting = new ArrayDeque<>();

    /** Set once the handshake is done. */
    @Nullable private volatile Channel channel;

    /** Whether {@link #channel} was dialed by the remote service. */
    private volatile boolean dialedByPeer;

    /** A connection of the remote service that waits for the outcome of this dial. */
    @Nullable private Waiter waiter;

    private volatile boolean closed;
    @Nullable private volatile Throwable closeCause;

    Connection(NettyRpcService service, String remoteHostPort) {
        this.service = service;
        this.remoteHostPort = remoteHostPort;
    }

    String getRemoteHostPort() {
        return remoteHostPort;
    }

    boolean isClosed() {
        return closed;
    }

    boolean isEstablished() {
        return channel != null;
    }

    /** Whether the requests travel on a connection which the remote service dialed. */
    boolean isDialedByPeer() {
        return dialedByPeer;
    }

    boolean uses(Channel candidate) {
        return channel == candidate;
    }

    @Nullable
    Channel channel() {
        return channel;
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
        outboundBytes.addAndGet(frame.payload.length);
        Channel established = channel;
        if (established == null) {
            synchronized (sendLock) {
                if (waiting != null) {
                    waiting.add(new Waiting(frame, response));
                    return;
                }
                established = channel;
            }
        }
        if (established == null) {
            outboundBytes.addAndGet(-frame.payload.length);
            fail(response, closeCause);
        } else {
            write(established, frame, response);
        }
    }

    private void write(Channel target, Frame frame, @Nullable CompletableFuture<Object> response) {
        target.writeAndFlush(frame)
                .addListener(
                        written -> {
                            outboundBytes.addAndGet(-frame.payload.length);
                            if (!written.isSuccess()) {
                                fail(response, written.cause());
                            }
                        });
    }

    /**
     * Called once both sides have agreed on a protocol version and on the channel to use. The given
     * frame, if any, and then the waiting frames are written before anything else.
     *
     * @return false if the connection has been established or closed before
     */
    boolean handshakeDone(Channel established, @Nullable Frame first, boolean dialedByPeer) {
        final Waiter notNeeded;
        synchronized (sendLock) {
            if (waiting == null || closed) {
                return false;
            }
            if (first != null) {
                established.writeAndFlush(first);
            }
            // senders block on the lock meanwhile, so nothing overtakes the waiting frames
            for (Waiting next : waiting) {
                write(established, next.frame, next.response);
            }
            waiting = null;
            this.dialedByPeer = dialedByPeer;
            channel = established;
            notNeeded = waiter;
            waiter = null;
        }
        if (notNeeded != null) {
            notNeeded.dialSucceeded();
        }
        return true;
    }

    /**
     * Makes a connection that the remote service dialed wait for the outcome of the dial of this
     * connection.
     *
     * @return false if the dial is over
     */
    boolean park(Waiter peerConnection) {
        synchronized (sendLock) {
            if (waiting == null || closed) {
                return false;
            }
            waiter = peerConnection;
            return true;
        }
    }

    void unpark(Waiter peerConnection) {
        synchronized (sendLock) {
            if (waiter == peerConnection) {
                waiter = null;
            }
        }
    }

    /**
     * Called when the dial of this connection has failed. A connection of the remote service that
     * waits for this dial takes over; without one the connection is closed.
     *
     * @return true if the connection was closed by this call
     */
    boolean dialFailed(@Nullable Throwable cause) {
        final Waiter takingOver;
        synchronized (sendLock) {
            if (waiting == null || closed) {
                // closed before, or the connection of the remote service is used instead
                return false;
            }
            takingOver = waiter;
            waiter = null;
            if (takingOver == null) {
                // from here on nothing can wait for this dial any more
                closeCause = cause;
                closed = true;
            }
        }
        if (takingOver != null) {
            takingOver.takeOver(this, cause);
            return false;
        }
        close(cause);
        return true;
    }

    /** A connection dialed by the remote service that was told to wait for the dial of this one. */
    interface Waiter {

        /** The dial succeeded; the waiting connection is not needed for the calls of this side. */
        void dialSucceeded();

        /** The dial failed; the waiting connection carries the calls of this side if it can. */
        void takeOver(Connection failedDial, @Nullable Throwable cause);
    }

    private static final class Waiting {
        private final Frame frame;
        @Nullable private final CompletableFuture<Object> response;

        private Waiting(Frame frame, @Nullable CompletableFuture<Object> response) {
            this.frame = frame;
            this.response = response;
        }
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
        final ArrayDeque<Waiting> unsent;
        synchronized (sendLock) {
            if (!closed) {
                closeCause = cause;
                closed = true;
            }
            unsent = waiting;
            waiting = null;
        }
        if (unsent != null) {
            for (Waiting next : unsent) {
                outboundBytes.addAndGet(-next.frame.payload.length);
            }
        }
        // includes the requests which never left
        for (CompletableFuture<Object> response : pending.values()) {
            fail(response, cause);
        }
    }

    private void fail(@Nullable CompletableFuture<Object> response, @Nullable Throwable cause) {
        if (response != null && !response.isDone()) {
            final Exception exception;
            if (cause instanceof HandshakeException) {
                // says what is wrong better than "unreachable" does
                exception = (HandshakeException) cause;
            } else {
                exception =
                        new RecipientUnreachableException(
                                service.getAddress() + ':' + service.getPort(),
                                remoteHostPort,
                                cause == null ? "connection closed" : String.valueOf(cause));
                if (cause != null) {
                    exception.initCause(cause);
                }
            }
            service.runDetached(() -> response.completeExceptionally(exception));
        }
    }
}
