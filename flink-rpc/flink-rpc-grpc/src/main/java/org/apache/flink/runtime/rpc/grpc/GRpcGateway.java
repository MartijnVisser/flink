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

import org.apache.flink.configuration.RpcOptions;
import org.apache.flink.runtime.rpc.FencedRpcGateway;
import org.apache.flink.runtime.rpc.Local;
import org.apache.flink.runtime.rpc.RpcGateway;
import org.apache.flink.runtime.rpc.RpcGatewayUtils;
import org.apache.flink.runtime.rpc.exceptions.RecipientUnreachableException;
import org.apache.flink.runtime.rpc.exceptions.RpcException;
import org.apache.flink.runtime.rpc.exceptions.RpcRuntimeException;
import org.apache.flink.runtime.rpc.messages.LocalFencedMessage;
import org.apache.flink.runtime.rpc.messages.LocalRpcInvocation;
import org.apache.flink.runtime.rpc.messages.RemoteFencedMessage;
import org.apache.flink.runtime.rpc.messages.RemoteRpcInvocation;
import org.apache.flink.runtime.rpc.messages.RpcInvocation;
import org.apache.flink.util.ExceptionUtils;
import org.apache.flink.util.InstantiationUtil;

import javax.annotation.Nullable;

import java.io.IOException;
import java.io.Serializable;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.time.Duration;
import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

import static org.apache.flink.runtime.concurrent.ClassLoadingUtils.guardCompletionWithContextClassLoader;

/**
 * A gRPC-based {@link RpcGateway}. Turns calls on a gateway proxy into messages to a {@link
 * Target}: methods returning void are sent without a response, all others are asks that fail after
 * the call's timeout.
 */
public class GRpcGateway implements RpcGateway, InvocationHandler {

    /** Where a gateway sends its messages: an endpoint of the same RPC service, or a remote one. */
    interface Target {
        boolean isLocal();

        void tell(Object message);

        /**
         * The future completes with the response, which is a {@link GRpcServer.SerializedResult} if
         * the target is remote or {@code serializeResult} is set.
         */
        CompletableFuture<Object> ask(Object message, boolean serializeResult);
    }

    private final String address;
    private final String hostname;
    private final Target target;

    /** Set for gateways to fenced endpoints; every message then carries the token. */
    @Nullable private final Supplier<? extends Serializable> fencingTokenSupplier;

    private final Duration timeout;
    private final boolean forceRpcInvocationSerialization;
    private final boolean captureAskCallStack;
    private final ClassLoader flinkClassLoader;

    GRpcGateway(
            String address,
            String hostname,
            Target target,
            @Nullable Supplier<? extends Serializable> fencingTokenSupplier,
            Duration timeout,
            boolean forceRpcInvocationSerialization,
            boolean captureAskCallStack,
            ClassLoader flinkClassLoader) {
        this.address = address;
        this.hostname = hostname;
        this.target = target;
        this.fencingTokenSupplier = fencingTokenSupplier;
        this.timeout = timeout;
        this.forceRpcInvocationSerialization = forceRpcInvocationSerialization;
        this.captureAskCallStack = captureAskCallStack;
        this.flinkClassLoader = flinkClassLoader;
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
    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
        final Class<?> declaringClass = method.getDeclaringClass();

        if (declaringClass.equals(FencedRpcGateway.class)) {
            if (fencingTokenSupplier == null) {
                throw new UnsupportedOperationException(
                        "This gateway was retrieved without a fencing token and does not support FencedRpcGateway#"
                                + method.getName()
                                + ".");
            }
            return fencingTokenSupplier.get();
        } else if (declaringClass.equals(Object.class) || declaringClass.equals(RpcGateway.class)) {
            try {
                return method.invoke(this, args);
            } catch (InvocationTargetException e) {
                throw e.getTargetException();
            }
        } else {
            return invokeRpc(method, args);
        }
    }

    /**
     * Invokes a RPC method by sending the RPC invocation details to the rpc endpoint.
     *
     * @param method to call
     * @param args of the method call
     * @return result of the RPC; the result future is completed with a {@link TimeoutException} if
     *     the requests times out; if the recipient is not reachable, then the result future is
     *     completed with a {@link RecipientUnreachableException}.
     * @throws Exception if the RPC invocation fails
     */
    private Object invokeRpc(Method method, Object[] args) throws Exception {
        final String methodName = method.getName();
        final Class<?>[] parameterTypes = method.getParameterTypes();
        final String declaringClassName = method.getDeclaringClass().getSimpleName();
        final Duration futureTimeout =
                RpcGatewayUtils.extractRpcTimeout(method.getParameterAnnotations(), args, timeout);
        final boolean byReference =
                target.isLocal()
                        && (!forceRpcInvocationSerialization
                                || method.getAnnotation(Local.class) != null);

        final RpcInvocation rpcInvocation;
        if (byReference) {
            rpcInvocation =
                    new LocalRpcInvocation(declaringClassName, methodName, parameterTypes, args);
        } else {
            final RemoteRpcInvocation remoteRpcInvocation =
                    new RemoteRpcInvocation(declaringClassName, methodName, parameterTypes, args);
            // a local endpoint gets a copy when serialization is forced
            rpcInvocation = target.isLocal() ? copy(remoteRpcInvocation) : remoteRpcInvocation;
        }

        if (Objects.equals(method.getReturnType(), Void.TYPE)) {
            target.tell(fence(rpcInvocation));
            return null;
        }

        // Capture the call stack. It is significantly faster to do that via an exception than
        // via Thread.getStackTrace(), because exceptions lazily initialize the stack trace,
        // initially only capture a lightweight native pointer, and convert that into the stack
        // trace lazily when needed.
        final Throwable callStackCapture = captureAskCallStack ? new Throwable() : null;

        final CompletableFuture<Object> completableFuture = new CompletableFuture<>();
        guardCompletionWithContextClassLoader(
                        GRpcService.withTimeout(
                                target.ask(fence(rpcInvocation), !byReference), futureTimeout),
                        flinkClassLoader)
                .thenApply(value -> deserializeValueIfNeeded(value, methodName))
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

        if (Objects.equals(method.getReturnType(), CompletableFuture.class)) {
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

    private RemoteRpcInvocation copy(RemoteRpcInvocation rpcInvocation) {
        try {
            return InstantiationUtil.clone(rpcInvocation, flinkClassLoader);
        } catch (IOException | ClassNotFoundException e) {
            throw new RpcRuntimeException(
                    "Could not serialize " + rpcInvocation + " sent to " + address + '.', e);
        }
    }

    private Object fence(Object message) {
        if (fencingTokenSupplier == null) {
            return message;
        } else if (target.isLocal()) {
            return new LocalFencedMessage<>(fencingTokenSupplier.get(), message);
        } else {
            return new RemoteFencedMessage<>(fencingTokenSupplier.get(), (Serializable) message);
        }
    }

    private Object deserializeValueIfNeeded(Object value, String methodName) {
        if (!(value instanceof GRpcServer.SerializedResult)) {
            return value;
        }
        try {
            return InstantiationUtil.deserializeObject(
                    ((GRpcServer.SerializedResult) value).bytes, flinkClassLoader);
        } catch (IOException | ClassNotFoundException e) {
            throw new CompletionException(
                    new RpcException(
                            "Could not deserialize the serialized payload of RPC method : "
                                    + methodName,
                            e));
        }
    }

    private Throwable resolveTimeoutException(
            Throwable exception,
            @Nullable Throwable callStackCapture,
            RpcInvocation rpcInvocation) {
        final Exception newException;
        if (exception instanceof GRpcService.AskTimeoutException) {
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
            // remove the stack frames coming from the proxy interface invocation
            final StackTraceElement[] stackTrace = callStackCapture.getStackTrace();
            newException.setStackTrace(Arrays.copyOfRange(stackTrace, 3, stackTrace.length));
        }
        return newException;
    }
}
