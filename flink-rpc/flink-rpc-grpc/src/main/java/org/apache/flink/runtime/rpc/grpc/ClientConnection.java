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

import org.apache.flink.annotation.VisibleForTesting;
import org.apache.flink.runtime.rpc.exceptions.RecipientUnreachableException;
import org.apache.flink.runtime.rpc.exceptions.RpcException;
import org.apache.flink.runtime.rpc.exceptions.RpcRuntimeException;
import org.apache.flink.util.ExceptionUtils;
import org.apache.flink.util.InstantiationUtil;
import org.apache.flink.util.SerializedThrowable;
import org.apache.flink.util.concurrent.FutureUtils;

import io.grpc.CallOptions;
import io.grpc.ClientCall;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Status;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.annotation.Nullable;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The outgoing connection to one remote RPC service: a channel with one stream which carries all
 * calls. Messages are serialized and written in the order they were sent per endpoint. Once the
 * stream ends every open request fails and the connection is dropped, so that the next call dials
 * again.
 *
 * <p>What waits to be sent is bounded. A message is only handed to gRPC while the stream is ready,
 * which it stops being once the remote service reads more slowly than this one writes; until then
 * the message waits here. A call made while more than the limit is waiting is not accepted: it
 * fails with a {@link RpcRuntimeException}, which a call without a response throws to its caller.
 * Messages which are not serialized yet count with the average size of those serialized so far.
 */
final class ClientConnection extends ClientCall.Listener<Frame> {

    private static final Logger LOG = LoggerFactory.getLogger(ClientConnection.class);

    private final GRpcService service;
    private final String remoteHostPort;
    private final ManagedChannel channel;
    private final ClientCall<Frame, Frame> call;
    private final Map<Long, CompletableFuture<Object>> pending = new ConcurrentHashMap<>();
    private final Map<String, SerialExecutor> senders = new ConcurrentHashMap<>();
    private final AtomicLong nextId = new AtomicLong();
    private final Object sendLock = new Object();

    /** Serialized messages which wait for the stream to become ready; guarded by the send lock. */
    private final Queue<Frame> outbox = new ArrayDeque<>();

    /** Whether the stream ends once the outbox is written; guarded by the send lock. */
    private boolean halfCloseWhenWritten;

    private final long maximumWaitingBytes;

    /** Bytes in the outbox. */
    private final AtomicLong waitingBytes = new AtomicLong();

    /** Calls which wait to be serialized. */
    private final AtomicInteger unserialized = new AtomicInteger();

    /** Running average of the serialized size of a message; only an estimate, so not atomic. */
    private volatile long averageMessageSize = 1024L;

    private volatile boolean closed;
    private volatile boolean established;
    private volatile String closeReason = "connection closed";
    @Nullable private volatile Throwable closeCause;

    ClientConnection(
            GRpcService service,
            String remoteHostPort,
            ManagedChannel channel,
            long maximumWaitingBytes) {
        this.service = service;
        this.remoteHostPort = remoteHostPort;
        this.channel = channel;
        this.maximumWaitingBytes = maximumWaitingBytes;
        this.call = channel.newCall(GRpcServerSpec.METHOD, CallOptions.DEFAULT);
        final Metadata headers = new Metadata();
        headers.put(GRpcServerSpec.VERSION_KEY, GRpcServerSpec.VERSION);
        this.call.start(this, headers);
        this.call.request(1);
    }

    boolean isClosed() {
        return closed;
    }

    boolean isTerminated() {
        return channel.isTerminated();
    }

    /** Whether the remote service has answered on this connection. */
    boolean isEstablished() {
        return established;
    }

    // ------------------------------------------------------------------------
    //  Sending
    // ------------------------------------------------------------------------

    void tell(String target, Object message) {
        send(Frame.TELL, 0L, target, message, null);
    }

    /** The future completes with a {@link GRpcServer.SerializedResult}. */
    CompletableFuture<Object> ask(byte type, String target, Object message) {
        final long id = nextId.incrementAndGet();
        final CompletableFuture<Object> response = new CompletableFuture<>();
        pending.put(id, response);
        response.whenComplete((ignored, failure) -> pending.remove(id));
        send(type, id, target, message, response);
        return response;
    }

    private void send(
            byte type,
            long id,
            String target,
            Object message,
            @Nullable CompletableFuture<Object> response) {
        if (closed) {
            undeliverable(message, response);
            return;
        }
        if (getWaitingBytes() > maximumWaitingBytes) {
            final RpcRuntimeException overloaded =
                    new RpcRuntimeException(
                            "More than "
                                    + maximumWaitingBytes
                                    + " bytes are waiting to be sent to "
                                    + remoteHostPort
                                    + ". The recipient does not read them fast enough.");
            if (response == null) {
                throw overloaded;
            }
            response.completeExceptionally(overloaded);
            return;
        }
        unserialized.incrementAndGet();
        final Runnable task = () -> serializeAndWrite(type, id, target, message, response);
        try {
            // off the caller's thread, so that a slow serialization only delays the calls to
            // the same endpoint; a queue takes tasks only while its entry is locked, so that an
            // idle one can be dropped without losing the order
            senders.compute(
                    target,
                    (ignored, existing) -> {
                        final SerialExecutor sender =
                                existing != null
                                        ? existing
                                        : new SerialExecutor(
                                                service.getExecutor(), () -> release(target));
                        sender.execute(task);
                        return sender;
                    });
        } catch (RejectedExecutionException e) {
            unserialized.decrementAndGet();
            undeliverable(message, response);
        }
    }

    private void release(String target) {
        senders.computeIfPresent(target, (ignored, sender) -> sender.isIdle() ? null : sender);
    }

    @VisibleForTesting
    int getNumberOfSenders() {
        return senders.size();
    }

    /**
     * What waits to be sent. The size of a call is only known once it is serialized; until then it
     * counts with the current average, so that a change of the sizes also corrects the calls which
     * were accepted before it.
     */
    @VisibleForTesting
    long getWaitingBytes() {
        return waitingBytes.get() + unserialized.get() * averageMessageSize;
    }

    private void serializeAndWrite(
            byte type,
            long id,
            String target,
            Object message,
            @Nullable CompletableFuture<Object> response) {
        final byte[] payload;
        try {
            payload = InstantiationUtil.serializeObject(message);
            if (payload.length > service.getMaximumFramesize()) {
                throw new IOException(
                        "The size "
                                + payload.length
                                + " exceeds the maximum size "
                                + service.getMaximumFramesize()
                                + " .");
            }
        } catch (Throwable t) {
            unserialized.decrementAndGet();
            final RpcException failure =
                    new RpcException(
                            "Could not send " + message + " to " + remoteHostPort + '.', t);
            if (response != null) {
                response.completeExceptionally(failure);
            } else {
                LOG.error("Dropping a fire-and-forget call.", failure);
            }
            ExceptionUtils.rethrowIfFatalErrorOrOOM(t);
            return;
        }
        final long average = averageMessageSize;
        averageMessageSize = average + (payload.length - average) / 8;
        waitingBytes.addAndGet(payload.length);
        unserialized.decrementAndGet();
        synchronized (sendLock) {
            if (!closed) {
                outbox.add(new Frame(type, id, target, payload));
                writeWhileReady();
                return;
            }
        }
        waitingBytes.addAndGet(-payload.length);
        undeliverable(message, response);
    }

    /**
     * Hands messages to gRPC for as long as it does not have to buffer them. Called with the send
     * lock held.
     */
    private void writeWhileReady() {
        try {
            Frame frame;
            while (call.isReady() && (frame = outbox.poll()) != null) {
                waitingBytes.addAndGet(-frame.payload.length);
                call.sendMessage(frame);
            }
            if (halfCloseWhenWritten && outbox.isEmpty()) {
                halfCloseWhenWritten = false;
                call.halfClose();
            }
        } catch (RuntimeException e) {
            // the stream has ended; onClose fails the open requests
            LOG.debug("Could not write to the connection to {}.", remoteHostPort, e);
        }
    }

    @Override
    public void onReady() {
        synchronized (sendLock) {
            writeWhileReady();
        }
    }

    private void undeliverable(Object message, @Nullable CompletableFuture<Object> response) {
        if (response != null) {
            response.completeExceptionally(unreachable());
        } else {
            LOG.debug("Dropping {} sent to {}: {}.", message, remoteHostPort, closeReason);
        }
    }

    private RecipientUnreachableException unreachable() {
        final RecipientUnreachableException exception =
                new RecipientUnreachableException(
                        service.getAddress() + ':' + service.getPort(),
                        remoteHostPort,
                        closeReason);
        final Throwable cause = closeCause;
        if (cause != null) {
            exception.initCause(cause);
        }
        return exception;
    }

    // ------------------------------------------------------------------------
    //  Receiving
    // ------------------------------------------------------------------------

    @Override
    public void onMessage(Frame frame) {
        established = true;
        final CompletableFuture<Object> response = pending.remove(frame.id);
        if (response != null) {
            if (frame.type == Frame.RESULT) {
                response.complete(new GRpcServer.SerializedResult(frame.payload));
            } else {
                response.completeExceptionally(deserializeFailure(frame.payload));
            }
        }
        call.request(1);
    }

    private Throwable deserializeFailure(byte[] payload) {
        try {
            final Throwable failure =
                    InstantiationUtil.deserializeObject(payload, service.getFlinkClassLoader());
            return failure instanceof SerializedThrowable
                    ? ((SerializedThrowable) failure)
                            .deserializeError(service.getFlinkClassLoader())
                    : failure;
        } catch (Throwable t) {
            return new RpcException(
                    "Could not deserialize the failure of an RPC call to " + remoteHostPort + '.',
                    t);
        }
    }

    @Override
    public void onClose(Status status, Metadata trailers) {
        synchronized (sendLock) {
            closeReason = "connection closed (" + status.getCode() + ')';
            if (status.getDescription() != null) {
                closeReason += ": " + status.getDescription();
            }
            closeCause = status.getCause();
            closed = true;
            halfCloseWhenWritten = false;
            outbox.clear();
        }
        LOG.debug("The connection to {} ended: {}", remoteHostPort, status);
        service.forget(remoteHostPort, this);
        channel.shutdownNow();
        // requests registered after this point see the closed flag
        for (CompletableFuture<Object> response : new ArrayList<>(pending.values())) {
            response.completeExceptionally(unreachable());
        }
    }

    // ------------------------------------------------------------------------
    //  Shutdown
    // ------------------------------------------------------------------------

    /**
     * Ends the stream after everything that was sent so far is written; the remote service ends it
     * in turn once it has read all of it. The future completes when everything is serialized, which
     * may be before a slow remote service has taken it.
     */
    CompletableFuture<Void> closeAsync() {
        final List<CompletableFuture<Void>> written = new ArrayList<>();
        for (SerialExecutor sender : senders.values()) {
            final CompletableFuture<Void> drained = new CompletableFuture<>();
            written.add(drained);
            try {
                sender.execute(() -> drained.complete(null));
            } catch (RejectedExecutionException e) {
                drained.complete(null);
            }
        }
        return FutureUtils.waitForAll(written)
                .thenRun(
                        () -> {
                            synchronized (sendLock) {
                                if (!closed) {
                                    closed = true;
                                    closeReason = "this RPC service stopped";
                                    halfCloseWhenWritten = true;
                                    writeWhileReady();
                                }
                            }
                            channel.shutdown();
                        });
    }

    /** Waits for the end of the stream, and cuts it after the timeout. */
    void awaitTermination(long timeoutNanos) throws InterruptedException {
        if (!channel.awaitTermination(Math.max(0L, timeoutNanos), TimeUnit.NANOSECONDS)) {
            channel.shutdownNow();
        }
    }
}
