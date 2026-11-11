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

import org.apache.flink.runtime.rpc.FencedRpcEndpoint;
import org.apache.flink.runtime.rpc.MainThreadValidatorUtil;
import org.apache.flink.runtime.rpc.RpcEndpoint;
import org.apache.flink.runtime.rpc.RpcServer;
import org.apache.flink.runtime.rpc.exceptions.EndpointNotStartedException;
import org.apache.flink.runtime.rpc.exceptions.FencingTokenException;
import org.apache.flink.runtime.rpc.exceptions.RecipientUnreachableException;
import org.apache.flink.runtime.rpc.exceptions.RpcConnectionException;
import org.apache.flink.runtime.rpc.exceptions.RpcException;
import org.apache.flink.runtime.rpc.exceptions.RpcRuntimeException;
import org.apache.flink.runtime.rpc.messages.CallAsync;
import org.apache.flink.runtime.rpc.messages.FencedMessage;
import org.apache.flink.runtime.rpc.messages.LocalFencedMessage;
import org.apache.flink.runtime.rpc.messages.RpcInvocation;
import org.apache.flink.runtime.rpc.messages.RunAsync;
import org.apache.flink.util.ExceptionUtils;
import org.apache.flink.util.FatalExitExceptionHandler;
import org.apache.flink.util.InstantiationUtil;
import org.apache.flink.util.MdcUtils;
import org.apache.flink.util.concurrent.ExecutorThreadFactory;
import org.apache.flink.util.concurrent.FutureUtils;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.annotation.Nullable;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;

import static org.apache.flink.runtime.concurrent.ClassLoadingUtils.runWithContextClassLoader;

/**
 * A gRPC-based {@link RpcServer}. Runs one {@link RpcEndpoint}: every message to it, whether it
 * comes from a gateway of the same {@link GRpcService} or over the network, is handled by the
 * endpoint's dedicated main thread, in arrival order.
 *
 * <p>The life cycle is the one flink-runtime relies on: calls are rejected until the endpoint is
 * started, {@code onStop} runs in the main thread, the endpoint keeps handling messages until the
 * future returned by {@code onStop} completes, and the termination future completes after that.
 */
public class GRpcServer implements RpcServer, GRpcGateway.Target {

    private static final Logger LOG = LoggerFactory.getLogger(GRpcServer.class);

    /** Life-cycle messages, handled in arrival order like every other message. */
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

    /** The serialized return value of an RPC. */
    static final class SerializedResult {
        final byte[] bytes;

        SerializedResult(byte[] bytes) {
            this.bytes = bytes;
        }
    }

    private final RpcEndpoint rpcEndpoint;
    private final GRpcService service;
    private final String address;
    private final Map<String, String> loggingContext;
    private final ClassLoader flinkClassLoader;
    private final MainThreadValidatorUtil mainThreadValidator;
    private final ScheduledThreadPoolExecutor mainThread;
    private final CompletableFuture<Void> terminationFuture = new CompletableFuture<>();
    private final AtomicBoolean stopped = new AtomicBoolean();

    /** Tells this endpoint apart from an earlier or later one with the same name. */
    private final String incarnation = Long.toHexString(ThreadLocalRandom.current().nextLong());

    private volatile boolean stopRequested;
    @Nullable private volatile Throwable terminationFailure;

    /** Only accessed by the main thread. */
    private State state = State.STOPPED;

    GRpcServer(
            RpcEndpoint rpcEndpoint,
            GRpcService service,
            String address,
            Map<String, String> loggingContext) {
        this.rpcEndpoint = rpcEndpoint;
        this.service = service;
        this.address = address;
        this.loggingContext = loggingContext;
        this.flinkClassLoader = service.getFlinkClassLoader();
        this.mainThreadValidator = new MainThreadValidatorUtil(rpcEndpoint);
        // the thread is only created once the first message arrives
        this.mainThread =
                new ScheduledThreadPoolExecutor(
                        1,
                        GRpcSystem.withFlinkClassLoader(
                                new ExecutorThreadFactory.Builder()
                                        .setPoolName(
                                                "flink-grpc-service-" + rpcEndpoint.getEndpointId())
                                        .setExceptionHandler(FatalExitExceptionHandler.INSTANCE)
                                        .build()));
        this.mainThread.setRemoveOnCancelPolicy(true);
        this.mainThread.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
    }

    public RpcEndpoint getRpcEndpoint() {
        return rpcEndpoint;
    }

    public String getEndpointId() {
        return rpcEndpoint.getEndpointId();
    }

    /** The name under which gateways of other services address this endpoint. */
    String getWireName() {
        return getEndpointId() + '#' + incarnation;
    }

    @Override
    public String getAddress() {
        return address;
    }

    @Override
    public String getHostname() {
        return service.getAddress();
    }

    @Override
    public CompletableFuture<Void> getTerminationFuture() {
        return terminationFuture;
    }

    // ------------------------------------------------------------------------
    //  RpcServer
    // ------------------------------------------------------------------------

    @Override
    public void start() {
        control(Control.START);
    }

    @Override
    public void stop() {
        control(Control.STOP);
    }

    @Override
    public void runAsync(Runnable runnable) {
        scheduleRunAsync(runnable, 0L);
    }

    @Override
    public void scheduleRunAsync(Runnable runnable, long delayMillis) {
        final long atTimeNanos =
                delayMillis == 0 ? 0 : System.nanoTime() + delayMillis * 1_000_000L;
        tell(selfMessage(new RunAsync(runnable, atTimeNanos)));
    }

    @Override
    @SuppressWarnings("unchecked")
    public <V> CompletableFuture<V> callAsync(Callable<V> callable, Duration callTimeout) {
        return (CompletableFuture<V>)
                GRpcService.withTimeout(
                        ask(selfMessage(new CallAsync(callable)), false), callTimeout);
    }

    /** A message the endpoint sends to itself carries the fencing token of that moment. */
    private Object selfMessage(Object message) {
        if (rpcEndpoint instanceof FencedRpcEndpoint) {
            return new LocalFencedMessage<>(
                    ((FencedRpcEndpoint<?>) rpcEndpoint).getFencingToken(), message);
        }
        return message;
    }

    // ------------------------------------------------------------------------
    //  Mailbox
    // ------------------------------------------------------------------------

    void control(Control control) {
        deliver(control, null, false);
    }

    @Override
    public boolean isLocal() {
        return true;
    }

    @Override
    public void tell(Object message) {
        deliver(message, null, false);
    }

    @Override
    public CompletableFuture<Object> ask(Object message, boolean serializeResult) {
        final CompletableFuture<Object> response = new CompletableFuture<>();
        deliver(
                message,
                (value, failure) -> {
                    if (failure != null) {
                        response.completeExceptionally(failure);
                    } else {
                        response.complete(value);
                    }
                },
                serializeResult);
        return response;
    }

    /**
     * Queues a message for the main thread.
     *
     * @param responder receives the result or the failure of an ask, null for fire-and-forget
     * @param serializeResult whether the responder gets the result as a {@link SerializedResult}
     */
    void deliver(
            Object message,
            @Nullable BiConsumer<Object, Throwable> responder,
            boolean serializeResult) {
        try {
            // a task which loses the race against the termination of the thread is cancelled
            // instead of rejected
            if (mainThread
                    .schedule(
                            () -> handle(message, responder, serializeResult),
                            0L,
                            TimeUnit.NANOSECONDS)
                    .isCancelled()) {
                deadLetter(message, responder);
            }
        } catch (RejectedExecutionException e) {
            deadLetter(message, responder);
        }
    }

    private void handle(
            Object message,
            @Nullable BiConsumer<Object, Throwable> responder,
            boolean serializeResult) {
        try (MdcUtils.MdcCloseable ignored = MdcUtils.withContext(loggingContext)) {
            if (stopRequested) {
                finishTermination();
                deadLetter(message, responder);
                return;
            }
            try {
                if (message instanceof Control) {
                    handleControl((Control) message);
                } else if (state == State.STARTED || state == State.TERMINATING) {
                    mainThreadValidator.enterMainThread();
                    try {
                        handleRpcMessage(message, responder, serializeResult);
                    } finally {
                        mainThreadValidator.exitMainThread();
                    }
                } else {
                    LOG.info(
                            "The rpc endpoint {} has not been started yet. Discarding message {} until processing is started.",
                            rpcEndpoint.getClass().getName(),
                            message);
                    respond(
                            responder,
                            null,
                            new EndpointNotStartedException(
                                    String.format(
                                            "Discard message %s, because the rpc endpoint %s has not been started yet.",
                                            message, address)));
                }
            } catch (Throwable t) {
                LOG.error("Error while handling message {} for {}.", message, address, t);
                ExceptionUtils.rethrowIfFatalErrorOrOOM(t);
                respond(responder, null, t);
            } finally {
                if (stopRequested) {
                    finishTermination();
                }
            }
        }
    }

    private void deadLetter(Object message, @Nullable BiConsumer<Object, Throwable> responder) {
        if (responder != null) {
            responder.accept(
                    null,
                    new RecipientUnreachableException("unknown", address, String.valueOf(message)));
        } else if (!(message instanceof Control)) {
            LOG.debug(
                    "Could not deliver message {} to {}: the endpoint has terminated.",
                    message,
                    address);
        }
    }

    private static void respond(
            @Nullable BiConsumer<Object, Throwable> responder,
            @Nullable Object value,
            @Nullable Throwable failure) {
        if (responder != null) {
            responder.accept(value, failure);
        }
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
                        runWithContextClassLoader(
                                rpcEndpoint::internalCallOnStart, flinkClassLoader);
                    } catch (Throwable t) {
                        requestStop(
                                new RpcException(
                                        String.format(
                                                "Could not start RpcEndpoint %s.",
                                                rpcEndpoint.getEndpointId()),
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
                    runWithContextClassLoader(rpcEndpoint::internalCallOnStop, flinkClassLoader);
        } catch (Throwable t) {
            onStopFuture =
                    FutureUtils.completedExceptionally(
                            new RpcException(
                                    String.format(
                                            "Failure while stopping RpcEndpoint %s.",
                                            rpcEndpoint.getEndpointId()),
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
                                rpcEndpoint.getEndpointId(), state, control)));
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
        // what is queued already is still run, and answered as undeliverable
        mainThread.shutdown();
        final Throwable failure = terminationFailure;
        service.runDetached(
                () -> {
                    if (failure == null) {
                        LOG.debug("The RpcEndpoint {} terminated successfully.", getEndpointId());
                        terminationFuture.complete(null);
                    } else {
                        LOG.info("The RpcEndpoint {} failed.", getEndpointId(), failure);
                        terminationFuture.completeExceptionally(failure);
                    }
                });
    }

    // ------------------------------------------------------------------------
    //  Messages
    // ------------------------------------------------------------------------

    private void handleRpcMessage(
            Object message,
            @Nullable BiConsumer<Object, Throwable> responder,
            boolean serializeResult) {
        if (!(rpcEndpoint instanceof FencedRpcEndpoint)) {
            dispatch(message, responder, serializeResult);
            return;
        }
        final Object expectedToken = ((FencedRpcEndpoint<?>) rpcEndpoint).getFencingToken();
        if (!(message instanceof FencedMessage)) {
            respond(
                    responder,
                    null,
                    new RpcRuntimeException(
                            String.format(
                                    "Unfenced message %s sent to fenced endpoint %s. All messages have to carry a fencing token.",
                                    message, address)));
        } else if (expectedToken == null) {
            respond(
                    responder,
                    null,
                    new FencingTokenException(
                            String.format(
                                    "Fencing token not set: Ignoring message %s sent to %s because the fencing token is null.",
                                    message, address)));
        } else if (Objects.equals(
                expectedToken, ((FencedMessage<?, ?>) message).getFencingToken())) {
            dispatch(((FencedMessage<?, ?>) message).getPayload(), responder, serializeResult);
        } else {
            LOG.debug(
                    "Fencing token mismatch: Ignoring message {} because its fencing token did not match the expected fencing token {}.",
                    message,
                    expectedToken);
            respond(
                    responder,
                    null,
                    new FencingTokenException(
                            "Fencing token mismatch: Ignoring message "
                                    + message
                                    + " because the fencing token "
                                    + ((FencedMessage<?, ?>) message).getFencingToken()
                                    + " did not match the expected fencing token "
                                    + expectedToken
                                    + '.'));
        }
    }

    private void dispatch(
            Object message,
            @Nullable BiConsumer<Object, Throwable> responder,
            boolean serializeResult) {
        if (message instanceof RunAsync) {
            handleRunAsync((RunAsync) message);
        } else if (message instanceof CallAsync) {
            handleCallAsync((CallAsync) message, responder);
        } else if (message instanceof RpcInvocation) {
            handleRpcInvocation((RpcInvocation) message, responder, serializeResult);
        } else {
            LOG.warn(
                    "Received message of unknown type {} with value {}. Dropping this message!",
                    message.getClass().getName(),
                    message);
            respond(
                    responder,
                    null,
                    new RpcRuntimeException("Received unknown message " + message + '.'));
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
            final Object delayed = selfMessage(new RunAsync(runAsync.getRunnable(), 0L));
            try {
                mainThread.schedule(
                        () -> handle(delayed, null, false), delayNanos, TimeUnit.NANOSECONDS);
            } catch (RejectedExecutionException e) {
                // the endpoint terminated; scheduled work is dropped
            }
        }
    }

    private void handleCallAsync(
            CallAsync callAsync, @Nullable BiConsumer<Object, Throwable> responder) {
        try {
            respond(
                    responder,
                    runWithContextClassLoader(
                            () -> callAsync.getCallable().call(), flinkClassLoader),
                    null);
        } catch (Throwable t) {
            respond(responder, null, t);
        }
    }

    private void handleRpcInvocation(
            RpcInvocation rpcInvocation,
            @Nullable BiConsumer<Object, Throwable> responder,
            boolean serializeResult) {
        final Method rpcMethod;
        try {
            rpcMethod =
                    rpcEndpoint
                            .getClass()
                            .getMethod(
                                    rpcInvocation.getMethodName(),
                                    rpcInvocation.getParameterTypes());
        } catch (NoSuchMethodException e) {
            LOG.error("Could not find rpc method for rpc invocation.", e);
            respond(
                    responder,
                    null,
                    new RpcConnectionException("Could not find rpc method for rpc invocation.", e));
            return;
        }

        try {
            // this supports declaration of anonymous classes
            rpcMethod.setAccessible(true);

            if (rpcMethod.getReturnType().equals(Void.TYPE)) {
                // No return value to send back
                runWithContextClassLoader(
                        () -> rpcMethod.invoke(rpcEndpoint, rpcInvocation.getArgs()),
                        flinkClassLoader);
                return;
            }
            final Object result;
            try {
                result =
                        runWithContextClassLoader(
                                () -> rpcMethod.invoke(rpcEndpoint, rpcInvocation.getArgs()),
                                flinkClassLoader);
            } catch (InvocationTargetException e) {
                LOG.debug("Reporting back error thrown in remote procedure {}", rpcMethod, e);
                respond(responder, null, e.getTargetException());
                return;
            }

            final String methodName = rpcMethod.getName();
            if (result instanceof CompletableFuture) {
                FutureUtils.assertNoException(
                        ((CompletableFuture<?>) result)
                                .handle(
                                        (value, failure) -> {
                                            if (failure != null) {
                                                respond(responder, null, failure);
                                            } else {
                                                respondResult(
                                                        responder,
                                                        value,
                                                        methodName,
                                                        serializeResult);
                                            }
                                            return null;
                                        }));
            } else {
                respondResult(responder, result, methodName, serializeResult);
            }
        } catch (Throwable t) {
            LOG.error("Error while executing remote procedure call {}.", rpcMethod, t);
            respond(responder, null, t);
        }
    }

    private void respondResult(
            @Nullable BiConsumer<Object, Throwable> responder,
            @Nullable Object value,
            String methodName,
            boolean serialize) {
        if (!serialize) {
            respond(responder, value, null);
            return;
        }
        final byte[] bytes;
        try {
            bytes = InstantiationUtil.serializeObject(value);
        } catch (IOException e) {
            respond(
                    responder,
                    null,
                    new RpcException(
                            "Failed to serialize the result for RPC call : " + methodName + '.',
                            e));
            return;
        }
        final long maximumFramesize = service.getMaximumFramesize();
        if (bytes.length > maximumFramesize) {
            respond(
                    responder,
                    null,
                    new RpcException(
                            "The method "
                                    + methodName
                                    + "'s result size "
                                    + bytes.length
                                    + " exceeds the maximum size "
                                    + maximumFramesize
                                    + " ."));
        } else {
            respond(responder, new SerializedResult(bytes), null);
        }
    }
}
