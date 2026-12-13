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

import org.apache.flink.runtime.rpc.FencedRpcEndpoint;
import org.apache.flink.runtime.rpc.Local;
import org.apache.flink.runtime.rpc.MainThreadValidatorUtil;
import org.apache.flink.runtime.rpc.RpcEndpoint;
import org.apache.flink.runtime.rpc.exceptions.EndpointNotStartedException;
import org.apache.flink.runtime.rpc.exceptions.FencingTokenException;
import org.apache.flink.runtime.rpc.exceptions.RecipientUnreachableException;
import org.apache.flink.runtime.rpc.exceptions.RpcConnectionException;
import org.apache.flink.runtime.rpc.exceptions.RpcException;
import org.apache.flink.runtime.rpc.messages.CallAsync;
import org.apache.flink.runtime.rpc.messages.FencedMessage;
import org.apache.flink.runtime.rpc.messages.LocalFencedMessage;
import org.apache.flink.runtime.rpc.messages.RpcInvocation;
import org.apache.flink.runtime.rpc.messages.RunAsync;
import org.apache.flink.util.ExceptionUtils;
import org.apache.flink.util.MdcUtils;
import org.apache.flink.util.concurrent.FutureUtils;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.annotation.Nullable;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.apache.flink.runtime.concurrent.ClassLoadingUtils.runWithContextClassLoader;

/**
 * Runs one {@link RpcEndpoint}: all messages to it are handled one at a time through a {@link
 * Mailbox}, which makes whichever thread handles a message the endpoint's main thread for that
 * time. The life cycle is the one flink-runtime relies on: messages are rejected until the endpoint
 * is started, {@code onStop} runs in the main thread, and the termination future completes once the
 * future returned by {@code onStop} has.
 */
final class EndpointActor {

    private static final Logger LOG = LoggerFactory.getLogger(EndpointActor.class);

    /** Life-cycle messages, handled in mailbox order like every other message. */
    enum Control {
        START,
        STOP,
        TERMINATE,
        WAKE_UP
    }

    private enum State {
        STOPPED,
        STARTED,
        TERMINATING,
        TERMINATED
    }

    private final RpcEndpoint endpoint;
    private final NettyRpcService service;
    private final String address;
    private final Map<String, String> loggingContext;
    private final ClassLoader flinkClassLoader;
    private final MainThreadValidatorUtil mainThreadValidator;
    private final Mailbox<Envelope> mailbox;
    private final CompletableFuture<Void> terminationFuture = new CompletableFuture<>();
    private final AtomicBoolean stopped = new AtomicBoolean();

    /** Tells this endpoint apart from an earlier or later one with the same name. */
    private final long incarnation = java.util.concurrent.ThreadLocalRandom.current().nextLong();

    private volatile boolean stopRequested;
    @Nullable private volatile Throwable terminationFailure;

    /** Only accessed while handling a message. */
    private State state = State.STOPPED;

    EndpointActor(
            RpcEndpoint endpoint,
            NettyRpcService service,
            String address,
            Map<String, String> loggingContext) {
        this.endpoint = endpoint;
        this.service = service;
        this.address = address;
        this.loggingContext = loggingContext;
        this.flinkClassLoader = service.getFlinkClassLoader();
        this.mainThreadValidator = new MainThreadValidatorUtil(endpoint);
        this.mailbox = new Mailbox<>(service.getDispatcher(), this::handle, this::deadLetter);
    }

    RpcEndpoint getEndpoint() {
        return endpoint;
    }

    long getIncarnation() {
        return incarnation;
    }

    /** The name remote gateways send: the endpoint id and the incarnation. */
    String getWireName() {
        return endpoint.getEndpointId() + '#' + Long.toHexString(incarnation);
    }

    String getAddress() {
        return address;
    }

    CompletableFuture<Void> getTerminationFuture() {
        return terminationFuture;
    }

    void enqueue(Envelope envelope) {
        mailbox.offer(envelope);
    }

    void control(Control control) {
        mailbox.offer(new Envelope(control, null, false, null));
    }

    private void handle(Envelope envelope) {
        try (MdcUtils.MdcCloseable ignored = MdcUtils.withContext(loggingContext)) {
            if (stopRequested) {
                finishTermination();
                deadLetter(envelope);
                return;
            }
            try {
                final Object message = envelope.message;
                if (message instanceof Control) {
                    handleControl((Control) message);
                } else if (state == State.STARTED || state == State.TERMINATING) {
                    mainThreadValidator.enterMainThread();
                    try {
                        handleRpcMessage(envelope, message);
                    } finally {
                        mainThreadValidator.exitMainThread();
                    }
                } else {
                    LOG.info(
                            "The rpc endpoint {} has not been started yet. Discarding message {} until processing is started.",
                            endpoint.getClass().getName(),
                            message);
                    respondError(
                            envelope,
                            new EndpointNotStartedException(
                                    String.format(
                                            "Discard message %s, because the rpc endpoint %s has not been started yet.",
                                            message, address)));
                }
            } finally {
                envelope.done();
                if (stopRequested) {
                    finishTermination();
                }
            }
        }
    }

    private void deadLetter(Envelope envelope) {
        if (!(envelope.message instanceof Control)) {
            if (envelope.responder != null) {
                envelope.responder.failure(
                        new RecipientUnreachableException(
                                "unknown", address, String.valueOf(envelope.message)));
            } else {
                LOG.debug(
                        "Could not deliver message {} to {}: the endpoint has terminated.",
                        envelope.message,
                        address);
            }
        }
        envelope.done();
    }

    // ------------------------------------------------------------------------
    //  Life cycle
    // ------------------------------------------------------------------------

    private void handleControl(Control control) {
        switch (control) {
            case START:
                if (state == State.STOPPED) {
                    mainThreadValidator.enterMainThread();
                    try {
                        runWithContextClassLoader(endpoint::internalCallOnStart, flinkClassLoader);
                    } catch (Throwable t) {
                        requestStop(
                                new RpcException(
                                        String.format(
                                                "Could not start RpcEndpoint %s.",
                                                endpoint.getEndpointId()),
                                        t));
                    } finally {
                        mainThreadValidator.exitMainThread();
                    }
                    state = State.STARTED;
                } else if (state != State.STARTED) {
                    invalidTransition(control);
                }
                break;
            case STOP:
                if (state == State.STARTED || state == State.STOPPED) {
                    state = State.STOPPED;
                } else {
                    invalidTransition(control);
                }
                break;
            case TERMINATE:
                if (state == State.STARTED) {
                    terminate();
                    state = State.TERMINATING;
                } else if (state == State.STOPPED) {
                    requestStop(null);
                    state = State.TERMINATING;
                }
                break;
            default:
                break;
        }
    }

    private void terminate() {
        mainThreadValidator.enterMainThread();
        CompletableFuture<Void> onStopFuture;
        try {
            onStopFuture =
                    runWithContextClassLoader(endpoint::internalCallOnStop, flinkClassLoader);
        } catch (Throwable t) {
            onStopFuture =
                    FutureUtils.completedExceptionally(
                            new RpcException(
                                    String.format(
                                            "Failure while stopping RpcEndpoint %s.",
                                            endpoint.getEndpointId()),
                                    t));
        } finally {
            mainThreadValidator.exitMainThread();
        }
        onStopFuture.whenComplete((ignored, failure) -> requestStop(failure));
    }

    private void invalidTransition(Control control) {
        requestStop(
                new RpcException(
                        String.format(
                                "RpcEndpoint %s is in state %s and cannot handle %s.",
                                endpoint.getEndpointId(), state, control)));
    }

    /** May be called from any thread; the endpoint stops after the message being handled. */
    private void requestStop(@Nullable Throwable failure) {
        if (stopped.compareAndSet(false, true)) {
            terminationFailure = failure;
            stopRequested = true;
            control(Control.WAKE_UP);
        }
    }

    private void finishTermination() {
        if (state == State.TERMINATED) {
            return;
        }
        state = State.TERMINATED;
        service.unregister(this);
        mailbox.close();
        final Throwable failure = terminationFailure;
        service.runDetached(
                () -> {
                    if (failure == null) {
                        LOG.debug(
                                "The RpcEndpoint {} terminated successfully.",
                                endpoint.getEndpointId());
                        terminationFuture.complete(null);
                    } else {
                        LOG.info("The RpcEndpoint {} failed.", endpoint.getEndpointId(), failure);
                        terminationFuture.completeExceptionally(failure);
                    }
                });
    }

    // ------------------------------------------------------------------------
    //  Messages
    // ------------------------------------------------------------------------

    private void handleRpcMessage(Envelope envelope, Object message) {
        if (!(endpoint instanceof FencedRpcEndpoint)) {
            dispatch(envelope, message);
        } else if (message instanceof FencedMessage) {
            final Object expectedToken = ((FencedRpcEndpoint<?>) endpoint).getFencingToken();
            final FencedMessage<?, ?> fencedMessage = (FencedMessage<?, ?>) message;
            if (expectedToken == null) {
                respondError(
                        envelope,
                        new FencingTokenException(
                                String.format(
                                        "Fencing token not set: Ignoring message %s sent to %s because the fencing token is null.",
                                        message, address)));
            } else if (Objects.equals(expectedToken, fencedMessage.getFencingToken())) {
                dispatch(envelope, fencedMessage.getPayload());
            } else {
                respondError(
                        envelope,
                        new FencingTokenException(
                                "Fencing token mismatch: Ignoring message "
                                        + message
                                        + " because the fencing token "
                                        + fencedMessage.getFencingToken()
                                        + " did not match the expected fencing token "
                                        + expectedToken
                                        + '.'));
            }
        } else {
            respondError(
                    envelope,
                    new UnknownMessageException(
                            "Unknown message type: Ignoring message "
                                    + message
                                    + " of type "
                                    + message.getClass().getSimpleName()
                                    + " because it is not of type "
                                    + FencedMessage.class.getSimpleName()
                                    + "."));
        }
    }

    private void dispatch(Envelope envelope, Object message) {
        if (message instanceof RunAsync) {
            handleRunAsync((RunAsync) message);
        } else if (message instanceof CallAsync) {
            handleCallAsync(envelope, (CallAsync) message);
        } else if (message instanceof RpcInvocation) {
            handleRpcInvocation(envelope, (RpcInvocation) message);
        } else {
            LOG.warn(
                    "Received message of unknown type {} with value {}. Dropping this message!",
                    message.getClass().getName(),
                    message);
            respondError(
                    envelope,
                    new UnknownMessageException(
                            "Received unknown message "
                                    + message
                                    + " of type "
                                    + message.getClass().getSimpleName()
                                    + '.'));
        }
    }

    private void handleRunAsync(RunAsync runAsync) {
        final long timeToRun = runAsync.getTimeNanos();
        final long delayNanos;
        if (timeToRun == 0 || (delayNanos = timeToRun - System.nanoTime()) <= 0) {
            try {
                runWithContextClassLoader(() -> runAsync.getRunnable().run(), flinkClassLoader);
            } catch (Throwable t) {
                LOG.error("Caught exception while executing runnable in main thread.", t);
                ExceptionUtils.rethrowIfFatalErrorOrOOM(t);
            }
        } else {
            // fenced now, not when the delay is over: work scheduled under an old fencing token
            // must not run under a new one
            final Object selfMessage =
                    envelopeSelfMessage(new RunAsync(runAsync.getRunnable(), timeToRun));
            service.schedule(
                    () -> enqueue(new Envelope(selfMessage, null, false, null)),
                    delayNanos,
                    TimeUnit.NANOSECONDS);
        }
    }

    /** A message the endpoint sends to itself carries the fencing token of that moment. */
    private Object envelopeSelfMessage(Object message) {
        if (endpoint instanceof FencedRpcEndpoint) {
            return new LocalFencedMessage<>(
                    ((FencedRpcEndpoint<?>) endpoint).getFencingToken(), message);
        }
        return message;
    }

    private void handleCallAsync(Envelope envelope, CallAsync callAsync) {
        try {
            final Object result =
                    runWithContextClassLoader(
                            () -> callAsync.getCallable().call(), flinkClassLoader);
            respond(envelope, result);
        } catch (Throwable t) {
            respondError(envelope, t);
        }
    }

    private void handleRpcInvocation(Envelope envelope, RpcInvocation rpcInvocation) {
        final Method rpcMethod;
        try {
            rpcMethod =
                    endpoint.getClass()
                            .getMethod(
                                    rpcInvocation.getMethodName(),
                                    rpcInvocation.getParameterTypes());
        } catch (NoSuchMethodException e) {
            LOG.error("Could not find rpc method for rpc invocation.", e);
            respondError(
                    envelope,
                    new RpcConnectionException("Could not find rpc method for rpc invocation.", e));
            return;
        }

        try {
            rpcMethod.setAccessible(true);
            if (rpcMethod.getReturnType().equals(Void.TYPE)) {
                runWithContextClassLoader(
                        () -> rpcMethod.invoke(endpoint, rpcInvocation.getArgs()),
                        flinkClassLoader);
                return;
            }
            final Object result;
            try {
                result =
                        runWithContextClassLoader(
                                () -> rpcMethod.invoke(endpoint, rpcInvocation.getArgs()),
                                flinkClassLoader);
            } catch (InvocationTargetException e) {
                LOG.debug("Reporting back error thrown in remote procedure {}", rpcMethod, e);
                respondError(envelope, e.getTargetException());
                return;
            }
            final String methodName = rpcMethod.getName();
            final boolean serialize =
                    envelope.remote
                            || (service.getConfiguration().forceInvocationSerialization
                                    && rpcMethod.getAnnotation(Local.class) == null);
            if (result instanceof CompletableFuture) {
                FutureUtils.assertNoException(
                        ((CompletableFuture<?>) result)
                                .handle(
                                        (value, failure) -> {
                                            if (failure != null) {
                                                respondError(envelope, failure);
                                            } else {
                                                respondResult(
                                                        envelope, value, methodName, serialize);
                                            }
                                            return null;
                                        }));
            } else {
                respondResult(envelope, result, methodName, serialize);
            }
        } catch (Throwable t) {
            LOG.error("Error while executing remote procedure call {}.", rpcMethod, t);
            respondError(envelope, t);
        }
    }

    private void respondResult(
            Envelope envelope, @Nullable Object value, String methodName, boolean serialize) {
        if (!serialize) {
            respond(envelope, value);
            return;
        }
        final SerializedResult serializedResult;
        try {
            serializedResult = SerializedResult.of(value);
        } catch (IOException e) {
            respondError(
                    envelope,
                    new RpcException(
                            "Failed to serialize the result for RPC call : " + methodName + '.',
                            e));
            return;
        }
        final long maximumFramesize = service.getConfiguration().maximumFramesize;
        if (serializedResult.bytes.length > maximumFramesize) {
            respondError(
                    envelope,
                    new RpcException(
                            "The method "
                                    + methodName
                                    + "'s result size "
                                    + serializedResult.bytes.length
                                    + " exceeds the maximum size "
                                    + maximumFramesize
                                    + " ."));
        } else {
            respond(envelope, serializedResult);
        }
    }

    private static void respond(Envelope envelope, @Nullable Object value) {
        if (envelope.responder != null) {
            envelope.responder.success(value);
        }
    }

    private static void respondError(Envelope envelope, Throwable failure) {
        if (envelope.responder != null) {
            envelope.responder.failure(failure);
        }
    }
}
