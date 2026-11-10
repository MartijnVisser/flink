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

import org.apache.flink.configuration.RpcOptions;
import org.apache.flink.runtime.rpc.FencedRpcGateway;
import org.apache.flink.runtime.rpc.Local;
import org.apache.flink.runtime.rpc.MainThreadExecutable;
import org.apache.flink.runtime.rpc.RpcGateway;
import org.apache.flink.runtime.rpc.RpcGatewayUtils;
import org.apache.flink.runtime.rpc.RpcServer;
import org.apache.flink.runtime.rpc.StartStoppable;
import org.apache.flink.runtime.rpc.exceptions.RecipientUnreachableException;
import org.apache.flink.runtime.rpc.exceptions.RpcException;
import org.apache.flink.runtime.rpc.messages.CallAsync;
import org.apache.flink.runtime.rpc.messages.LocalFencedMessage;
import org.apache.flink.runtime.rpc.messages.LocalRpcInvocation;
import org.apache.flink.runtime.rpc.messages.RemoteFencedMessage;
import org.apache.flink.runtime.rpc.messages.RemoteRpcInvocation;
import org.apache.flink.runtime.rpc.messages.RpcInvocation;
import org.apache.flink.runtime.rpc.messages.RunAsync;
import org.apache.flink.util.ExceptionUtils;

import javax.annotation.Nullable;

import java.io.IOException;
import java.io.Serializable;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.time.Duration;
import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

import static org.apache.flink.runtime.concurrent.ClassLoadingUtils.guardCompletionWithContextClassLoader;
import static org.apache.flink.util.Preconditions.checkArgument;
import static org.apache.flink.util.Preconditions.checkNotNull;

/**
 * Turns calls on a gateway proxy into messages to an {@link RpcTarget}. Methods returning void are
 * sent without a response; all others are asks that fail after the call's timeout.
 */
class NettyInvocationHandler implements InvocationHandler, NettyBasedEndpoint, RpcServer {

    private final String address;
    private final String hostname;
    private final RpcTarget target;
    private final Duration timeout;
    private final boolean forceInvocationSerialization;
    private final boolean captureAskCallStack;
    private final ClassLoader flinkClassLoader;

    /** Set for the proxy of an endpoint of this RPC service. */
    @Nullable private final CompletableFuture<Void> terminationFuture;

    /** Set for gateways to fenced endpoints; every message then carries the token. */
    @Nullable private final Supplier<? extends Serializable> fencingTokenSupplier;

    NettyInvocationHandler(
            String address,
            String hostname,
            RpcTarget target,
            NettyRpcConfiguration configuration,
            ClassLoader flinkClassLoader,
            @Nullable CompletableFuture<Void> terminationFuture,
            @Nullable Supplier<? extends Serializable> fencingTokenSupplier) {
        this.address = checkNotNull(address);
        this.hostname = checkNotNull(hostname);
        this.target = checkNotNull(target);
        this.timeout = configuration.askTimeout;
        this.forceInvocationSerialization = configuration.forceInvocationSerialization;
        this.captureAskCallStack = configuration.captureAskCallStack;
        this.flinkClassLoader = flinkClassLoader;
        this.terminationFuture = terminationFuture;
        this.fencingTokenSupplier = fencingTokenSupplier;
    }

    @Override
    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
        final Class<?> declaringClass = method.getDeclaringClass();
        if (declaringClass.equals(FencedRpcGateway.class)) {
            if (fencingTokenSupplier == null) {
                throw new UnsupportedOperationException(
                        "InvocationHandler does not support the call FencedRpcGateway#"
                                + method.getName()
                                + ". This indicates that you retrieved a FencedRpcGateway without specifying a "
                                + "fencing token. Please use RpcService#connect(RpcService, F, Time) with F being the fencing token to "
                                + "retrieve a properly FencedRpcGateway.");
            }
            return fencingTokenSupplier.get();
        } else if (declaringClass.equals(NettyBasedEndpoint.class)
                || declaringClass.equals(Object.class)
                || declaringClass.equals(RpcGateway.class)
                || declaringClass.equals(StartStoppable.class)
                || declaringClass.equals(MainThreadExecutable.class)
                || declaringClass.equals(RpcServer.class)) {
            try {
                return method.invoke(this, args);
            } catch (InvocationTargetException e) {
                throw e.getTargetException();
            }
        } else {
            return invokeRpc(method, args);
        }
    }

    @Override
    public EndpointActor getActor() {
        return ((LocalTarget) target).getActor();
    }

    @Override
    public void runAsync(Runnable runnable) {
        scheduleRunAsync(runnable, 0L);
    }

    @Override
    public void scheduleRunAsync(Runnable runnable, long delayMillis) {
        checkNotNull(runnable, "runnable");
        checkArgument(delayMillis >= 0, "delay must be zero or greater");
        checkLocal("Runnable");
        final long atTimeNanos =
                delayMillis == 0 ? 0 : System.nanoTime() + (delayMillis * 1_000_000);
        tell(new RunAsync(runnable, atTimeNanos));
    }

    @Override
    @SuppressWarnings("unchecked")
    public <V> CompletableFuture<V> callAsync(Callable<V> callable, Duration callTimeout) {
        checkLocal("Callable");
        return (CompletableFuture<V>) ask(new CallAsync(callable), callTimeout);
    }

    private void checkLocal(String what) {
        if (!target.isLocal()) {
            throw new RuntimeException(
                    "Trying to send a "
                            + what
                            + " to a remote endpoint at "
                            + address
                            + ". This is not supported.");
        }
    }

    @Override
    public void start() {
        getActor().control(EndpointActor.Control.START);
    }

    @Override
    public void stop() {
        getActor().control(EndpointActor.Control.STOP);
    }

    @Override
    public String getAddress() {
        return address;
    }

    @Override
    public String getHostname() {
        return hostname;
    }

    @Override
    public CompletableFuture<Void> getTerminationFuture() {
        return terminationFuture;
    }

    private Object invokeRpc(Method method, Object[] args) throws Exception {
        final String methodName = method.getName();
        final Class<?>[] parameterTypes = method.getParameterTypes();
        final boolean isLocalRpcInvocation = method.getAnnotation(Local.class) != null;
        final Duration futureTimeout =
                RpcGatewayUtils.extractRpcTimeout(method.getParameterAnnotations(), args, timeout);

        final String declaringClassName = method.getDeclaringClass().getSimpleName();
        final RpcInvocation rpcInvocation;
        if (target.isLocal() && (!forceInvocationSerialization || isLocalRpcInvocation)) {
            rpcInvocation =
                    new LocalRpcInvocation(declaringClassName, methodName, parameterTypes, args);
        } else {
            rpcInvocation =
                    new RemoteRpcInvocation(declaringClassName, methodName, parameterTypes, args);
        }

        final Class<?> returnType = method.getReturnType();
        if (Objects.equals(returnType, Void.TYPE)) {
            tell(rpcInvocation);
            return null;
        }

        final Throwable callStackCapture = captureAskCallStack ? new Throwable() : null;
        final CompletableFuture<Object> completableFuture = new CompletableFuture<>();
        ask(rpcInvocation, futureTimeout)
                .thenApply(value -> deserializeValueIfNeeded(value, method))
                .whenComplete(
                        (value, failure) -> {
                            if (failure != null) {
                                completableFuture.completeExceptionally(
                                        resolveTimeoutException(
                                                ExceptionUtils.stripCompletionException(failure),
                                                callStackCapture,
                                                rpcInvocation));
                            } else {
                                completableFuture.complete(value);
                            }
                        });

        if (Objects.equals(returnType, CompletableFuture.class)) {
            return completableFuture;
        }
        try {
            return completableFuture.get(futureTimeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (ExecutionException ee) {
            throw new RpcException(
                    "Failure while obtaining synchronous RPC result.",
                    ExceptionUtils.stripExecutionException(ee));
        }
    }

    private void tell(Object message) {
        target.tell(fence(message));
    }

    private CompletableFuture<?> ask(Object message, Duration askTimeout) {
        return guardCompletionWithContextClassLoader(
                target.ask(fence(message), askTimeout), flinkClassLoader);
    }

    private Object fence(Object message) {
        if (fencingTokenSupplier == null) {
            return message;
        } else if (target.isLocal()) {
            return new LocalFencedMessage<>(fencingTokenSupplier.get(), message);
        } else if (message instanceof Serializable) {
            return new RemoteFencedMessage<>(fencingTokenSupplier.get(), (Serializable) message);
        } else {
            throw new RuntimeException(
                    "Trying to send a non-serializable message "
                            + message
                            + " to a remote "
                            + "RpcEndpoint. Please make sure that the message implements java.io.Serializable.");
        }
    }

    private Object deserializeValueIfNeeded(Object value, Method method) {
        if (!(value instanceof SerializedResult)) {
            return value;
        }
        try {
            return ((SerializedResult) value).deserialize(flinkClassLoader);
        } catch (IOException | ClassNotFoundException e) {
            throw new CompletionException(
                    new RpcException(
                            "Could not deserialize the serialized payload of RPC method : "
                                    + method.getName(),
                            e));
        }
    }

    private Throwable resolveTimeoutException(
            Throwable exception,
            @Nullable Throwable callStackCapture,
            RpcInvocation rpcInvocation) {
        final Exception newException;
        if (exception instanceof AskTimeoutException) {
            newException =
                    new TimeoutException(
                            String.format(
                                    "Invocation of [%s] at recipient [%s] timed out. This is usually caused by: 1) The recipient "
                                            + "needs more time for responding, due to problems like slow machines or network jitters. "
                                            + "In that case, you can try to increase %s. 2) The recipient is not reachable any more "
                                            + "without the connection having been closed.",
                                    rpcInvocation, address, RpcOptions.ASK_TIMEOUT_DURATION.key()));
            newException.initCause(exception);
        } else if (exception instanceof RecipientUnreachableException) {
            newException = (RecipientUnreachableException) exception;
        } else {
            return exception;
        }
        if (callStackCapture != null) {
            final StackTraceElement[] stackTrace = callStackCapture.getStackTrace();
            newException.setStackTrace(Arrays.copyOfRange(stackTrace, 3, stackTrace.length));
        }
        return newException;
    }
}
