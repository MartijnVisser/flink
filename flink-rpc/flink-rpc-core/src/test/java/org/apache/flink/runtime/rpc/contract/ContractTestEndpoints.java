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

package org.apache.flink.runtime.rpc.contract;

import org.apache.flink.core.testutils.OneShotLatch;
import org.apache.flink.runtime.concurrent.ComponentMainThreadExecutor;
import org.apache.flink.runtime.rpc.FencedRpcEndpoint;
import org.apache.flink.runtime.rpc.FencedRpcGateway;
import org.apache.flink.runtime.rpc.Local;
import org.apache.flink.runtime.rpc.RpcEndpoint;
import org.apache.flink.runtime.rpc.RpcGateway;
import org.apache.flink.runtime.rpc.RpcService;
import org.apache.flink.runtime.rpc.RpcTimeout;
import org.apache.flink.runtime.rpc.exceptions.RpcException;
import org.apache.flink.util.ExceptionUtils;
import org.apache.flink.util.FlinkException;
import org.apache.flink.util.FlinkRuntimeException;
import org.apache.flink.util.SerializedValue;
import org.apache.flink.util.concurrent.FutureUtils;

import org.slf4j.MDC;

import javax.annotation.Nullable;

import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.io.Serializable;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * Gateways and endpoints used by the {@link RpcContractTestSuite}.
 *
 * <p>All types are public so that an RPC implementation can combine the gateway interfaces with its
 * own interfaces in one proxy and can invoke the endpoint methods reflectively without relying on
 * {@code setAccessible}.
 */
public final class ContractTestEndpoints {

    // ------------------------------------------------------------------------
    //  Bases exposing the protected main thread API of the endpoint
    // ------------------------------------------------------------------------

    /** The protected main thread methods of an endpoint, exposed to the tests. */
    public interface MainThreadAccess {
        void runInMainThread(Runnable runnable);

        <V> CompletableFuture<V> callInMainThread(Callable<V> callable, Duration timeout);

        void scheduleInMainThread(Runnable runnable, Duration delay);

        ComponentMainThreadExecutor mainThreadExecutor();
    }

    /** Endpoint base which exposes the protected main thread methods to the tests. */
    public abstract static class TestEndpoint extends RpcEndpoint implements MainThreadAccess {

        protected TestEndpoint(RpcService rpcService) {
            super(rpcService);
        }

        protected TestEndpoint(RpcService rpcService, String endpointId) {
            super(rpcService, endpointId);
        }

        @Override
        public void runInMainThread(Runnable runnable) {
            runAsync(runnable);
        }

        @Override
        public <V> CompletableFuture<V> callInMainThread(Callable<V> callable, Duration timeout) {
            return callAsync(callable, timeout);
        }

        @Override
        public void scheduleInMainThread(Runnable runnable, Duration delay) {
            scheduleRunAsync(runnable, delay);
        }

        @Override
        public ComponentMainThreadExecutor mainThreadExecutor() {
            return getMainThreadExecutor();
        }
    }

    /** Fenced endpoint base which exposes the protected main thread methods to the tests. */
    public abstract static class FencedTestEndpoint extends FencedRpcEndpoint<UUID>
            implements MainThreadAccess {

        protected FencedTestEndpoint(RpcService rpcService, UUID fencingToken) {
            super(rpcService, fencingToken);
        }

        protected FencedTestEndpoint(RpcService rpcService, String endpointId, UUID fencingToken) {
            super(rpcService, endpointId, fencingToken);
        }

        @Override
        public void runInMainThread(Runnable runnable) {
            runAsync(runnable);
        }

        @Override
        public <V> CompletableFuture<V> callInMainThread(Callable<V> callable, Duration timeout) {
            return callAsync(callable, timeout);
        }

        @Override
        public void scheduleInMainThread(Runnable runnable, Duration delay) {
            scheduleRunAsync(runnable, delay);
        }

        @Override
        public ComponentMainThreadExecutor mainThreadExecutor() {
            return getMainThreadExecutor();
        }
    }

    // ------------------------------------------------------------------------
    //  Plain value endpoints
    // ------------------------------------------------------------------------

    /** Gateway returning a value. */
    public interface ValueGateway extends RpcGateway {
        CompletableFuture<Integer> foobar();
    }

    /** Gateway extending {@link ValueGateway}. */
    public interface ExtendedGateway extends ValueGateway {
        CompletableFuture<Integer> barfoo();
    }

    /** Gateway unrelated to {@link ValueGateway}. */
    public interface DifferentGateway extends RpcGateway {
        CompletableFuture<String> foo();
    }

    /** Gateway which no test endpoint implements. */
    public interface WrongGateway extends RpcGateway {
        CompletableFuture<Boolean> barfoo();

        void tell(String message);
    }

    /** Endpoint returning a value. */
    public static class ValueEndpoint extends TestEndpoint implements ValueGateway {

        private volatile int value;

        public ValueEndpoint(RpcService rpcService, int value) {
            super(rpcService);
            this.value = value;
        }

        public ValueEndpoint(RpcService rpcService, String endpointId, int value) {
            super(rpcService, endpointId);
            this.value = value;
        }

        @Override
        public CompletableFuture<Integer> foobar() {
            return CompletableFuture.completedFuture(value);
        }

        public void setValue(int value) {
            this.value = value;
        }
    }

    /** Endpoint implementing several gateways through inheritance. */
    public static class ExtendedEndpoint extends ValueEndpoint
            implements ExtendedGateway, DifferentGateway {

        private final int barfooValue;

        private final String fooString;

        public ExtendedEndpoint(
                RpcService rpcService, int foobarValue, int barfooValue, String fooString) {
            super(rpcService, foobarValue);
            this.barfooValue = barfooValue;
            this.fooString = fooString;
        }

        @Override
        public CompletableFuture<Integer> barfoo() {
            return CompletableFuture.completedFuture(barfooValue);
        }

        @Override
        public CompletableFuture<String> foo() {
            return CompletableFuture.completedFuture(fooString);
        }
    }

    /** Endpoint without RPC methods. */
    public static class SimpleEndpoint extends TestEndpoint implements RpcGateway {

        public SimpleEndpoint(RpcService rpcService) {
            super(rpcService);
        }

        public SimpleEndpoint(RpcService rpcService, String endpointId) {
            super(rpcService, endpointId);
        }
    }

    /** Gateway responding with null. */
    public interface NullRespondingGateway extends ValueGateway {
        Integer synchronousFoobar();
    }

    /** Endpoint responding with null. */
    public static class NullRespondingEndpoint extends TestEndpoint
            implements NullRespondingGateway {

        public NullRespondingEndpoint(RpcService rpcService) {
            super(rpcService);
        }

        @Override
        public CompletableFuture<Integer> foobar() {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public Integer synchronousFoobar() {
            return null;
        }
    }

    /** Gateway responding with a {@link SerializedValue}. */
    public interface SerializedValueGateway extends RpcGateway {
        CompletableFuture<SerializedValue<String>> getSerializedValue();

        SerializedValue<String> getSerializedValueSynchronously();
    }

    /** Endpoint responding with a {@link SerializedValue}. */
    public static class SerializedValueEndpoint extends TestEndpoint
            implements SerializedValueGateway {

        public static final SerializedValue<String> SERIALIZED_VALUE;

        static {
            try {
                SERIALIZED_VALUE = new SerializedValue<>("string-value");
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        public SerializedValueEndpoint(RpcService rpcService) {
            super(rpcService);
        }

        @Override
        public CompletableFuture<SerializedValue<String>> getSerializedValue() {
            return CompletableFuture.completedFuture(SERIALIZED_VALUE);
        }

        @Override
        public SerializedValue<String> getSerializedValueSynchronously() {
            return SERIALIZED_VALUE;
        }
    }

    // ------------------------------------------------------------------------
    //  Argument and result transfer
    // ------------------------------------------------------------------------

    /** Gateway receiving and returning arbitrary objects. */
    public interface TransferGateway extends RpcGateway {
        CompletableFuture<Void> accept(Object object) throws IOException;

        @Local
        CompletableFuture<Void> acceptLocal(Object object) throws IOException;

        void send(Object object);

        CompletableFuture<Object> echo(Object object);
    }

    /** Endpoint recording the objects it receives. */
    public static class TransferEndpoint extends TestEndpoint implements TransferGateway {

        private final LinkedBlockingQueue<Object> received = new LinkedBlockingQueue<>();

        public TransferEndpoint(RpcService rpcService) {
            super(rpcService);
        }

        public TransferEndpoint(RpcService rpcService, String endpointId) {
            super(rpcService, endpointId);
        }

        @Override
        public CompletableFuture<Void> accept(Object object) {
            received.add(object);
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<Void> acceptLocal(Object object) {
            received.add(object);
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public void send(Object object) {
            received.add(object);
        }

        @Override
        public CompletableFuture<Object> echo(Object object) {
            return CompletableFuture.completedFuture(object);
        }

        public LinkedBlockingQueue<Object> getReceived() {
            return received;
        }
    }

    /** Argument which cannot be serialized. */
    public static class NonSerializableObject {
        private final Object object = new Object();
        private final int value;

        public NonSerializableObject(int value) {
            this.value = value;
        }

        @Override
        public boolean equals(Object obj) {
            return obj instanceof NonSerializableObject
                    && value == ((NonSerializableObject) obj).value;
        }

        @Override
        public int hashCode() {
            return value * 41 + (object == null ? 0 : 1);
        }
    }

    /** Argument which can be serialized. */
    public static class SerializablePayload implements Serializable {
        private static final long serialVersionUID = 1L;

        private final int value;

        public SerializablePayload(int value) {
            this.value = value;
        }

        @Override
        public boolean equals(Object obj) {
            return obj instanceof SerializablePayload && value == ((SerializablePayload) obj).value;
        }

        @Override
        public int hashCode() {
            return value;
        }
    }

    // ------------------------------------------------------------------------
    //  Failures
    // ------------------------------------------------------------------------

    /** Unchecked exception thrown by RPC methods. */
    public static class ContractTestRuntimeException extends FlinkRuntimeException {
        private static final long serialVersionUID = 1L;

        public ContractTestRuntimeException(String message) {
            super(message);
        }
    }

    /** Checked exception with which RPC result futures are failed. */
    public static class ContractTestException extends FlinkException {
        private static final long serialVersionUID = 1L;

        public ContractTestException(String message) {
            super(message);
        }
    }

    /** Exception which cannot be serialized. */
    public static class NonSerializableException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        private final Object notSerializable = new Object();

        public NonSerializableException(String message) {
            super(message);
        }

        public Object getNotSerializable() {
            return notSerializable;
        }
    }

    /** Result which fails its deserialization. */
    public static class DeserializationFailingObject implements Serializable {
        private static final long serialVersionUID = 1L;

        private void readObject(ObjectInputStream in) throws ClassNotFoundException, IOException {
            throw new ClassNotFoundException("test exception");
        }
    }

    /** Gateway whose calls fail. */
    public interface FailingGateway extends RpcGateway {
        CompletableFuture<Integer> throwing();

        CompletableFuture<Integer> failingFuture();

        Integer throwingSynchronously() throws RpcException;

        CompletableFuture<Integer> throwingNonSerializable(@RpcTimeout Duration timeout);

        CompletableFuture<Object> nonSerializableResult(@RpcTimeout Duration timeout);

        CompletableFuture<DeserializationFailingObject> undeserializableResult();

        CompletableFuture<Integer> healthy();
    }

    /** Endpoint whose calls fail. */
    public static class FailingEndpoint extends TestEndpoint implements FailingGateway {

        public static final String THROWN_MESSAGE = "my super specific test exception";
        public static final String FUTURE_MESSAGE = "some test";

        public FailingEndpoint(RpcService rpcService) {
            super(rpcService);
        }

        @Override
        public CompletableFuture<Integer> throwing() {
            throw new ContractTestRuntimeException(THROWN_MESSAGE);
        }

        @Override
        public CompletableFuture<Integer> failingFuture() {
            final CompletableFuture<Integer> future = new CompletableFuture<>();
            // complete the future after the RPC method returned and from a foreign thread
            getRpcService()
                    .getScheduledExecutor()
                    .schedule(
                            () ->
                                    future.completeExceptionally(
                                            new ContractTestException(FUTURE_MESSAGE)),
                            10L,
                            TimeUnit.MILLISECONDS);
            return future;
        }

        @Override
        public Integer throwingSynchronously() {
            throw new ContractTestRuntimeException(THROWN_MESSAGE);
        }

        @Override
        public CompletableFuture<Integer> throwingNonSerializable(Duration timeout) {
            throw new NonSerializableException(THROWN_MESSAGE);
        }

        @Override
        public CompletableFuture<Object> nonSerializableResult(Duration timeout) {
            return CompletableFuture.completedFuture(new NonSerializableObject(1));
        }

        @Override
        public CompletableFuture<DeserializationFailingObject> undeserializableResult() {
            return CompletableFuture.completedFuture(new DeserializationFailingObject());
        }

        @Override
        public CompletableFuture<Integer> healthy() {
            return CompletableFuture.completedFuture(1);
        }
    }

    // ------------------------------------------------------------------------
    //  Ordering
    // ------------------------------------------------------------------------

    /** Gateway receiving numbered calls. */
    public interface SequenceGateway extends RpcGateway {
        void tellSequence(int sender, int sequenceNumber);

        CompletableFuture<Integer> askSequence(int sender, int sequenceNumber);
    }

    /** Endpoint recording the arrival order of numbered calls per sender. */
    public static class SequenceEndpoint extends TestEndpoint implements SequenceGateway {

        private final Object lock = new Object();

        private final Map<Integer, List<Integer>> arrivals = new HashMap<>();

        private final int expectedCalls;

        private final CompletableFuture<Void> allReceived = new CompletableFuture<>();

        private int receivedCalls;

        public SequenceEndpoint(RpcService rpcService, int expectedCalls) {
            super(rpcService);
            this.expectedCalls = expectedCalls;
        }

        public SequenceEndpoint(RpcService rpcService, String endpointId, int expectedCalls) {
            super(rpcService, endpointId);
            this.expectedCalls = expectedCalls;
        }

        @Override
        public void tellSequence(int sender, int sequenceNumber) {
            arrived(sender, sequenceNumber);
        }

        @Override
        public CompletableFuture<Integer> askSequence(int sender, int sequenceNumber) {
            arrived(sender, sequenceNumber);
            return CompletableFuture.completedFuture(sequenceNumber);
        }

        private void arrived(int sender, int sequenceNumber) {
            final boolean complete;
            synchronized (lock) {
                arrivals.computeIfAbsent(sender, ignored -> new ArrayList<>()).add(sequenceNumber);
                complete = ++receivedCalls == expectedCalls;
            }
            if (complete) {
                allReceived.complete(null);
            }
        }

        public CompletableFuture<Void> getAllReceived() {
            return allReceived;
        }

        public List<Integer> getArrivals(int sender) {
            synchronized (lock) {
                return new ArrayList<>(arrivals.getOrDefault(sender, new ArrayList<>()));
            }
        }

        public int getReceivedCalls() {
            synchronized (lock) {
                return receivedCalls;
            }
        }
    }

    // ------------------------------------------------------------------------
    //  Main thread
    // ------------------------------------------------------------------------

    /** Detects executions outside the main thread and overlapping executions. */
    public static final class ExecutionGuard {

        private final Runnable mainThreadCheck;

        private final AtomicInteger inside = new AtomicInteger();

        private final AtomicInteger executions = new AtomicInteger();

        private final AtomicReference<Throwable> violation = new AtomicReference<>();

        public ExecutionGuard(Runnable mainThreadCheck) {
            this.mainThreadCheck = mainThreadCheck;
        }

        public void execute() {
            try {
                mainThreadCheck.run();
            } catch (Throwable t) {
                violation.compareAndSet(null, t);
            }
            if (inside.getAndIncrement() != 0) {
                violation.compareAndSet(null, new IllegalStateException("Concurrent execution."));
            }
            // widen the window in which an overlapping execution would be observed
            for (int i = 0; i < 200; i++) {
                if (inside.get() != 1) {
                    violation.compareAndSet(
                            null, new IllegalStateException("Concurrent execution."));
                    break;
                }
            }
            executions.incrementAndGet();
            inside.decrementAndGet();
        }

        public int getExecutions() {
            return executions.get();
        }

        @Nullable
        public Throwable getViolation() {
            return violation.get();
        }
    }

    /** Gateway whose calls are checked by an {@link ExecutionGuard}. */
    public interface GuardedGateway extends RpcGateway {
        void tellGuarded();

        CompletableFuture<Void> askGuarded();
    }

    /** What the tests use of a guarded endpoint, fenced or not. */
    public interface GuardedTestEndpoint extends MainThreadAccess {
        ExecutionGuard getGuard();

        void start();

        String getAddress();

        <C extends RpcGateway> C getSelfGateway(Class<C> selfGatewayType);
    }

    /** Endpoint whose executions are checked by an {@link ExecutionGuard}. */
    public static class GuardedEndpoint extends TestEndpoint
            implements GuardedGateway, GuardedTestEndpoint {

        private final ExecutionGuard guard = new ExecutionGuard(this::validateRunsInMainThread);

        public GuardedEndpoint(RpcService rpcService) {
            super(rpcService);
        }

        @Override
        public void tellGuarded() {
            guard.execute();
        }

        @Override
        public CompletableFuture<Void> askGuarded() {
            guard.execute();
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public ExecutionGuard getGuard() {
            return guard;
        }
    }

    /** Fenced endpoint whose executions are checked by an {@link ExecutionGuard}. */
    public static class FencedGuardedEndpoint extends FencedTestEndpoint
            implements GuardedGateway, GuardedTestEndpoint {

        private final ExecutionGuard guard = new ExecutionGuard(this::validateRunsInMainThread);

        public FencedGuardedEndpoint(RpcService rpcService) {
            super(rpcService, UUID.randomUUID());
        }

        @Override
        public void tellGuarded() {
            guard.execute();
        }

        @Override
        public CompletableFuture<Void> askGuarded() {
            guard.execute();
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public ExecutionGuard getGuard() {
            return guard;
        }
    }

    /** Gateway with a method that validates the main thread. */
    public interface MainThreadValidatingGateway extends RpcGateway {
        CompletableFuture<Void> someConcurrencyCriticalFunction();
    }

    /** Endpoint with a method that validates the main thread. */
    public static class MainThreadValidatingEndpoint extends TestEndpoint
            implements MainThreadValidatingGateway {

        private final CompletableFuture<Void> onStartValidated = new CompletableFuture<>();
        private final CompletableFuture<Void> onStopValidated = new CompletableFuture<>();

        public MainThreadValidatingEndpoint(RpcService rpcService) {
            super(rpcService);
        }

        @Override
        protected void onStart() {
            validate(onStartValidated);
        }

        @Override
        protected CompletableFuture<Void> onStop() {
            validate(onStopValidated);
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<Void> someConcurrencyCriticalFunction() {
            validateRunsInMainThread();
            return CompletableFuture.completedFuture(null);
        }

        private void validate(CompletableFuture<Void> result) {
            try {
                validateRunsInMainThread();
                result.complete(null);
            } catch (Throwable t) {
                result.completeExceptionally(t);
            }
        }

        public CompletableFuture<Void> getOnStartValidated() {
            return onStartValidated;
        }

        public CompletableFuture<Void> getOnStopValidated() {
            return onStopValidated;
        }
    }

    /** Gateway scheduling work through the main thread executor. */
    public interface SchedulingGateway extends RpcGateway {
        @Local
        void schedule(
                CompletableFuture<Void> scheduleRunnableFuture,
                CompletableFuture<Void> scheduleCallableFuture,
                CompletableFuture<Void> executeFuture);
    }

    /** Endpoint scheduling work through the main thread executor. */
    public static class SchedulingEndpoint extends TestEndpoint implements SchedulingGateway {

        public static final int DELAY_MILLIS = 20;

        public SchedulingEndpoint(RpcService rpcService) {
            super(rpcService);
        }

        @Override
        public void schedule(
                CompletableFuture<Void> scheduleRunnableFuture,
                CompletableFuture<Void> scheduleCallableFuture,
                CompletableFuture<Void> executeFuture) {
            getMainThreadExecutor()
                    .schedule(
                            () -> completeInMainThread(scheduleRunnableFuture),
                            DELAY_MILLIS,
                            TimeUnit.MILLISECONDS);
            getMainThreadExecutor()
                    .schedule(
                            () -> {
                                completeInMainThread(scheduleCallableFuture);
                                return null;
                            },
                            DELAY_MILLIS,
                            TimeUnit.MILLISECONDS);
            getMainThreadExecutor().execute(() -> completeInMainThread(executeFuture));
        }

        private void completeInMainThread(CompletableFuture<Void> future) {
            try {
                validateRunsInMainThread();
                future.complete(null);
            } catch (Throwable t) {
                future.completeExceptionally(t);
            }
        }
    }

    // ------------------------------------------------------------------------
    //  Timeouts
    // ------------------------------------------------------------------------

    /** Gateway whose calls stay pending until the test completes them. */
    public interface PendingGateway extends RpcGateway {
        CompletableFuture<Integer> pending(@RpcTimeout Duration timeout);

        CompletableFuture<Integer> pendingWithDefaultTimeout();

        CompletableFuture<Integer> quick();
    }

    /** Endpoint whose calls stay pending until the test completes them. */
    public static class PendingEndpoint extends TestEndpoint implements PendingGateway {

        private final LinkedBlockingQueue<CompletableFuture<Integer>> pendingResponses =
                new LinkedBlockingQueue<>();

        public PendingEndpoint(RpcService rpcService) {
            super(rpcService);
        }

        public PendingEndpoint(RpcService rpcService, String endpointId) {
            super(rpcService, endpointId);
        }

        @Override
        public CompletableFuture<Integer> pending(Duration timeout) {
            return newPendingResponse();
        }

        @Override
        public CompletableFuture<Integer> pendingWithDefaultTimeout() {
            return newPendingResponse();
        }

        @Override
        public CompletableFuture<Integer> quick() {
            return CompletableFuture.completedFuture(42);
        }

        private CompletableFuture<Integer> newPendingResponse() {
            final CompletableFuture<Integer> response = new CompletableFuture<>();
            pendingResponses.add(response);
            return response;
        }

        /** Returns the response futures of the calls which arrived, in arrival order. */
        public LinkedBlockingQueue<CompletableFuture<Integer>> getPendingResponses() {
            return pendingResponses;
        }
    }

    // ------------------------------------------------------------------------
    //  Message sizes
    // ------------------------------------------------------------------------

    /** Gateway exchanging payloads of configurable size. */
    public interface MessageGateway extends RpcGateway {
        CompletableFuture<String> messageAsync();

        String messageSync() throws RpcException;

        CompletableFuture<Integer> length(byte[] payload, @RpcTimeout Duration timeout);

        void tellPayload(byte[] payload);

        CompletableFuture<byte[]> echo(byte[] payload);
    }

    /** Endpoint exchanging payloads of configurable size. */
    public static class MessageEndpoint extends TestEndpoint implements MessageGateway {

        private final String message;

        private final LinkedBlockingQueue<Integer> toldLengths = new LinkedBlockingQueue<>();

        public MessageEndpoint(RpcService rpcService, String message) {
            super(rpcService);
            this.message = message;
        }

        @Override
        public CompletableFuture<String> messageAsync() {
            return CompletableFuture.completedFuture(message);
        }

        @Override
        public String messageSync() {
            return message;
        }

        @Override
        public CompletableFuture<Integer> length(byte[] payload, Duration timeout) {
            return CompletableFuture.completedFuture(payload.length);
        }

        @Override
        public void tellPayload(byte[] payload) {
            toldLengths.add(payload.length);
        }

        @Override
        public CompletableFuture<byte[]> echo(byte[] payload) {
            return CompletableFuture.completedFuture(payload);
        }

        public LinkedBlockingQueue<Integer> getToldLengths() {
            return toldLengths;
        }
    }

    // ------------------------------------------------------------------------
    //  Fencing
    // ------------------------------------------------------------------------

    /** Fenced gateway returning a value. */
    public interface FencedValueGateway extends FencedRpcGateway<UUID> {
        CompletableFuture<String> foobar(@RpcTimeout Duration timeout);
    }

    /** Fenced endpoint returning a value. */
    public static class FencedValueEndpoint extends FencedTestEndpoint
            implements FencedValueGateway {

        private final String value;

        public FencedValueEndpoint(RpcService rpcService, String value, UUID fencingToken) {
            super(rpcService, fencingToken);
            this.value = value;
        }

        public FencedValueEndpoint(
                RpcService rpcService, String endpointId, String value, UUID fencingToken) {
            super(rpcService, endpointId, fencingToken);
            this.value = value;
        }

        @Override
        public CompletableFuture<String> foobar(Duration timeout) {
            return CompletableFuture.completedFuture(value);
        }
    }

    /** Fenced endpoint whose fencing token can be changed. */
    public static class MutableTokenEndpoint extends FencedValueEndpoint {

        private volatile UUID currentFencingToken;

        public MutableTokenEndpoint(RpcService rpcService, String value, UUID fencingToken) {
            super(rpcService, value, fencingToken);
            this.currentFencingToken = fencingToken;
        }

        @Override
        public UUID getFencingToken() {
            return currentFencingToken;
        }

        public void setFencingToken(UUID fencingToken) {
            this.currentFencingToken = fencingToken;
        }
    }

    // ------------------------------------------------------------------------
    //  Lifecycle
    // ------------------------------------------------------------------------

    /** Exception with which onStop fails. */
    public static class OnStopException extends FlinkException {
        private static final long serialVersionUID = 1L;

        public OnStopException(String message) {
            super(message);
        }
    }

    /** Endpoint whose onStop future is failed. */
    public static class FailingOnStopEndpoint extends TestEndpoint implements RpcGateway {

        public FailingOnStopEndpoint(RpcService rpcService) {
            super(rpcService);
        }

        @Override
        public CompletableFuture<Void> onStop() {
            return FutureUtils.completedExceptionally(new OnStopException("Test exception."));
        }
    }

    /** Endpoint whose onStop throws. */
    public static class ThrowingOnStopEndpoint extends TestEndpoint implements RpcGateway {

        public ThrowingOnStopEndpoint(RpcService rpcService) {
            super(rpcService);
        }

        @Override
        public CompletableFuture<Void> onStop() {
            throw new ContractTestRuntimeException("Test exception.");
        }
    }

    /** Endpoint whose onStop completes when the test completes the given future. */
    public static class AsynchronousOnStopEndpoint extends TestEndpoint implements RpcGateway {

        private final CompletableFuture<Void> onStopFuture;

        private final AtomicInteger numOnStopCalls = new AtomicInteger();

        private final OneShotLatch onStopCalled = new OneShotLatch();

        @Nullable private final CountDownLatch onStopCountDown;

        public AsynchronousOnStopEndpoint(
                RpcService rpcService, CompletableFuture<Void> onStopFuture) {
            this(rpcService, onStopFuture, null);
        }

        public AsynchronousOnStopEndpoint(
                RpcService rpcService,
                CompletableFuture<Void> onStopFuture,
                @Nullable CountDownLatch onStopCountDown) {
            super(rpcService);
            this.onStopFuture = onStopFuture;
            this.onStopCountDown = onStopCountDown;
        }

        @Override
        public CompletableFuture<Void> onStop() {
            numOnStopCalls.incrementAndGet();
            onStopCalled.trigger();
            if (onStopCountDown != null) {
                onStopCountDown.countDown();
            }
            return onStopFuture;
        }

        public int getNumOnStopCalls() {
            return numOnStopCalls.get();
        }

        public OneShotLatch getOnStopCalled() {
            return onStopCalled;
        }
    }

    /** Endpoint whose onStop uses the main thread executor. */
    public static class MainThreadExecutorOnStopEndpoint extends TestEndpoint
            implements RpcGateway {

        public MainThreadExecutorOnStopEndpoint(RpcService rpcService) {
            super(rpcService);
        }

        @Override
        public CompletableFuture<Void> onStop() {
            return CompletableFuture.runAsync(() -> {}, getMainThreadExecutor());
        }
    }

    /** Gateway with a blocking operation. */
    public interface AsyncOperationGateway extends RpcGateway {
        CompletableFuture<Integer> asyncOperation(@RpcTimeout Duration timeout);
    }

    /** Endpoint which blocks in an RPC while it is stopping. */
    public static class TerminatingAfterOnStopFutureCompletionEndpoint extends TestEndpoint
            implements AsyncOperationGateway {

        private final CompletableFuture<Void> onStopFuture;

        private final OneShotLatch blockAsyncOperation = new OneShotLatch();

        private final OneShotLatch enterAsyncOperation = new OneShotLatch();

        private final AtomicInteger asyncOperationCounter = new AtomicInteger(0);

        public TerminatingAfterOnStopFutureCompletionEndpoint(
                RpcService rpcService, CompletableFuture<Void> onStopFuture) {
            super(rpcService);
            this.onStopFuture = onStopFuture;
        }

        @Override
        public CompletableFuture<Integer> asyncOperation(Duration timeout) {
            asyncOperationCounter.incrementAndGet();
            enterAsyncOperation.trigger();

            try {
                blockAsyncOperation.await();
            } catch (InterruptedException e) {
                throw new FlinkRuntimeException(e);
            }

            return CompletableFuture.completedFuture(42);
        }

        @Override
        public CompletableFuture<Void> onStop() {
            return onStopFuture;
        }

        public OneShotLatch getEnterAsyncOperation() {
            return enterAsyncOperation;
        }

        public void triggerUnblockAsyncOperation() {
            blockAsyncOperation.trigger();
        }

        public int getNumberAsyncOperationCalls() {
            return asyncOperationCounter.get();
        }
    }

    /** Endpoint recording its onStart call, optionally failing in it. */
    public static class OnStartEndpoint extends TestEndpoint implements RpcGateway {

        private final CountDownLatch onStartCalled = new CountDownLatch(1);

        @Nullable private final Exception exception;

        public OnStartEndpoint(RpcService rpcService, @Nullable Exception exception) {
            super(rpcService);
            this.exception = exception;
            // remove this endpoint from the rpc service once it terminates (normally or
            // exceptionally)
            getTerminationFuture().whenComplete((aVoid, throwable) -> closeAsync());
        }

        @Override
        public void onStart() throws Exception {
            onStartCalled.countDown();
            ExceptionUtils.tryRethrowException(exception);
        }

        public CountDownLatch getOnStartCalled() {
            return onStartCalled;
        }
    }

    /** Gateway exposing the running flag of the endpoint. */
    public interface RunningStateGateway extends RpcGateway {
        CompletableFuture<Boolean> queryIsRunningFlag();
    }

    /** Endpoint exposing its running flag. */
    public static class RunningStateEndpoint extends TestEndpoint implements RunningStateGateway {

        private final CountDownLatch onStopCalled = new CountDownLatch(1);

        private final CompletableFuture<Void> stopFuture;

        public RunningStateEndpoint(RpcService rpcService, CompletableFuture<Void> stopFuture) {
            super(rpcService);
            this.stopFuture = stopFuture;
        }

        @Override
        public CompletableFuture<Void> onStop() {
            onStopCalled.countDown();
            return stopFuture;
        }

        public CountDownLatch getOnStopCalled() {
            return onStopCalled;
        }

        @Override
        public CompletableFuture<Boolean> queryIsRunningFlag() {
            return CompletableFuture.completedFuture(isRunning());
        }
    }

    // ------------------------------------------------------------------------
    //  Context class loader
    // ------------------------------------------------------------------------

    /** Object which reports the context class loader that deserializes it. */
    public static class PickyObject implements Serializable {
        private static final long serialVersionUID = 1L;

        public static volatile Consumer<ClassLoader> classLoaderAssertion = classLoader -> {};

        private void readObject(ObjectInputStream in) throws ClassNotFoundException, IOException {
            classLoaderAssertion.accept(Thread.currentThread().getContextClassLoader());
        }
    }

    /** Gateway reporting context class loaders. */
    public interface ClassLoaderGateway extends RpcGateway {
        @Local
        CompletableFuture<ClassLoader> getContextClassLoader();

        CompletableFuture<Void> doSomethingAsync();

        void doSomethingWithoutReturningAnything();

        CompletableFuture<PickyObject> getPickyObject();
    }

    /** Endpoint reporting the context class loaders its code runs with. */
    public static class ClassLoaderEndpoint extends TestEndpoint implements ClassLoaderGateway {

        private final CompletableFuture<ClassLoader> onStartClassLoader = new CompletableFuture<>();
        private final CompletableFuture<ClassLoader> onStopClassLoader = new CompletableFuture<>();
        private final CompletableFuture<ClassLoader> voidOperationClassLoader =
                new CompletableFuture<>();
        private final CompletableFuture<Void> rpcResponseFuture = new CompletableFuture<>();

        public ClassLoaderEndpoint(RpcService rpcService) {
            super(rpcService);
        }

        @Override
        protected void onStart() {
            onStartClassLoader.complete(Thread.currentThread().getContextClassLoader());
        }

        @Override
        protected CompletableFuture<Void> onStop() {
            onStopClassLoader.complete(Thread.currentThread().getContextClassLoader());
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<Void> doSomethingAsync() {
            return rpcResponseFuture;
        }

        public CompletableFuture<ClassLoader> doCallAsync() {
            return callAsync(
                    () -> Thread.currentThread().getContextClassLoader(), Duration.ofSeconds(10));
        }

        public CompletableFuture<ClassLoader> doRunAsync() {
            final CompletableFuture<ClassLoader> contextClassLoader = new CompletableFuture<>();
            runAsync(
                    () ->
                            contextClassLoader.complete(
                                    Thread.currentThread().getContextClassLoader()));
            return contextClassLoader;
        }

        public CompletableFuture<ClassLoader> doScheduleRunAsync() {
            final CompletableFuture<ClassLoader> contextClassLoader = new CompletableFuture<>();
            scheduleRunAsync(
                    () ->
                            contextClassLoader.complete(
                                    Thread.currentThread().getContextClassLoader()),
                    Duration.ofMillis(5));
            return contextClassLoader;
        }

        @Override
        public void doSomethingWithoutReturningAnything() {
            voidOperationClassLoader.complete(Thread.currentThread().getContextClassLoader());
        }

        @Override
        public CompletableFuture<PickyObject> getPickyObject() {
            return CompletableFuture.completedFuture(new PickyObject());
        }

        public void completeRpcFuture() {
            rpcResponseFuture.complete(null);
        }

        @Override
        public CompletableFuture<ClassLoader> getContextClassLoader() {
            return CompletableFuture.completedFuture(
                    Thread.currentThread().getContextClassLoader());
        }

        public CompletableFuture<ClassLoader> getOnStartClassLoader() {
            return onStartClassLoader;
        }

        public CompletableFuture<ClassLoader> getOnStopClassLoader() {
            return onStopClassLoader;
        }

        public CompletableFuture<ClassLoader> getVoidOperationClassLoader() {
            return voidOperationClassLoader;
        }
    }

    // ------------------------------------------------------------------------
    //  Failure modes
    // ------------------------------------------------------------------------

    /** Gateway of an endpoint whose main thread the test can block. */
    public interface BlockingGateway extends RpcGateway {
        CompletableFuture<Void> block(@RpcTimeout Duration timeout);

        CompletableFuture<Integer> numbered(int number, @RpcTimeout Duration timeout);

        void tellNumbered(int number, byte[] payload);
    }

    /** Endpoint whose main thread the test can block; records the calls it executes. */
    public static class BlockingEndpoint extends TestEndpoint implements BlockingGateway {

        private final CountDownLatch entered = new CountDownLatch(1);

        private final CountDownLatch release = new CountDownLatch(1);

        private final List<Integer> executed = new ArrayList<>();

        public BlockingEndpoint(RpcService rpcService) {
            super(rpcService);
        }

        @Override
        public CompletableFuture<Void> block(Duration timeout) {
            entered.countDown();
            try {
                // bounded so that a failed test does not block the service forever
                release.await(60L, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<Integer> numbered(int number, Duration timeout) {
            synchronized (executed) {
                executed.add(number);
            }
            return CompletableFuture.completedFuture(number);
        }

        @Override
        public void tellNumbered(int number, byte[] payload) {
            synchronized (executed) {
                executed.add(number);
            }
        }

        public CountDownLatch getEntered() {
            return entered;
        }

        public void release() {
            release.countDown();
        }

        public List<Integer> getExecuted() {
            synchronized (executed) {
                return new ArrayList<>(executed);
            }
        }
    }

    /** Gateway whose responses the test completes later, or never. */
    public interface DeferredGateway extends RpcGateway {
        CompletableFuture<Integer> echoLater(int value, @RpcTimeout Duration timeout);

        CompletableFuture<Integer> never(@RpcTimeout Duration timeout);
    }

    /** Endpoint whose responses the test completes later, or never. */
    public static class DeferredEndpoint extends TestEndpoint implements DeferredGateway {

        private final Map<Integer, CompletableFuture<Integer>> responses = new HashMap<>();

        private final CountDownLatch expectedCalls;

        private final AtomicInteger neverCalls = new AtomicInteger();

        public DeferredEndpoint(RpcService rpcService, int expectedCalls) {
            super(rpcService);
            this.expectedCalls = new CountDownLatch(expectedCalls);
        }

        @Override
        public CompletableFuture<Integer> echoLater(int value, Duration timeout) {
            final CompletableFuture<Integer> response = new CompletableFuture<>();
            synchronized (responses) {
                responses.put(value, response);
            }
            expectedCalls.countDown();
            return response;
        }

        @Override
        public CompletableFuture<Integer> never(Duration timeout) {
            neverCalls.incrementAndGet();
            return new CompletableFuture<>();
        }

        public CountDownLatch getExpectedCalls() {
            return expectedCalls;
        }

        public void complete(int value) {
            final CompletableFuture<Integer> response;
            synchronized (responses) {
                response = responses.get(value);
            }
            response.complete(value);
        }

        public int getNeverCalls() {
            return neverCalls.get();
        }
    }

    /** Gateway receiving a notification. */
    public interface NotifyGateway extends RpcGateway {
        void notifyAfterReply(int round);
    }

    /** Endpoint forwarding the notifications it receives to the test. */
    public static class NotifyEndpoint extends TestEndpoint implements NotifyGateway {

        private final Consumer<Integer> listener;

        public NotifyEndpoint(RpcService rpcService, Consumer<Integer> listener) {
            super(rpcService);
            this.listener = listener;
        }

        @Override
        public void notifyAfterReply(int round) {
            listener.accept(round);
        }
    }

    /** Gateway which replies and then notifies the caller. */
    public interface ReplyThenNotifyGateway extends RpcGateway {
        CompletableFuture<Integer> replyThenNotify(int round);
    }

    /** Endpoint which replies to a call and sends a notification after the reply. */
    public static class ReplyThenNotifyEndpoint extends TestEndpoint
            implements ReplyThenNotifyGateway {

        private volatile NotifyGateway callback;

        public ReplyThenNotifyEndpoint(RpcService rpcService) {
            super(rpcService);
        }

        public void setCallback(NotifyGateway callback) {
            this.callback = callback;
        }

        @Override
        public CompletableFuture<Integer> replyThenNotify(int round) {
            // runs in a later turn of the main thread, after the reply of this call was sent
            getMainThreadExecutor().execute(() -> callback.notifyAfterReply(round));
            return CompletableFuture.completedFuture(round);
        }
    }

    /** Gateway whose void method throws. */
    public interface ThrowingGateway extends RpcGateway {
        void throwInVoidMethod();

        CompletableFuture<Integer> ping();
    }

    /** Endpoint whose void method throws. */
    public static class ThrowingEndpoint extends TestEndpoint implements ThrowingGateway {

        public ThrowingEndpoint(RpcService rpcService) {
            super(rpcService);
        }

        @Override
        public void throwInVoidMethod() {
            throw new ContractTestRuntimeException("thrown by a void RPC method");
        }

        @Override
        public CompletableFuture<Integer> ping() {
            return CompletableFuture.completedFuture(1);
        }
    }

    /** Gateway whose handlers close the endpoint or its service. */
    public interface ClosingGateway extends RpcGateway {
        CompletableFuture<Void> closeEndpointFromHandler();

        CompletableFuture<Void> closeServiceFromHandler();
    }

    /** Endpoint whose handlers close the endpoint or its service. */
    public static class ClosingEndpoint extends TestEndpoint implements ClosingGateway {

        public ClosingEndpoint(RpcService rpcService) {
            super(rpcService);
        }

        @Override
        public CompletableFuture<Void> closeEndpointFromHandler() {
            closeAsync();
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<Void> closeServiceFromHandler() {
            getRpcService().closeAsync();
            return CompletableFuture.completedFuture(null);
        }
    }

    /** Gateway reporting the logging context of the thread which runs the RPC. */
    public interface MdcGateway extends RpcGateway {
        CompletableFuture<String> jobIdInRpc();
    }

    /** Endpoint reporting the logging context its code runs with. */
    public static class MdcEndpoint extends RpcEndpoint implements MdcGateway {

        private static final String KEY = "flink-job-id";

        private final CompletableFuture<String> jobIdInOnStart = new CompletableFuture<>();
        private final CompletableFuture<String> jobIdInOnStop = new CompletableFuture<>();

        public MdcEndpoint(RpcService rpcService, Map<String, String> loggingContext) {
            super(rpcService, UUID.randomUUID().toString(), loggingContext);
        }

        @Override
        protected void onStart() {
            jobIdInOnStart.complete(String.valueOf(MDC.get(KEY)));
        }

        @Override
        protected CompletableFuture<Void> onStop() {
            jobIdInOnStop.complete(String.valueOf(MDC.get(KEY)));
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<String> jobIdInRpc() {
            return CompletableFuture.completedFuture(String.valueOf(MDC.get(KEY)));
        }

        public CompletableFuture<String> jobIdInRunAsync() {
            final CompletableFuture<String> jobId = new CompletableFuture<>();
            runAsync(() -> jobId.complete(String.valueOf(MDC.get(KEY))));
            return jobId;
        }

        public CompletableFuture<String> jobIdInCallAsync() {
            return callAsync(() -> String.valueOf(MDC.get(KEY)), Duration.ofSeconds(10L));
        }

        public CompletableFuture<String> getJobIdInOnStart() {
            return jobIdInOnStart;
        }

        public CompletableFuture<String> getJobIdInOnStop() {
            return jobIdInOnStop;
        }
    }

    /** Stands for an argument whose class the receiver does not have. */
    public static class UnknownClassArgument implements Serializable {
        private static final long serialVersionUID = 1L;

        public static final String MISSING_CLASS = "org.example.MissingArgumentClass";

        private void readObject(ObjectInputStream in) throws ClassNotFoundException, IOException {
            throw new ClassNotFoundException(MISSING_CLASS);
        }
    }

    /** Stands for a failure cause whose class the caller does not have. */
    public static class UnknownClassException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public static final String MISSING_CLASS = "org.example.MissingExceptionClass";

        public UnknownClassException() {
            super("failure of a class the caller does not have");
        }

        private void readObject(ObjectInputStream in) throws ClassNotFoundException, IOException {
            throw new ClassNotFoundException(MISSING_CLASS);
        }
    }

    /** Argument whose serialization blocks until the test releases it. */
    public static class SlowArgument implements Serializable {
        private static final long serialVersionUID = 1L;

        public static volatile CountDownLatch serializationStarted = new CountDownLatch(1);

        public static volatile CountDownLatch releaseSerialization = new CountDownLatch(1);

        public static void reset() {
            serializationStarted = new CountDownLatch(1);
            releaseSerialization = new CountDownLatch(1);
        }

        private void writeObject(ObjectOutputStream out) throws IOException {
            serializationStarted.countDown();
            try {
                // bounded so that a failed test does not block the RPC system forever
                releaseSerialization.await(20L, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            out.defaultWriteObject();
        }
    }

    /** Gateway for arguments and failures which cannot be transferred. */
    public interface UntransferableGateway extends RpcGateway {
        CompletableFuture<Void> accept(Object object, @RpcTimeout Duration timeout);

        CompletableFuture<Integer> failWithUnknownClass(@RpcTimeout Duration timeout);

        CompletableFuture<Integer> ping();
    }

    /** Endpoint for arguments and failures which cannot be transferred. */
    public static class UntransferableEndpoint extends TestEndpoint
            implements UntransferableGateway {

        private final AtomicInteger accepted = new AtomicInteger();

        public UntransferableEndpoint(RpcService rpcService) {
            super(rpcService);
        }

        @Override
        public CompletableFuture<Void> accept(Object object, Duration timeout) {
            accepted.incrementAndGet();
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<Integer> failWithUnknownClass(Duration timeout) {
            throw new UnknownClassException();
        }

        @Override
        public CompletableFuture<Integer> ping() {
            return CompletableFuture.completedFuture(1);
        }

        public int getAccepted() {
            return accepted.get();
        }
    }

    private ContractTestEndpoints() {}
}
