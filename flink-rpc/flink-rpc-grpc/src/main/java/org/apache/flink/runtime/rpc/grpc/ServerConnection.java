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

import org.apache.flink.runtime.rpc.exceptions.RecipientUnreachableException;
import org.apache.flink.runtime.rpc.exceptions.RpcException;
import org.apache.flink.util.ExceptionUtils;
import org.apache.flink.util.InstantiationUtil;
import org.apache.flink.util.SerializedThrowable;

import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.Status;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.annotation.Nullable;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;

/**
 * The incoming stream of one remote RPC service. Hands the calls to the endpoints in the order they
 * arrive and writes the responses back on the same stream.
 *
 * <p>The calls which the endpoints have not taken yet are bounded: above the limit the connection
 * stops asking gRPC for messages, so that the flow control of the stream holds the remote service
 * back, and it asks again once the endpoints have worked off half of it. The stream is shared, so
 * an endpoint which does not take its calls then also holds back the calls of this remote service
 * to the other endpoints.
 */
final class ServerConnection extends ServerCall.Listener<Frame> {

    private static final Logger LOG = LoggerFactory.getLogger(ServerConnection.class);

    private final GRpcService service;
    private final ServerCall<Frame, Frame> call;

    /**
     * Messages are requested in batches: asking the transport for every single message costs a
     * hand-over between the call executor and the event loop per message.
     */
    private static final int REQUEST_BATCH = 8;

    private final Object sendLock = new Object();
    private boolean closed;
    private int consumedSinceRequest;

    private final long maximumQueuedBytes;
    private final AtomicLong queuedBytes = new AtomicLong();

    /** Whether messages are not requested for the time being. */
    private volatile boolean paused;

    /** Messages to request when the pause is over; guarded by the send lock. */
    private int owed;

    ServerConnection(GRpcService service, ServerCall<Frame, Frame> call, long maximumQueuedBytes) {
        this.service = service;
        this.call = call;
        this.maximumQueuedBytes = maximumQueuedBytes;
        this.call.sendHeaders(new Metadata());
        this.call.request(2 * REQUEST_BATCH);
    }

    @Override
    public void onMessage(Frame frame) {
        final BiConsumer<Object, Throwable> responder =
                frame.type == Frame.TELL
                        ? null
                        : (value, failure) -> respond(frame.id, value, failure);
        try {
            handle(frame, responder);
        } catch (Throwable t) {
            ExceptionUtils.rethrowIfFatalErrorOrOOM(t);
            final Throwable failure =
                    t instanceof RpcException
                            ? t
                            : new RpcException(
                                    "Could not read a message for the endpoint "
                                            + frame.target
                                            + '.',
                                    t);
            if (responder != null) {
                responder.accept(null, failure);
            } else {
                LOG.error("Dropping a fire-and-forget call.", failure);
            }
        }
        if (++consumedSinceRequest == REQUEST_BATCH) {
            consumedSinceRequest = 0;
            synchronized (sendLock) {
                owed += REQUEST_BATCH;
                paused = queuedBytes.get() > maximumQueuedBytes;
                // an endpoint which took a message before it could see the pause does not end it
                if (!paused || queuedBytes.get() <= maximumQueuedBytes / 2) {
                    request();
                }
            }
        }
    }

    private void taken(int size) {
        if (queuedBytes.addAndGet(-size) <= maximumQueuedBytes / 2 && paused) {
            synchronized (sendLock) {
                request();
            }
        }
    }

    /** Called with the send lock held. */
    private void request() {
        paused = false;
        if (owed > 0 && !closed) {
            call.request(owed);
        }
        owed = 0;
    }

    private void handle(Frame frame, @Nullable BiConsumer<Object, Throwable> responder)
            throws Exception {
        final Object message =
                InstantiationUtil.deserializeObject(frame.payload, service.getFlinkClassLoader());
        if (frame.type == Frame.CONNECT) {
            responder.accept(service.handshake(frame.target, (String) message), null);
            return;
        }
        final GRpcServer endpoint = service.lookupWireName(frame.target);
        if (endpoint != null) {
            final int size = frame.payload.length;
            queuedBytes.addAndGet(size);
            endpoint.deliver(message, responder, true, () -> taken(size));
        } else if (responder != null) {
            responder.accept(
                    null,
                    new RecipientUnreachableException(
                            "unknown", frame.target, String.valueOf(message)));
        } else {
            LOG.debug("Could not deliver message {}: no endpoint {}.", message, frame.target);
        }
    }

    private void respond(long id, @Nullable Object value, @Nullable Throwable failure) {
        byte type = failure == null ? Frame.RESULT : Frame.FAILURE;
        byte[] payload;
        try {
            if (value instanceof GRpcServer.SerializedResult) {
                payload = ((GRpcServer.SerializedResult) value).bytes;
            } else {
                payload =
                        InstantiationUtil.serializeObject(
                                failure == null
                                        ? value
                                        : ExceptionUtils.stripCompletionException(failure));
            }
        } catch (IOException | RuntimeException e) {
            // an exception or a value which cannot be serialized still answers the call
            type = Frame.FAILURE;
            payload =
                    serializedThrowable(
                            failure != null
                                    ? failure
                                    : new RpcException("Could not serialize the response.", e));
        }
        synchronized (sendLock) {
            if (!closed) {
                try {
                    call.sendMessage(new Frame(type, id, "", payload));
                } catch (RuntimeException e) {
                    LOG.debug("Could not write a response.", e);
                }
            }
        }
    }

    private static byte[] serializedThrowable(Throwable failure) {
        try {
            return InstantiationUtil.serializeObject(new SerializedThrowable(failure));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public void onHalfClose() {
        // the remote service is done; everything it sent before has been handed over
        close(Status.OK);
    }

    @Override
    public void onCancel() {
        close(null);
    }

    @Override
    public void onComplete() {
        close(null);
    }

    /** Ends the stream; a null status only marks a stream which has ended as closed. */
    void close(@Nullable Status status) {
        synchronized (sendLock) {
            if (closed) {
                return;
            }
            closed = true;
            if (status != null) {
                try {
                    call.close(status, new Metadata());
                } catch (IllegalStateException e) {
                    // the stream ended already
                }
            }
        }
        service.forget(this);
    }
}
