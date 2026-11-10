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

import org.apache.flink.configuration.Configuration;
import org.apache.flink.configuration.RpcOptions;
import org.apache.flink.configuration.SecurityOptions;
import org.apache.flink.core.testutils.FlinkAssertions;
import org.apache.flink.runtime.rpc.AddressResolution;
import org.apache.flink.runtime.rpc.RpcEndpoint;
import org.apache.flink.runtime.rpc.RpcGateway;
import org.apache.flink.runtime.rpc.RpcService;
import org.apache.flink.runtime.rpc.RpcServiceUtils;
import org.apache.flink.runtime.rpc.RpcSystem;
import org.apache.flink.runtime.rpc.contract.ContractTestEndpoints.AsyncOperationGateway;
import org.apache.flink.runtime.rpc.contract.ContractTestEndpoints.AsynchronousOnStopEndpoint;
import org.apache.flink.runtime.rpc.contract.ContractTestEndpoints.ClassLoaderEndpoint;
import org.apache.flink.runtime.rpc.contract.ContractTestEndpoints.ClassLoaderGateway;
import org.apache.flink.runtime.rpc.contract.ContractTestEndpoints.ContractTestException;
import org.apache.flink.runtime.rpc.contract.ContractTestEndpoints.ContractTestRuntimeException;
import org.apache.flink.runtime.rpc.contract.ContractTestEndpoints.DifferentGateway;
import org.apache.flink.runtime.rpc.contract.ContractTestEndpoints.ExecutionGuard;
import org.apache.flink.runtime.rpc.contract.ContractTestEndpoints.ExtendedEndpoint;
import org.apache.flink.runtime.rpc.contract.ContractTestEndpoints.ExtendedGateway;
import org.apache.flink.runtime.rpc.contract.ContractTestEndpoints.FailingEndpoint;
import org.apache.flink.runtime.rpc.contract.ContractTestEndpoints.FailingGateway;
import org.apache.flink.runtime.rpc.contract.ContractTestEndpoints.FailingOnStopEndpoint;
import org.apache.flink.runtime.rpc.contract.ContractTestEndpoints.FencedGuardedEndpoint;
import org.apache.flink.runtime.rpc.contract.ContractTestEndpoints.FencedValueEndpoint;
import org.apache.flink.runtime.rpc.contract.ContractTestEndpoints.FencedValueGateway;
import org.apache.flink.runtime.rpc.contract.ContractTestEndpoints.GuardedEndpoint;
import org.apache.flink.runtime.rpc.contract.ContractTestEndpoints.GuardedGateway;
import org.apache.flink.runtime.rpc.contract.ContractTestEndpoints.GuardedTestEndpoint;
import org.apache.flink.runtime.rpc.contract.ContractTestEndpoints.MainThreadExecutorOnStopEndpoint;
import org.apache.flink.runtime.rpc.contract.ContractTestEndpoints.MainThreadValidatingEndpoint;
import org.apache.flink.runtime.rpc.contract.ContractTestEndpoints.MainThreadValidatingGateway;
import org.apache.flink.runtime.rpc.contract.ContractTestEndpoints.MessageEndpoint;
import org.apache.flink.runtime.rpc.contract.ContractTestEndpoints.MessageGateway;
import org.apache.flink.runtime.rpc.contract.ContractTestEndpoints.MutableTokenEndpoint;
import org.apache.flink.runtime.rpc.contract.ContractTestEndpoints.NonSerializableObject;
import org.apache.flink.runtime.rpc.contract.ContractTestEndpoints.NullRespondingEndpoint;
import org.apache.flink.runtime.rpc.contract.ContractTestEndpoints.NullRespondingGateway;
import org.apache.flink.runtime.rpc.contract.ContractTestEndpoints.OnStartEndpoint;
import org.apache.flink.runtime.rpc.contract.ContractTestEndpoints.OnStopException;
import org.apache.flink.runtime.rpc.contract.ContractTestEndpoints.PendingEndpoint;
import org.apache.flink.runtime.rpc.contract.ContractTestEndpoints.PendingGateway;
import org.apache.flink.runtime.rpc.contract.ContractTestEndpoints.PickyObject;
import org.apache.flink.runtime.rpc.contract.ContractTestEndpoints.RunningStateEndpoint;
import org.apache.flink.runtime.rpc.contract.ContractTestEndpoints.RunningStateGateway;
import org.apache.flink.runtime.rpc.contract.ContractTestEndpoints.SchedulingEndpoint;
import org.apache.flink.runtime.rpc.contract.ContractTestEndpoints.SchedulingGateway;
import org.apache.flink.runtime.rpc.contract.ContractTestEndpoints.SequenceEndpoint;
import org.apache.flink.runtime.rpc.contract.ContractTestEndpoints.SequenceGateway;
import org.apache.flink.runtime.rpc.contract.ContractTestEndpoints.SerializablePayload;
import org.apache.flink.runtime.rpc.contract.ContractTestEndpoints.SerializedValueEndpoint;
import org.apache.flink.runtime.rpc.contract.ContractTestEndpoints.SerializedValueGateway;
import org.apache.flink.runtime.rpc.contract.ContractTestEndpoints.SimpleEndpoint;
import org.apache.flink.runtime.rpc.contract.ContractTestEndpoints.TerminatingAfterOnStopFutureCompletionEndpoint;
import org.apache.flink.runtime.rpc.contract.ContractTestEndpoints.ThrowingOnStopEndpoint;
import org.apache.flink.runtime.rpc.contract.ContractTestEndpoints.TransferEndpoint;
import org.apache.flink.runtime.rpc.contract.ContractTestEndpoints.TransferGateway;
import org.apache.flink.runtime.rpc.contract.ContractTestEndpoints.ValueEndpoint;
import org.apache.flink.runtime.rpc.contract.ContractTestEndpoints.ValueGateway;
import org.apache.flink.runtime.rpc.contract.ContractTestEndpoints.WrongGateway;
import org.apache.flink.runtime.rpc.exceptions.EndpointNotStartedException;
import org.apache.flink.runtime.rpc.exceptions.FencingTokenException;
import org.apache.flink.runtime.rpc.exceptions.HandshakeException;
import org.apache.flink.runtime.rpc.exceptions.RecipientUnreachableException;
import org.apache.flink.runtime.rpc.exceptions.RpcConnectionException;
import org.apache.flink.runtime.rpc.exceptions.RpcException;
import org.apache.flink.runtime.rpc.exceptions.RpcRuntimeException;
import org.apache.flink.util.ExceptionUtils;
import org.apache.flink.util.FlinkException;
import org.apache.flink.util.TemporaryClassLoaderContext;
import org.apache.flink.util.concurrent.ScheduledExecutor;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.net.URLClassLoader;
import java.net.UnknownHostException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.apache.flink.core.testutils.FlinkAssertions.assertThatFuture;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Contract tests of the {@link RpcSystem} SPI: the behaviour which the Flink runtime relies on,
 * independent of the RPC implementation.
 *
 * <p>An implementation module runs the suite by subclassing it once per mode (e.g. plaintext and
 * SSL) and returning its {@link RpcSystem}. The tests only use the types of {@code flink-rpc-core}.
 *
 * <p>Tests that measure an outcome print a line starting with {@value
 * RpcContractTestBase#RECORD_PREFIX}.
 */
public abstract class RpcContractTestSuite extends RpcContractFailureModeTests {

    // ------------------------------------------------------------------------
    //  Invocation over every topology
    // ------------------------------------------------------------------------

    /** Calls which behave the same over every topology. */
    @Nested
    class Invocation {

        // ported from PekkoRpcActorHandshakeTest#testVersionMatchBetweenRpcComponents
        @Topology.All
        void callReturnsValue(Topology topology) throws Exception {
            final ServicePair pair = services(topology);
            final ValueEndpoint endpoint = new ValueEndpoint(pair.server, 1337);
            endpoint.start();

            final ValueGateway gateway = connect(pair, endpoint, ValueGateway.class);

            assertThat(await(gateway.foobar())).isEqualTo(1337);
        }

        // ported from PekkoRpcActorTest#testAddressResolution
        @Topology.All
        void gatewayReportsAddressAndHostnameOfEndpoint(Topology topology) throws Exception {
            final ServicePair pair = services(topology);
            final ValueEndpoint endpoint = new ValueEndpoint(pair.server, 1);

            final ValueGateway gateway = connect(pair, endpoint, ValueGateway.class);

            assertThat(gateway.getAddress()).isEqualTo(endpoint.getAddress());
            assertThat(gateway.getHostname()).isEqualTo(endpoint.getHostname());
        }

        // M-19: null and SerializedValue results
        // ported from PekkoRpcActorTest#canRespondWithNullValueLocally and
        // RemotePekkoRpcActorTest#canRespondWithNullValueRemotely
        @Topology.All
        void canRespondWithNullValue(Topology topology) throws Exception {
            final ServicePair pair = services(topology);
            final NullRespondingEndpoint endpoint = new NullRespondingEndpoint(pair.server);
            endpoint.start();

            final NullRespondingGateway gateway =
                    connect(pair, endpoint, NullRespondingGateway.class);

            assertThat(await(gateway.foobar())).isNull();
        }

        // ported from PekkoRpcActorTest#canRespondWithSynchronousNullValueLocally and
        // RemotePekkoRpcActorTest#canRespondWithSynchronousNullValueRemotely
        @Topology.All
        void canRespondWithSynchronousNullValue(Topology topology) throws Exception {
            final ServicePair pair = services(topology);
            final NullRespondingEndpoint endpoint = new NullRespondingEndpoint(pair.server);
            endpoint.start();

            final NullRespondingGateway gateway =
                    connect(pair, endpoint, NullRespondingGateway.class);

            assertThat(gateway.synchronousFoobar()).isNull();
        }

        // ported from PekkoRpcActorTest#canRespondWithSerializedValueLocally and
        // RemotePekkoRpcActorTest#canRespondWithSerializedValueRemotely
        @Topology.All
        void canRespondWithSerializedValue(Topology topology) throws Exception {
            final ServicePair pair = services(topology);
            final SerializedValueEndpoint endpoint = new SerializedValueEndpoint(pair.server);
            endpoint.start();

            final SerializedValueGateway gateway =
                    connect(pair, endpoint, SerializedValueGateway.class);

            assertThat(gateway.getSerializedValueSynchronously())
                    .isEqualTo(SerializedValueEndpoint.SERIALIZED_VALUE);
            assertThat(await(gateway.getSerializedValue()))
                    .isEqualTo(SerializedValueEndpoint.SERIALIZED_VALUE);
        }

        // ported from MessageSerializationTest#testSerializableRemoteMessageTransfer
        @Topology.All
        void serializableArgumentIsTransferred(Topology topology) throws Exception {
            final ServicePair pair = services(topology);
            final TransferEndpoint endpoint = new TransferEndpoint(pair.server);
            endpoint.start();

            final TransferGateway gateway = connect(pair, endpoint, TransferGateway.class);
            gateway.accept(42);

            assertThat(endpoint.getReceived().poll(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS))
                    .isEqualTo(42);
        }

        // contract: a method returning void is delivered to the endpoint without a response
        @Topology.All
        void fireAndForgetCallIsDelivered(Topology topology) throws Exception {
            final ServicePair pair = services(topology);
            final TransferEndpoint endpoint = new TransferEndpoint(pair.server);
            endpoint.start();

            final TransferGateway gateway = connect(pair, endpoint, TransferGateway.class);
            gateway.send(new SerializablePayload(7));

            assertThat(endpoint.getReceived().poll(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS))
                    .isEqualTo(new SerializablePayload(7));
        }

        // M-69: Exceptions of the callee reach the caller as thrown
        // ported from PekkoRpcActorTest#testExceptionPropagation; additionally pins that the
        // caller sees the original exception type over every topology
        @Topology.All
        void exceptionThrownByRpcMethodReachesCaller(Topology topology) throws Exception {
            final ServicePair pair = services(topology);
            final FailingEndpoint endpoint = new FailingEndpoint(pair.server);
            endpoint.start();

            final FailingGateway gateway = connect(pair, endpoint, FailingGateway.class);

            assertThat(awaitFailure(gateway.throwing()))
                    .isInstanceOf(ContractTestRuntimeException.class)
                    .hasMessage(FailingEndpoint.THROWN_MESSAGE);
        }

        // ported from PekkoRpcActorTest#testExceptionPropagationFuturePiping; additionally pins
        // that the caller sees the original exception type over every topology
        @Topology.All
        void exceptionallyCompletedFutureReachesCaller(Topology topology) throws Exception {
            final ServicePair pair = services(topology);
            final FailingEndpoint endpoint = new FailingEndpoint(pair.server);
            endpoint.start();

            final FailingGateway gateway = connect(pair, endpoint, FailingGateway.class);

            assertThat(awaitFailure(gateway.failingFuture()))
                    .isInstanceOf(ContractTestException.class)
                    .hasMessage(FailingEndpoint.FUTURE_MESSAGE);
        }

        // contract: a failed call of a method with a synchronous result throws an RpcException
        // which carries the original exception
        @Topology.All
        void failureOfSynchronousCallIsThrownAsRpcException(Topology topology) throws Exception {
            final ServicePair pair = services(topology);
            final FailingEndpoint endpoint = new FailingEndpoint(pair.server);
            endpoint.start();

            final FailingGateway gateway = connect(pair, endpoint, FailingGateway.class);

            assertThatThrownBy(gateway::throwingSynchronously)
                    .isInstanceOf(RpcException.class)
                    .satisfies(
                            FlinkAssertions.anyCauseMatches(
                                    ContractTestRuntimeException.class,
                                    FailingEndpoint.THROWN_MESSAGE));
        }
    }

    // ------------------------------------------------------------------------
    //  Local invocation
    // ------------------------------------------------------------------------

    /** Calls to an endpoint of the same service. */
    @Nested
    class LocalInvocation {

        // ported from RpcEndpointTest#testSelfGateway
        @Topology.SameService
        void selfGatewayCallsEndpoint(Topology topology) throws Exception {
            final ValueEndpoint endpoint = new ValueEndpoint(services(topology).server, 1337);
            endpoint.start();

            final ValueGateway gateway = endpoint.getSelfGateway(ValueGateway.class);

            assertThat(await(gateway.foobar())).isEqualTo(1337);
        }

        // ported from RpcEndpointTest#testWrongSelfGateway
        @Topology.SameService
        void selfGatewayOfUnsupportedTypeIsRejected(Topology topology) throws Exception {
            final ValueEndpoint endpoint = new ValueEndpoint(services(topology).server, 1337);
            endpoint.start();

            assertThatThrownBy(() -> endpoint.getSelfGateway(DifferentGateway.class))
                    .isInstanceOf(RuntimeException.class);
        }

        // ported from RpcEndpointTest#testEndpointInheritance
        @Topology.SameService
        void selfGatewaysOfInheritedGatewayTypes(Topology topology) throws Exception {
            final ExtendedEndpoint endpoint =
                    new ExtendedEndpoint(services(topology).server, 1, 2, "foobar");
            endpoint.start();

            final ValueGateway baseGateway = endpoint.getSelfGateway(ValueGateway.class);
            final ExtendedGateway extendedGateway = endpoint.getSelfGateway(ExtendedGateway.class);
            final DifferentGateway differentGateway =
                    endpoint.getSelfGateway(DifferentGateway.class);

            assertThat(await(baseGateway.foobar())).isEqualTo(1);
            assertThat(await(extendedGateway.foobar())).isEqualTo(1);
            assertThat(await(extendedGateway.barfoo())).isEqualTo(2);
            assertThat(await(differentGateway.foo())).isEqualTo("foobar");
        }

        // ported from MessageSerializationTest#testNonSerializableLocalMessageTransfer
        @Topology.SameService
        void selfGatewayPassesNonSerializableArgumentByReference(Topology topology)
                throws Exception {
            final TransferEndpoint endpoint = new TransferEndpoint(services(topology).server);
            endpoint.start();

            final NonSerializableObject expected = new NonSerializableObject(42);
            endpoint.getSelfGateway(TransferGateway.class).accept(expected);

            assertThat(endpoint.getReceived().poll(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS))
                    .isSameAs(expected);
        }

        // contract: a gateway connected to an endpoint of the same service passes arguments and
        // results by reference, without serialization
        @Topology.SameService
        void connectedLocalGatewayPassesArgumentsAndResultsByReference(Topology topology)
                throws Exception {
            final ServicePair pair = services(topology);
            final TransferEndpoint endpoint = new TransferEndpoint(pair.server);
            endpoint.start();

            final TransferGateway gateway = connect(pair, endpoint, TransferGateway.class);

            final NonSerializableObject argument = new NonSerializableObject(1);
            await(gateway.accept(argument));
            assertThat(endpoint.getReceived().poll()).isSameAs(argument);

            final NonSerializableObject told = new NonSerializableObject(2);
            gateway.send(told);
            assertThat(endpoint.getReceived().poll(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS))
                    .isSameAs(told);

            final NonSerializableObject echoed = new NonSerializableObject(3);
            assertThat(await(gateway.echo(echoed))).isSameAs(echoed);
        }

        // M-20: Local calls pass references: the force-serialization switch
        // contract: with forced serialization the arguments of local calls are serialized, so
        // the endpoint receives copies
        @Topology.SameService
        void forcedSerializationCopiesArgumentsOfLocalCalls(Topology topology) throws Exception {
            final RpcService service = serviceWithForcedSerialization(topology);
            final TransferEndpoint endpoint = new TransferEndpoint(service);
            endpoint.start();

            final TransferGateway gateway = endpoint.getSelfGateway(TransferGateway.class);

            final SerializablePayload argument = new SerializablePayload(1);
            await(gateway.accept(argument));
            assertThat(endpoint.getReceived().poll()).isEqualTo(argument).isNotSameAs(argument);
        }

        // contract: with forced serialization the results of local calls are serialized, so the
        // caller receives copies
        @Topology.SameService
        void forcedSerializationCopiesResultsOfLocalCalls(Topology topology) throws Exception {
            final RpcService service = serviceWithForcedSerialization(topology);
            final TransferEndpoint endpoint = new TransferEndpoint(service);
            endpoint.start();

            final TransferGateway gateway = endpoint.getSelfGateway(TransferGateway.class);

            final SerializablePayload argument = new SerializablePayload(1);
            assertThat(await(gateway.echo(argument))).isEqualTo(argument).isNotSameAs(argument);
        }

        // contract: forced serialization does not apply to methods marked as local
        @Topology.SameService
        void forcedSerializationSkipsLocalMethods(Topology topology) throws Exception {
            final RpcService service = serviceWithForcedSerialization(topology);
            final TransferEndpoint endpoint = new TransferEndpoint(service);
            endpoint.start();

            final TransferGateway gateway = endpoint.getSelfGateway(TransferGateway.class);

            final NonSerializableObject localArgument = new NonSerializableObject(2);
            await(gateway.acceptLocal(localArgument));
            assertThat(endpoint.getReceived().poll()).isSameAs(localArgument);
        }

        // contract: with forced serialization a non-serializable argument of a local call fails
        // at the caller
        @Topology.SameService
        void forcedSerializationRejectsNonSerializableArgumentOfLocalCall(Topology topology)
                throws Exception {
            final RpcService service = serviceWithForcedSerialization(topology);
            final TransferEndpoint endpoint = new TransferEndpoint(service);
            endpoint.start();

            final TransferGateway gateway = endpoint.getSelfGateway(TransferGateway.class);

            assertThatThrownBy(() -> gateway.accept(new NonSerializableObject(1)))
                    .isInstanceOf(IOException.class);
        }

        // contract: forced serialization does not apply to runnables and callables which the
        // endpoint sends to its own main thread
        @Topology.SameService
        void forcedSerializationDoesNotApplyToMainThreadExecution(Topology topology)
                throws Exception {
            final RpcService service = serviceWithForcedSerialization(topology);
            final TransferEndpoint endpoint = new TransferEndpoint(service);
            endpoint.start();

            final NonSerializableObject result = new NonSerializableObject(1);
            assertThat(await(endpoint.callInMainThread(() -> result, TIMEOUT))).isSameAs(result);

            final CompletableFuture<Void> ran = new CompletableFuture<>();
            endpoint.runInMainThread(() -> ran.complete(null));
            await(ran);
        }

        private RpcService serviceWithForcedSerialization(Topology topology) throws Exception {
            final Configuration configuration = configuration();
            configuration.set(RpcOptions.FORCE_RPC_INVOCATION_SERIALIZATION, true);
            return topology == Topology.LOCAL
                    ? localService(configuration)
                    : remoteService(configuration);
        }
    }

    // ------------------------------------------------------------------------
    //  Remote invocation
    // ------------------------------------------------------------------------

    /** Calls between two services. */
    @Nested
    class RemoteInvocation {

        // contract: a remote call transfers copies of arguments and results
        @Topology.TwoServices
        void argumentsAndResultsAreCopies(Topology topology) throws Exception {
            final ServicePair pair = services(topology);
            final TransferEndpoint endpoint = new TransferEndpoint(pair.server);
            endpoint.start();

            final TransferGateway gateway = connect(pair, endpoint, TransferGateway.class);

            final SerializablePayload argument = new SerializablePayload(1);
            await(gateway.accept(argument));
            assertThat(endpoint.getReceived().poll()).isEqualTo(argument).isNotSameAs(argument);
            assertThat(await(gateway.echo(argument))).isEqualTo(argument).isNotSameAs(argument);
        }

        // ported from MessageSerializationTest#testNonSerializableRemoteMessageTransfer
        @Topology.TwoServices
        void nonSerializableArgumentFailsAtCallerWithIOException(Topology topology)
                throws Exception {
            final ServicePair pair = services(topology);
            final TransferEndpoint endpoint = new TransferEndpoint(pair.server);
            endpoint.start();

            final TransferGateway gateway = connect(pair, endpoint, TransferGateway.class);

            assertThatThrownBy(() -> gateway.accept(new Object())).isInstanceOf(IOException.class);
        }

        // contract: a non-serializable argument of a fire-and-forget call fails at the caller
        // with an IOException in the cause chain
        @Topology.TwoServices
        void nonSerializableArgumentOfFireAndForgetCallFailsAtCaller(Topology topology)
                throws Exception {
            final ServicePair pair = services(topology);
            final TransferEndpoint endpoint = new TransferEndpoint(pair.server);
            endpoint.start();

            final TransferGateway gateway = connect(pair, endpoint, TransferGateway.class);

            assertThatThrownBy(() -> gateway.send(new NonSerializableObject(1)))
                    .satisfies(FlinkAssertions.anyCauseMatches(IOException.class));

            // the gateway stays usable
            gateway.send(new SerializablePayload(2));
            assertThat(endpoint.getReceived().poll(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS))
                    .isEqualTo(new SerializablePayload(2));
        }

        // contract: a non-serializable argument of a call with a future result fails at the
        // caller, by throwing or through the future, with an IOException in the cause chain
        @Topology.TwoServices
        void nonSerializableArgumentOfAskFailsAtCaller(Topology topology) throws Exception {
            final ServicePair pair = services(topology);
            final TransferEndpoint endpoint = new TransferEndpoint(pair.server);
            endpoint.start();

            final TransferGateway gateway = connect(pair, endpoint, TransferGateway.class);

            Throwable failure;
            try {
                failure = awaitFailure(gateway.echo(new NonSerializableObject(1)));
            } catch (Throwable thrownByCall) {
                failure = thrownByCall;
            }
            assertThat(failure).satisfies(FlinkAssertions.anyCauseMatches(IOException.class));

            // the gateway stays usable
            assertThat(await(gateway.echo(5))).isEqualTo(5);
        }

        // M-16: A response that cannot be deserialized
        // ported from PekkoRpcActorTest#testResultFutureFailsOnDeserializationError
        @Topology.TwoServices
        void resultFutureFailsWithRpcExceptionOnDeserializationError(Topology topology)
                throws Exception {
            final ServicePair pair = services(topology);
            final FailingEndpoint endpoint = new FailingEndpoint(pair.server);
            endpoint.start();

            final FailingGateway gateway = connect(pair, endpoint, FailingGateway.class);

            assertThat(awaitFailure(gateway.undeserializableResult()))
                    .isInstanceOf(RpcException.class);
            assertThat(await(gateway.healthy())).isEqualTo(1);
        }

        // M-21: A result that is not serializable
        // contract: a result which cannot be serialized fails the call with an RpcException
        // instead of a timeout
        @Topology.TwoServices
        void resultFutureFailsWithRpcExceptionOnSerializationError(Topology topology)
                throws Exception {
            final ServicePair pair = services(topology);
            final FailingEndpoint endpoint = new FailingEndpoint(pair.server);
            endpoint.start();

            final FailingGateway gateway = connect(pair, endpoint, FailingGateway.class);

            assertThat(awaitFailure(gateway.nonSerializableResult(TIMEOUT)))
                    .isInstanceOf(RpcException.class);
            assertThat(await(gateway.healthy())).isEqualTo(1);
        }

        // contract: a call whose exception cannot be serialized completes exceptionally within
        // its timeout and leaves the gateway usable
        @Topology.TwoServices
        void nonSerializableExceptionDoesNotHangTheCall(Topology topology) throws Exception {
            final ServicePair pair = services(topology);
            final FailingEndpoint endpoint = new FailingEndpoint(pair.server);
            endpoint.start();

            final FailingGateway gateway = connect(pair, endpoint, FailingGateway.class);

            final Duration callTimeout = Duration.ofSeconds(3L);
            final long start = System.nanoTime();
            final Throwable failure = awaitFailure(gateway.throwingNonSerializable(callTimeout));
            final Duration elapsed = elapsedSince(start);
            record(
                    "non-serializable exception thrown by a remote RPC method (" + topology + ")",
                    describe(failure, elapsed));

            assertThat(elapsed).isLessThan(callTimeout.plus(SLACK));
            assertThat(await(gateway.healthy())).isEqualTo(1);
        }
    }

    // ------------------------------------------------------------------------
    //  Ordering
    // ------------------------------------------------------------------------

    /** Per-sender ordering of the calls to one endpoint. */
    @Nested
    class Ordering {

        private static final int CALLS = 10_000;

        private static final int SENDERS = 8;

        private static final int CALLS_PER_SENDER = 2_500;

        // contract: fire-and-forget calls from one thread arrive in the order they were made
        @Topology.All
        void fireAndForgetCallsOfOneSenderArriveInOrder(Topology topology) throws Exception {
            final ServicePair pair = services(topology);
            final SequenceEndpoint endpoint = new SequenceEndpoint(pair.server, CALLS);
            endpoint.start();

            final SequenceGateway gateway = connect(pair, endpoint, SequenceGateway.class);
            for (int i = 0; i < CALLS; i++) {
                gateway.tellSequence(0, i);
            }

            await(endpoint.getAllReceived());
            assertThat(endpoint.getArrivals(0)).isEqualTo(sequence(CALLS));
        }

        // contract: calls with a result from one thread arrive in the order they were made
        @Topology.All
        void askCallsOfOneSenderArriveInOrder(Topology topology) throws Exception {
            final ServicePair pair = services(topology);
            final SequenceEndpoint endpoint = new SequenceEndpoint(pair.server, CALLS);
            endpoint.start();

            final SequenceGateway gateway = connect(pair, endpoint, SequenceGateway.class);
            final List<CompletableFuture<Integer>> results = new ArrayList<>(CALLS);
            for (int i = 0; i < CALLS; i++) {
                results.add(gateway.askSequence(0, i));
            }

            await(endpoint.getAllReceived());
            assertThat(endpoint.getArrivals(0)).isEqualTo(sequence(CALLS));
            for (int i = 0; i < CALLS; i++) {
                assertThat(await(results.get(i))).isEqualTo(i);
            }
        }

        // M-01: Per-pair FIFO across message kinds
        // contract: fire-and-forget calls and calls with a result from one thread keep their
        // relative order
        @Topology.All
        void mixedCallsOfOneSenderArriveInOrder(Topology topology) throws Exception {
            final ServicePair pair = services(topology);
            final SequenceEndpoint endpoint = new SequenceEndpoint(pair.server, CALLS);
            endpoint.start();

            final SequenceGateway gateway = connect(pair, endpoint, SequenceGateway.class);
            sendMixed(gateway, 0, CALLS);

            await(endpoint.getAllReceived());
            assertThat(endpoint.getArrivals(0)).isEqualTo(sequence(CALLS));
        }

        // contract: calls from several threads through one gateway keep the order of each thread
        @Topology.All
        void callsOfConcurrentSendersKeepPerSenderOrder(Topology topology) throws Exception {
            final ServicePair pair = services(topology);
            final SequenceEndpoint endpoint =
                    new SequenceEndpoint(pair.server, SENDERS * CALLS_PER_SENDER);
            endpoint.start();

            final SequenceGateway gateway = connect(pair, endpoint, SequenceGateway.class);
            final ExecutorService senders = executor(SENDERS);
            final CountDownLatch startSignal = new CountDownLatch(1);
            final List<Future<?>> sent = new ArrayList<>();
            for (int sender = 0; sender < SENDERS; sender++) {
                final int senderId = sender;
                sent.add(
                        senders.submit(
                                () -> {
                                    startSignal.await();
                                    sendMixed(gateway, senderId, CALLS_PER_SENDER);
                                    return null;
                                }));
            }
            startSignal.countDown();
            for (Future<?> future : sent) {
                future.get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            }

            await(endpoint.getAllReceived());
            for (int sender = 0; sender < SENDERS; sender++) {
                assertThat(endpoint.getArrivals(sender))
                        .as("arrivals of sender %s", sender)
                        .isEqualTo(sequence(CALLS_PER_SENDER));
            }
        }

        // contract: after the peer was replaced by a new service on the same address, the calls
        // through a new gateway arrive in order and no call of the old gateway arrives at the new
        // endpoint
        @Test
        void callsArriveInOrderAcrossReconnect() throws Exception {
            final int calls = 1_000;
            final RpcService client = remoteService();
            final RpcService firstServer = remoteService();
            final int port = firstServer.getPort();

            final SequenceEndpoint firstEndpoint =
                    new SequenceEndpoint(firstServer, "ordered", calls);
            firstEndpoint.start();
            final SequenceGateway firstGateway =
                    await(client.connect(firstEndpoint.getAddress(), SequenceGateway.class));
            sendMixed(firstGateway, 0, calls);
            await(firstEndpoint.getAllReceived());
            assertThat(firstEndpoint.getArrivals(0)).isEqualTo(sequence(calls));

            closeService(firstServer);
            final RpcService secondServer = remoteServiceOnPort(configuration(), port);
            final SequenceEndpoint secondEndpoint =
                    new SequenceEndpoint(secondServer, "ordered", calls);
            secondEndpoint.start();
            assertThat(secondEndpoint.getAddress()).isEqualTo(firstEndpoint.getAddress());

            final SequenceGateway secondGateway =
                    connectEventually(client, secondEndpoint.getAddress(), SequenceGateway.class);
            sendMixed(secondGateway, 1, calls);
            await(secondEndpoint.getAllReceived());

            assertThat(secondEndpoint.getArrivals(1)).isEqualTo(sequence(calls));
            assertThat(secondEndpoint.getArrivals(0)).isEmpty();
        }

        private void sendMixed(SequenceGateway gateway, int sender, int calls) {
            for (int i = 0; i < calls; i++) {
                if (i % 2 == 0) {
                    gateway.tellSequence(sender, i);
                } else {
                    gateway.askSequence(sender, i);
                }
            }
        }

        private List<Integer> sequence(int length) {
            return IntStream.range(0, length).boxed().collect(Collectors.toList());
        }
    }

    // ------------------------------------------------------------------------
    //  Main thread
    // ------------------------------------------------------------------------

    /** Single-threaded execution of everything that runs in an endpoint. */
    @Nested
    class MainThread {

        // ported from MainThreadValidationTest#failIfNotInMainThread
        @Test
        void rpcMethodRunsInMainThreadAndDirectCallDoesNot() throws Exception {
            assumeTrue(assertionsEnabled(), "The main thread check needs assertions.");
            final MainThreadValidatingEndpoint endpoint =
                    new MainThreadValidatingEndpoint(localService());
            endpoint.start();

            // this works, because it is executed as an RPC call
            await(
                    endpoint.getSelfGateway(MainThreadValidatingGateway.class)
                            .someConcurrencyCriticalFunction());

            // this fails, because it is executed directly
            assertThatThrownBy(endpoint::someConcurrencyCriticalFunction)
                    .isInstanceOf(AssertionError.class);
        }

        // contract: an RPC method called from another service runs in the main thread
        @Test
        void rpcMethodCalledRemotelyRunsInMainThread() throws Exception {
            final ServicePair pair = services(Topology.REMOTE);
            final MainThreadValidatingEndpoint endpoint =
                    new MainThreadValidatingEndpoint(pair.server);
            endpoint.start();

            await(
                    connect(pair, endpoint, MainThreadValidatingGateway.class)
                            .someConcurrencyCriticalFunction());
        }

        // M-06: onStart runs in the main thread before any message
        // ported from PekkoRpcActorTest#testOnStopExecutedByMainThread; onStart is new
        @Test
        void onStartAndOnStopRunInMainThread() throws Exception {
            final MainThreadValidatingEndpoint endpoint =
                    new MainThreadValidatingEndpoint(localService());
            endpoint.start();
            await(endpoint.getOnStartValidated());

            await(endpoint.closeAsync());
            await(endpoint.getOnStopValidated());
        }

        // ported from RpcEndpointTest#testExecute
        @Test
        void mainThreadExecutorRunsInMainThread() throws Exception {
            final ValueEndpoint endpoint = new ValueEndpoint(localService(), 1);
            endpoint.start();

            final CompletableFuture<Void> executed = new CompletableFuture<>();
            endpoint.mainThreadExecutor().execute(() -> validateMainThread(endpoint, executed));

            await(executed);
        }

        // contract: runAsync runs the runnable in the main thread
        @Test
        void runAsyncRunsInMainThread() throws Exception {
            final ValueEndpoint endpoint = new ValueEndpoint(localService(), 1);
            endpoint.start();

            final CompletableFuture<Void> executed = new CompletableFuture<>();
            endpoint.runInMainThread(() -> validateMainThread(endpoint, executed));

            await(executed);
        }

        // contract: scheduleRunAsync runs the runnable in the main thread
        @Test
        void scheduleRunAsyncRunsInMainThread() throws Exception {
            final ValueEndpoint endpoint = new ValueEndpoint(localService(), 1);
            endpoint.start();

            final CompletableFuture<Void> executed = new CompletableFuture<>();
            endpoint.scheduleInMainThread(
                    () -> validateMainThread(endpoint, executed), Duration.ofMillis(10L));

            await(executed);
        }

        // ported from RpcEndpointTest#testCallAsync
        @Test
        void callAsyncRunsInMainThreadAndReturnsResult() throws Exception {
            final ValueEndpoint endpoint = new ValueEndpoint(localService(), 1);
            endpoint.start();

            final CompletableFuture<Integer> result =
                    endpoint.callInMainThread(
                            () -> {
                                endpoint.validateRunsInMainThread();
                                return 12345;
                            },
                            Duration.ofSeconds(10L));

            assertThat(await(result)).isEqualTo(12345);
        }

        // ported from RpcEndpointTest#testCallAsyncTimeout
        @Test
        void callAsyncFailsWithTimeoutException() throws Exception {
            final ValueEndpoint endpoint = new ValueEndpoint(localService(), 1);
            endpoint.start();
            final CountDownLatch release = new CountDownLatch(1);

            try {
                final CompletableFuture<Integer> result =
                        endpoint.callInMainThread(
                                () -> {
                                    release.await();
                                    return 12345;
                                },
                                Duration.ofMillis(100L));

                assertThat(awaitFailure(result)).isInstanceOf(TimeoutException.class);
            } finally {
                release.countDown();
            }
        }

        // contract: a failing callable fails the future of callAsync with the original exception
        @Test
        void callAsyncPropagatesException() throws Exception {
            final ValueEndpoint endpoint = new ValueEndpoint(localService(), 1);
            endpoint.start();

            final CompletableFuture<Integer> result =
                    endpoint.callInMainThread(
                            () -> {
                                throw new ContractTestException("callable failed");
                            },
                            TIMEOUT);

            assertThat(awaitFailure(result))
                    .isInstanceOf(ContractTestException.class)
                    .hasMessage("callable failed");
        }

        // M-08: Main-thread scheduling: unit, early firing, cancel, discard on stop
        // ported from PekkoRpcActorTest#testScheduling
        @Test
        void mainThreadExecutorHonoursDelay() throws Exception {
            final SchedulingEndpoint endpoint = new SchedulingEndpoint(localService());
            endpoint.start();
            final SchedulingGateway gateway = endpoint.getSelfGateway(SchedulingGateway.class);

            final CompletableFuture<Void> scheduleRunnableFuture = new CompletableFuture<>();
            final CompletableFuture<Void> scheduleCallableFuture = new CompletableFuture<>();
            final CompletableFuture<Void> executeFuture = new CompletableFuture<>();

            final long scheduleTime = System.nanoTime();
            gateway.schedule(scheduleRunnableFuture, scheduleCallableFuture, executeFuture);

            final long minimumEnd =
                    scheduleTime + Duration.ofMillis(SchedulingEndpoint.DELAY_MILLIS).toNanos();
            assertThat(awaitCompletionTime(scheduleRunnableFuture))
                    .isGreaterThanOrEqualTo(minimumEnd);
            assertThat(awaitCompletionTime(scheduleCallableFuture))
                    .isGreaterThanOrEqualTo(minimumEnd);
            await(executeFuture);
        }

        // ported from AsyncCallsTest#testScheduleWithDelay and #testFencedScheduleWithDelay
        @ParameterizedTest
        @ValueSource(booleans = {false, true})
        void scheduleRunAsyncHonoursDelay(boolean fenced) throws Exception {
            final GuardedTestEndpoint endpoint = guardedEndpoint(localService(), fenced);
            final ExecutionGuard guard = endpoint.getGuard();
            final long delayMillis = 50L;
            final CompletableFuture<Long> ranAt = new CompletableFuture<>();

            endpoint.runInMainThread(guard::execute);
            final long start = System.nanoTime();
            endpoint.scheduleInMainThread(
                    () -> {
                        guard.execute();
                        ranAt.complete(System.nanoTime());
                    },
                    Duration.ofMillis(delayMillis));

            assertThat(await(ranAt) - start)
                    .as("call was not properly delayed")
                    .isGreaterThanOrEqualTo(Duration.ofMillis(delayMillis).toNanos());
            assertThat(guard.getViolation()).isNull();
        }

        // ported from AsyncCallsTest#testScheduleWithNoDelay and #testFencedScheduleWithNoDelay
        @ParameterizedTest
        @ValueSource(booleans = {false, true})
        void rpcsAndAsyncRunnablesDoNotRunConcurrently(boolean fenced) throws Exception {
            final GuardedTestEndpoint endpoint = guardedEndpoint(localService(), fenced);
            final ExecutionGuard guard = endpoint.getGuard();
            final GuardedGateway gateway = endpoint.getSelfGateway(GuardedGateway.class);

            gateway.tellGuarded();
            gateway.tellGuarded();
            gateway.tellGuarded();
            for (int i = 0; i < 10000; i++) {
                endpoint.runInMainThread(guard::execute);
            }
            final CompletableFuture<String> result =
                    endpoint.callInMainThread(
                            () -> {
                                guard.execute();
                                return "test";
                            },
                            TIMEOUT);

            assertThat(await(result)).isEqualTo("test");
            assertThat(guard.getExecutions()).isEqualTo(10004);
            assertThat(guard.getViolation()).isNull();
        }

        // M-07: Single-threaded execution and validateRunsInMainThread
        // contract: under load from several threads, RPC methods, runAsync, callAsync and
        // scheduleRunAsync of one endpoint all run in the main thread and never concurrently
        @ParameterizedTest
        @ValueSource(booleans = {false, true})
        void nothingRunsConcurrentlyUnderLoad(boolean fenced) throws Exception {
            final int threads = 8;
            final int rounds = 500;
            final int executions = threads * rounds * 5;
            final ServicePair pair = services(Topology.REMOTE);
            final GuardedTestEndpoint endpoint = guardedEndpoint(pair.server, fenced);
            final ExecutionGuard guard = endpoint.getGuard();
            // the calls of the unfenced gateway arrive from another service
            final GuardedGateway gateway =
                    fenced
                            ? endpoint.getSelfGateway(GuardedGateway.class)
                            : await(
                                    pair.client.connect(
                                            endpoint.getAddress(), GuardedGateway.class));
            // counts everything but the fire-and-forget calls
            final CountDownLatch executed = new CountDownLatch(threads * rounds * 4);
            final Runnable work =
                    () -> {
                        guard.execute();
                        executed.countDown();
                    };

            final ExecutorService callers = executor(threads);
            final CountDownLatch startSignal = new CountDownLatch(1);
            final List<Future<?>> done = new ArrayList<>();
            for (int thread = 0; thread < threads; thread++) {
                done.add(
                        callers.submit(
                                () -> {
                                    startSignal.await();
                                    for (int round = 0; round < rounds; round++) {
                                        gateway.tellGuarded();
                                        gateway.askGuarded().thenRun(executed::countDown);
                                        endpoint.runInMainThread(work);
                                        endpoint.callInMainThread(
                                                () -> {
                                                    work.run();
                                                    return null;
                                                },
                                                TIMEOUT);
                                        endpoint.scheduleInMainThread(work, Duration.ofMillis(1L));
                                    }
                                    return null;
                                }));
            }
            startSignal.countDown();
            for (Future<?> future : done) {
                future.get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            }

            assertThat(executed.await(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)).isTrue();
            // wait for the fire-and-forget calls which may still be on their way
            final long deadline = System.nanoTime() + TIMEOUT.toNanos();
            while (guard.getExecutions() < executions && System.nanoTime() < deadline) {
                Thread.sleep(10L);
            }
            assertThat(guard.getExecutions()).isEqualTo(executions);
            assertThat(guard.getViolation()).isNull();
        }

        // contract: a runnable scheduled with scheduleRunAsync does not run after the endpoint
        // terminated
        @Test
        void scheduleRunAsyncIsCancelledOnStop() throws Exception {
            final ValueEndpoint endpoint = new ValueEndpoint(localService(), 1);
            endpoint.start();
            final long delayMillis = 300L;
            final CountDownLatch ran = new CountDownLatch(1);

            endpoint.scheduleInMainThread(ran::countDown, Duration.ofMillis(delayMillis));
            await(endpoint.closeAsync());

            assertThat(ran.await(3 * delayMillis, TimeUnit.MILLISECONDS)).isFalse();
        }

        // contract: a task scheduled with the main thread executor does not run after the
        // endpoint terminated
        @Test
        void mainThreadExecutorScheduleIsCancelledOnStop() throws Exception {
            final ValueEndpoint endpoint = new ValueEndpoint(localService(), 1);
            endpoint.start();
            final long delayMillis = 300L;
            final CountDownLatch ran = new CountDownLatch(1);

            final CompletableFuture<Void> scheduled = new CompletableFuture<>();
            endpoint.runInMainThread(
                    () -> {
                        endpoint.mainThreadExecutor()
                                .schedule(ran::countDown, delayMillis, TimeUnit.MILLISECONDS);
                        scheduled.complete(null);
                    });
            await(scheduled);
            await(endpoint.closeAsync());

            assertThat(ran.await(3 * delayMillis, TimeUnit.MILLISECONDS)).isFalse();
        }

        private long awaitCompletionTime(CompletableFuture<Void> future) throws Exception {
            final CompletableFuture<Long> completionTime =
                    future.thenApply(ignored -> System.nanoTime());
            return await(completionTime);
        }

        private void validateMainThread(RpcEndpoint endpoint, CompletableFuture<Void> result) {
            try {
                endpoint.validateRunsInMainThread();
                result.complete(null);
            } catch (Throwable t) {
                result.completeExceptionally(t);
            }
        }

        private GuardedTestEndpoint guardedEndpoint(RpcService service, boolean fenced) {
            final GuardedTestEndpoint endpoint =
                    fenced ? new FencedGuardedEndpoint(service) : new GuardedEndpoint(service);
            endpoint.start();
            return endpoint;
        }
    }

    // ------------------------------------------------------------------------
    //  Fencing
    // ------------------------------------------------------------------------

    /** Fencing tokens. */
    @Nested
    class Fencing {

        // M-36: Fencing rejects a wrong or unset token without executing the call
        // ported from FencedRpcEndpointTest#testFencing
        @Topology.All
        void callWithWrongFencingTokenIsRejected(Topology topology) throws Exception {
            final ServicePair pair = services(topology);
            final UUID fencingToken = UUID.randomUUID();
            final UUID wrongFencingToken = UUID.randomUUID();
            final FencedValueEndpoint endpoint =
                    new FencedValueEndpoint(pair.server, "barfoo", fencingToken);
            endpoint.start();

            final FencedValueGateway properGateway =
                    await(
                            pair.client.connect(
                                    endpoint.getAddress(), fencingToken, FencedValueGateway.class));
            final FencedValueGateway wrongGateway =
                    await(
                            pair.client.connect(
                                    endpoint.getAddress(),
                                    wrongFencingToken,
                                    FencedValueGateway.class));

            assertThat(await(properGateway.foobar(TIMEOUT))).isEqualTo("barfoo");
            assertThat(awaitFailure(wrongGateway.foobar(TIMEOUT)))
                    .isInstanceOf(FencingTokenException.class);
        }

        // ported from FencedRpcEndpointTest#testUnfencedRemoteGateway; pins the current
        // behaviour: the call is rejected with an RpcRuntimeException and the gateway cannot
        // report a fencing token
        @Topology.All
        void callThroughUnfencedGatewayIsRejected(Topology topology) throws Exception {
            final ServicePair pair = services(topology);
            final FencedValueEndpoint endpoint =
                    new FencedValueEndpoint(pair.server, "foobar", UUID.randomUUID());
            endpoint.start();

            final FencedValueGateway unfencedGateway =
                    await(pair.client.connect(endpoint.getAddress(), FencedValueGateway.class));

            assertThat(awaitFailure(unfencedGateway.foobar(TIMEOUT)))
                    .isInstanceOf(RpcRuntimeException.class);
            assertThatThrownBy(unfencedGateway::getFencingToken)
                    .isInstanceOf(UnsupportedOperationException.class);
        }

        // contract: a fenced gateway reports the token it was connected with, the self gateway
        // the token of the endpoint
        @Topology.All
        void gatewayReportsItsFencingToken(Topology topology) throws Exception {
            final ServicePair pair = services(topology);
            final UUID fencingToken = UUID.randomUUID();
            final UUID otherFencingToken = UUID.randomUUID();
            final FencedValueEndpoint endpoint =
                    new FencedValueEndpoint(pair.server, "barfoo", fencingToken);
            endpoint.start();

            final FencedValueGateway gateway =
                    await(
                            pair.client.connect(
                                    endpoint.getAddress(),
                                    otherFencingToken,
                                    FencedValueGateway.class));
            final FencedValueGateway selfGateway =
                    endpoint.getSelfGateway(FencedValueGateway.class);

            assertThat(gateway.getFencingToken()).isEqualTo(otherFencingToken);
            assertThat(selfGateway.getFencingToken()).isEqualTo(fencingToken);
            assertThat(await(selfGateway.foobar(TIMEOUT))).isEqualTo("barfoo");
        }

        // contract: an endpoint which replaces a terminated endpoint of the same name with a new
        // token rejects the old token
        @Topology.All
        void successorEndpointWithNewTokenRejectsOldToken(Topology topology) throws Exception {
            final ServicePair pair = services(topology);
            final UUID oldToken = UUID.randomUUID();
            final UUID newToken = UUID.randomUUID();
            final FencedValueEndpoint oldEndpoint =
                    new FencedValueEndpoint(pair.server, "leader", "old", oldToken);
            oldEndpoint.start();
            final String address = oldEndpoint.getAddress();
            assertThat(
                            await(
                                    await(
                                                    pair.client.connect(
                                                            address,
                                                            oldToken,
                                                            FencedValueGateway.class))
                                            .foobar(TIMEOUT)))
                    .isEqualTo("old");
            await(oldEndpoint.closeAsync());

            final FencedValueEndpoint newEndpoint =
                    new FencedValueEndpoint(pair.server, "leader", "new", newToken);
            newEndpoint.start();
            assertThat(newEndpoint.getAddress()).isEqualTo(address);

            final FencedValueGateway withOldToken =
                    await(pair.client.connect(address, oldToken, FencedValueGateway.class));
            final FencedValueGateway withNewToken =
                    await(pair.client.connect(address, newToken, FencedValueGateway.class));

            assertThat(awaitFailure(withOldToken.foobar(TIMEOUT)))
                    .isInstanceOf(FencingTokenException.class);
            assertThat(await(withNewToken.foobar(TIMEOUT))).isEqualTo("new");
        }

        // contract: when the endpoint reports a new fencing token, later calls are checked
        // against the new token
        @Topology.All
        void changedFencingTokenAppliesToLaterCalls(Topology topology) throws Exception {
            final ServicePair pair = services(topology);
            final UUID oldToken = UUID.randomUUID();
            final UUID newToken = UUID.randomUUID();
            final MutableTokenEndpoint endpoint =
                    new MutableTokenEndpoint(pair.server, "value", oldToken);
            endpoint.start();

            final FencedValueGateway withOldToken =
                    await(
                            pair.client.connect(
                                    endpoint.getAddress(), oldToken, FencedValueGateway.class));
            final FencedValueGateway withNewToken =
                    await(
                            pair.client.connect(
                                    endpoint.getAddress(), newToken, FencedValueGateway.class));
            final FencedValueGateway selfGateway =
                    endpoint.getSelfGateway(FencedValueGateway.class);

            assertThat(await(withOldToken.foobar(TIMEOUT))).isEqualTo("value");
            assertThat(awaitFailure(withNewToken.foobar(TIMEOUT)))
                    .isInstanceOf(FencingTokenException.class);

            endpoint.setFencingToken(newToken);

            assertThat(awaitFailure(withOldToken.foobar(TIMEOUT)))
                    .isInstanceOf(FencingTokenException.class);
            assertThat(await(withNewToken.foobar(TIMEOUT))).isEqualTo("value");
            assertThat(selfGateway.getFencingToken()).isEqualTo(newToken);
            assertThat(await(selfGateway.foobar(TIMEOUT))).isEqualTo("value");
        }
    }

    // ------------------------------------------------------------------------
    //  Lifecycle
    // ------------------------------------------------------------------------

    /** Start, stop and termination of endpoints and services. */
    @Nested
    class Lifecycle {

        // ported from PekkoRpcActorTest#testMessageDiscarding
        @Topology.SameService
        void selfGatewayCallBeforeStartFailsWithEndpointNotStartedException(Topology topology)
                throws Exception {
            final ValueEndpoint endpoint = new ValueEndpoint(services(topology).server, 42);
            final ValueGateway gateway = endpoint.getSelfGateway(ValueGateway.class);

            assertThat(awaitFailure(gateway.foobar()))
                    .isInstanceOf(EndpointNotStartedException.class);

            endpoint.setValue(1337);
            endpoint.start();

            assertThat(await(gateway.foobar())).isEqualTo(1337);
        }

        // M-05: Messages that arrive before the endpoint has started
        // contract: a gateway can be connected to an endpoint which is not started; its calls
        // fail with an EndpointNotStartedException until the endpoint is started
        @Topology.All
        void callBeforeStartFailsWithEndpointNotStartedException(Topology topology)
                throws Exception {
            final ServicePair pair = services(topology);
            final ValueEndpoint endpoint = new ValueEndpoint(pair.server, 42);
            final ValueGateway gateway = connect(pair, endpoint, ValueGateway.class);

            assertThat(awaitFailure(gateway.foobar()))
                    .isInstanceOf(EndpointNotStartedException.class);

            endpoint.start();

            assertThat(await(gateway.foobar())).isEqualTo(42);
        }

        // contract: fire-and-forget calls made before the start are discarded, not delivered
        // after the start
        @Topology.All
        void fireAndForgetCallBeforeStartIsDiscarded(Topology topology) throws Exception {
            final ServicePair pair = services(topology);
            final TransferEndpoint endpoint = new TransferEndpoint(pair.server);
            final TransferGateway gateway = connect(pair, endpoint, TransferGateway.class);

            gateway.send(1);
            // the rejected call proves that the endpoint handled everything sent before it
            assertThat(awaitFailure(gateway.echo(0)))
                    .isInstanceOf(EndpointNotStartedException.class);
            endpoint.start();
            gateway.send(2);

            assertThat(endpoint.getReceived().poll(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS))
                    .isEqualTo(2);
            assertThat(endpoint.getReceived()).isEmpty();
        }

        // M-25: Calls to a stopped endpoint or a gone service fail fast
        // ported from PekkoRpcServiceTest#failsRpcResultImmediatelyIfEndpointIsStopped and
        // RemotePekkoRpcActorTest#failsRpcResultImmediatelyIfEndpointIsStopped
        @Topology.All
        void callToStoppedEndpointFailsWithRecipientUnreachableException(Topology topology)
                throws Exception {
            final ServicePair pair = services(topology);
            final SerializedValueEndpoint endpoint = new SerializedValueEndpoint(pair.server);
            endpoint.start();
            final SerializedValueGateway gateway =
                    connect(pair, endpoint, SerializedValueGateway.class);

            await(endpoint.closeAsync());

            assertThat(awaitFailure(gateway.getSerializedValue()))
                    .isInstanceOf(RecipientUnreachableException.class);
        }

        // contract: a fire-and-forget call to a stopped endpoint does not throw
        @Topology.All
        void fireAndForgetCallToStoppedEndpointDoesNotThrow(Topology topology) throws Exception {
            final ServicePair pair = services(topology);
            final TransferEndpoint endpoint = new TransferEndpoint(pair.server);
            endpoint.start();
            final TransferGateway gateway = connect(pair, endpoint, TransferGateway.class);

            await(endpoint.closeAsync());
            gateway.send(1);

            assertThat(endpoint.getReceived()).isEmpty();
        }

        // ported from
        // RemotePekkoRpcActorTest#failsRpcResultImmediatelyIfRemoteRpcServiceIsNotAvailable
        @Topology.TwoServices
        void callToStoppedServiceFailsWithRecipientUnreachableException(Topology topology)
                throws Exception {
            final ServicePair pair = services(topology);
            final SerializedValueEndpoint endpoint = new SerializedValueEndpoint(pair.server);
            endpoint.start();
            final SerializedValueGateway gateway =
                    connect(pair, endpoint, SerializedValueGateway.class);

            closeService(pair.server);

            assertThat(awaitFailure(gateway.getSerializedValue()))
                    .isInstanceOf(RecipientUnreachableException.class);
        }

        // ported from PekkoRpcActorTest#testRpcEndpointTerminationFuture
        @Test
        void terminationFutureCompletesAfterClose() throws Exception {
            final RpcService service = localService();
            final ValueEndpoint endpoint = new ValueEndpoint(service, 1);
            endpoint.start();

            final CompletableFuture<Void> terminationFuture = endpoint.getTerminationFuture();
            assertThat(terminationFuture).isNotDone();

            CompletableFuture.runAsync(endpoint::closeAsync, service.getScheduledExecutor());

            await(terminationFuture);
        }

        // contract: an endpoint which was never started terminates when it is closed
        @Test
        void neverStartedEndpointTerminates() throws Exception {
            final ValueEndpoint endpoint = new ValueEndpoint(localService(), 1);

            await(endpoint.closeAsync());
        }

        // ported from PekkoRpcActorTest#testOnStopExceptionPropagation
        @Test
        void failedOnStopFutureFailsTerminationFuture() throws Exception {
            final FailingOnStopEndpoint endpoint = new FailingOnStopEndpoint(localService());
            endpoint.start();

            assertThat(awaitFailure(endpoint.closeAsync())).isInstanceOf(OnStopException.class);
        }

        // contract: an exception thrown by onStop fails the termination future
        @Test
        void exceptionThrownByOnStopFailsTerminationFuture() throws Exception {
            final ThrowingOnStopEndpoint endpoint = new ThrowingOnStopEndpoint(localService());
            endpoint.start();

            assertThat(awaitFailure(endpoint.closeAsync()))
                    .satisfies(FlinkAssertions.anyCauseMatches(ContractTestRuntimeException.class));
        }

        // M-42: Stop sequence: onStop once, in the main thread, after the last handler
        // ported from PekkoRpcActorTest#testActorTerminationWithAsynchronousOnStopAction
        @Test
        void terminationFutureCompletesAfterOnStopFuture() throws Exception {
            final CompletableFuture<Void> onStopFuture = new CompletableFuture<>();
            final AsynchronousOnStopEndpoint endpoint =
                    new AsynchronousOnStopEndpoint(localService(), onStopFuture);
            endpoint.start();

            final CompletableFuture<Void> terminationFuture = endpoint.closeAsync();
            endpoint.getOnStopCalled().await(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            assertThat(terminationFuture).isNotDone();

            onStopFuture.complete(null);

            await(terminationFuture);
        }

        // ported from PekkoRpcActorTest#testMainThreadExecutionOnStop
        @Test
        void mainThreadExecutorWorksWhileStopping() throws Exception {
            final MainThreadExecutorOnStopEndpoint endpoint =
                    new MainThreadExecutorOnStopEndpoint(localService());
            endpoint.start();

            await(endpoint.closeAsync());
        }

        // M-43: What an endpoint handles while it terminates, and nothing after
        // ported from PekkoRpcActorTest#testOnStopFutureCompletionDirectlyTerminatesRpcActor
        @Test
        void completedOnStopFutureStopsProcessingOfFurtherCalls() throws Exception {
            final CompletableFuture<Void> onStopFuture = new CompletableFuture<>();
            final TerminatingAfterOnStopFutureCompletionEndpoint endpoint =
                    new TerminatingAfterOnStopFutureCompletionEndpoint(
                            localService(), onStopFuture);
            endpoint.start();
            final AsyncOperationGateway gateway =
                    endpoint.getSelfGateway(AsyncOperationGateway.class);

            final CompletableFuture<Void> terminationFuture = endpoint.closeAsync();
            assertThat(terminationFuture).isNotDone();

            final CompletableFuture<Integer> firstOperation = gateway.asyncOperation(TIMEOUT);
            final CompletableFuture<Integer> secondOperation = gateway.asyncOperation(TIMEOUT);
            endpoint.getEnterAsyncOperation().await(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);

            // complete the stop operation which should prevent the second operation from being
            // executed
            onStopFuture.complete(null);

            // the termination can only complete after the first operation has completed
            assertThat(terminationFuture).isNotDone();

            endpoint.triggerUnblockAsyncOperation();

            assertThat(await(firstOperation)).isEqualTo(42);
            await(terminationFuture);
            assertThat(endpoint.getNumberAsyncOperationCalls()).isEqualTo(1);
            assertThat(awaitFailure(secondOperation))
                    .isInstanceOf(RecipientUnreachableException.class);
        }

        // ported from PekkoRpcActorTest#testOnStartIsCalledWhenRpcEndpointStarts
        @Test
        void onStartIsCalledWhenEndpointStarts() throws Exception {
            final OnStartEndpoint endpoint = new OnStartEndpoint(localService(), null);

            endpoint.start();

            assertThat(endpoint.getOnStartCalled().await(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS))
                    .isTrue();
        }

        // M-71: Failure of onStart is swallowed
        // ported from PekkoRpcActorTest#testOnStartFails
        @Test
        void failureInOnStartFailsTerminationFuture() throws Exception {
            final FlinkException testException = new FlinkException("Test exception");
            final OnStartEndpoint endpoint = new OnStartEndpoint(localService(), testException);

            endpoint.start();

            assertThat(awaitFailure(endpoint.getTerminationFuture()))
                    .satisfies(
                            FlinkAssertions.anyCauseMatches(
                                    testException.getClass(), testException.getMessage()));
        }

        // ported from PekkoRpcActorTest#callsOnStopOnlyOnce, which sent the internal termination
        // message twice; here the endpoint is closed repeatedly
        @Test
        void onStopIsCalledOnlyOnce() throws Exception {
            final CompletableFuture<Void> onStopFuture = new CompletableFuture<>();
            final AsynchronousOnStopEndpoint endpoint =
                    new AsynchronousOnStopEndpoint(localService(), onStopFuture);
            endpoint.start();

            endpoint.closeAsync();
            endpoint.closeAsync();
            endpoint.getOnStopCalled().await(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            endpoint.closeAsync();

            onStopFuture.complete(null);

            await(endpoint.getTerminationFuture());
            assertThat(endpoint.getNumOnStopCalls()).isEqualTo(1);
        }

        // M-45: Endpoint names: reuse after termination, collisions, illegal characters
        // ported from PekkoRpcActorTest#canReuseEndpointNameAfterTermination
        @Topology.SameService
        void endpointNameCanBeReusedAfterTermination(Topology topology) throws Exception {
            final RpcService service = services(topology).server;
            final SimpleEndpoint first = new SimpleEndpoint(service, "not_unique");
            first.start();
            await(first.closeAsync());

            final SimpleEndpoint second = new SimpleEndpoint(service, "not_unique");
            second.start();

            assertThat(second.getAddress()).isEqualTo(first.getAddress());
        }

        // ported from PekkoRpcActorTest#terminationFutureDoesNotBlockRpcEndpointCreation
        @Test
        void terminationFutureCallbackCanCreateEndpoint() throws Exception {
            final RpcService service = localService();
            final SimpleEndpoint endpoint = new SimpleEndpoint(service, "foobar");

            // creating an endpoint in the callback of the termination future must not block the
            // rpc service
            final CompletableFuture<SimpleEndpoint> successor =
                    endpoint.getTerminationFuture()
                            .thenApply(ignored -> new SimpleEndpoint(service, "foobar2"));
            endpoint.closeAsync();

            await(await(successor).closeAsync());
        }

        // ported from RpcEndpointTest#testRunningState
        @Test
        void startedEndpointIsRunning() throws Exception {
            final RunningStateEndpoint endpoint =
                    new RunningStateEndpoint(
                            localService(), CompletableFuture.completedFuture(null));
            final RunningStateGateway gateway = endpoint.getSelfGateway(RunningStateGateway.class);

            endpoint.start();

            assertThat(await(gateway.queryIsRunningFlag())).isTrue();
        }

        // ported from RpcEndpointTest#testNotRunningState; pins the current behaviour: while the
        // onStop future is pending the endpoint still executes calls, in which it is not running
        @Test
        void stoppingEndpointStillExecutesCallsAndIsNotRunning() throws Exception {
            final CompletableFuture<Void> stopFuture = new CompletableFuture<>();
            final RunningStateEndpoint endpoint =
                    new RunningStateEndpoint(localService(), stopFuture);
            final RunningStateGateway gateway = endpoint.getSelfGateway(RunningStateGateway.class);

            endpoint.start();
            final CompletableFuture<Void> terminationFuture = endpoint.closeAsync();
            assertThat(endpoint.getOnStopCalled().await(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS))
                    .isTrue();

            assertThat(await(gateway.queryIsRunningFlag())).isFalse();
            assertThat(terminationFuture).isNotDone();

            stopFuture.complete(null);
            await(terminationFuture);
        }

        // ported from PekkoRpcActorTest#testActorTerminationWhenServiceShutdown
        @Topology.SameService
        void closingServiceTerminatesItsEndpoints(Topology topology) throws Exception {
            final RpcService service = services(topology).server;
            final SimpleEndpoint started = new SimpleEndpoint(service);
            started.start();
            final SimpleEndpoint notStarted = new SimpleEndpoint(service);

            service.closeAsync();

            await(started.getTerminationFuture());
            await(notStarted.getTerminationFuture());
        }

        // ported from PekkoRpcServiceTest#testRpcServiceShutDownWithRpcEndpoints
        @Test
        void serviceTerminatesAfterOnStopFuturesOfItsEndpoints() throws Exception {
            final RpcService service = localService();
            final int numberOfEndpoints = 5;
            final CountDownLatch onStopCalls = new CountDownLatch(numberOfEndpoints);
            final List<CompletableFuture<Void>> onStopFutures = new ArrayList<>();
            final List<AsynchronousOnStopEndpoint> endpoints = new ArrayList<>();
            for (int i = 0; i < numberOfEndpoints; i++) {
                final CompletableFuture<Void> onStopFuture = new CompletableFuture<>();
                final AsynchronousOnStopEndpoint endpoint =
                        new AsynchronousOnStopEndpoint(service, onStopFuture, onStopCalls);
                endpoint.start();
                onStopFutures.add(onStopFuture);
                endpoints.add(endpoint);
            }

            final CompletableFuture<Void> terminationFuture = service.closeAsync();
            assertThat(onStopCalls.await(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)).isTrue();
            assertThat(terminationFuture).isNotDone();

            onStopFutures.forEach(onStopFuture -> onStopFuture.complete(null));

            await(terminationFuture);
            for (AsynchronousOnStopEndpoint endpoint : endpoints) {
                assertThat(endpoint.getTerminationFuture()).isCompleted();
            }
        }

        // ported from PekkoRpcServiceTest#testRpcServiceShutDownWithFailingRpcEndpoints
        @Test
        void serviceTerminationFailsIfOnStopOfAnEndpointFails() throws Exception {
            final RpcService service = localService();
            final int numberOfEndpoints = 5;
            final CountDownLatch onStopCalls = new CountDownLatch(numberOfEndpoints);
            final List<CompletableFuture<Void>> onStopFutures = new ArrayList<>();
            for (int i = 0; i < numberOfEndpoints; i++) {
                final CompletableFuture<Void> onStopFuture = new CompletableFuture<>();
                new AsynchronousOnStopEndpoint(service, onStopFuture, onStopCalls).start();
                onStopFutures.add(onStopFuture);
            }

            final CompletableFuture<Void> terminationFuture = service.closeAsync();
            assertThat(onStopCalls.await(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)).isTrue();
            assertThat(terminationFuture).isNotDone();

            for (int i = 0; i < numberOfEndpoints - 1; i++) {
                onStopFutures.get(i).complete(null);
            }
            onStopFutures
                    .get(numberOfEndpoints - 1)
                    .completeExceptionally(new OnStopException("onStop exception occurred."));

            assertThat(awaitFailure(terminationFuture))
                    .satisfies(FlinkAssertions.anyCauseMatches(OnStopException.class));
        }

        // contract: closing a service twice returns futures which both complete
        @Test
        void serviceCanBeClosedTwice() throws Exception {
            final RpcService service = remoteService();

            final CompletableFuture<Void> first = service.closeAsync();
            final CompletableFuture<Void> second = service.closeAsync();

            await(first);
            await(second);
        }

        // contract: tasks of the scheduled executor of a service do not run after the service
        // terminated
        @Topology.SameService
        void scheduledExecutorTasksStopWhenServiceIsClosed(Topology topology) throws Exception {
            final RpcService service = services(topology).server;
            final ScheduledExecutor scheduledExecutor = service.getScheduledExecutor();
            final long periodMillis = 10L;
            final AtomicInteger periodicRuns = new AtomicInteger();
            final CountDownLatch firstPeriodicRuns = new CountDownLatch(3);
            final CountDownLatch delayedRan = new CountDownLatch(1);

            scheduledExecutor.scheduleAtFixedRate(
                    () -> {
                        periodicRuns.incrementAndGet();
                        firstPeriodicRuns.countDown();
                    },
                    periodMillis,
                    periodMillis,
                    TimeUnit.MILLISECONDS);
            scheduledExecutor.schedule(delayedRan::countDown, 500L, TimeUnit.MILLISECONDS);
            assertThat(firstPeriodicRuns.await(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)).isTrue();

            closeService(service);
            final int runsAtTermination = periodicRuns.get();

            assertThat(delayedRan.await(1500L, TimeUnit.MILLISECONDS)).isFalse();
            // a run which was in flight when the service terminated may still finish
            assertThat(periodicRuns.get()).isLessThanOrEqualTo(runsAtTermination + 1);
        }

        // contract: a service hosts many endpoints; the thread counts are recorded, not asserted
        @Topology.SameService
        void manyEndpointsStartAndStop(Topology topology) throws Exception {
            final int numberOfEndpoints = 500;
            final RpcService service = services(topology).server;
            final int threadsBefore = liveThreads();

            final List<ValueEndpoint> endpoints = new ArrayList<>(numberOfEndpoints);
            for (int i = 0; i < numberOfEndpoints; i++) {
                final ValueEndpoint endpoint = new ValueEndpoint(service, i);
                endpoint.start();
                endpoints.add(endpoint);
            }
            for (int i = 0; i < numberOfEndpoints; i++) {
                assertThat(await(endpoints.get(i).getSelfGateway(ValueGateway.class).foobar()))
                        .isEqualTo(i);
            }
            final int threadsWhileRunning = liveThreads();

            final List<CompletableFuture<Void>> terminations = new ArrayList<>(numberOfEndpoints);
            for (ValueEndpoint endpoint : endpoints) {
                terminations.add(endpoint.closeAsync());
            }
            for (CompletableFuture<Void> termination : terminations) {
                await(termination);
            }
            final int threadsAfter = liveThreads();

            record(
                    "live threads with " + numberOfEndpoints + " endpoints (" + topology + ")",
                    "before="
                            + threadsBefore
                            + " running="
                            + threadsWhileRunning
                            + " after="
                            + threadsAfter);
        }

        private int liveThreads() {
            return ManagementFactory.getThreadMXBean().getThreadCount();
        }
    }

    // ------------------------------------------------------------------------
    //  Scheduled executor of the service
    // ------------------------------------------------------------------------

    /** The scheduled executor of a service. */
    @Nested
    class ServiceScheduledExecutor {

        // ported from PekkoRpcServiceTest#testScheduleRunnable
        @Test
        void scheduledRunnableHonoursDelay() throws Exception {
            final ScheduledExecutor scheduledExecutor = localService().getScheduledExecutor();
            final CountDownLatch ran = new CountDownLatch(1);
            final long delayMillis = 100L;
            final long start = System.nanoTime();

            final ScheduledFuture<?> scheduledFuture =
                    scheduledExecutor.schedule(ran::countDown, delayMillis, TimeUnit.MILLISECONDS);
            scheduledFuture.get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);

            assertThat(ran.getCount()).isZero();
            assertThat(elapsedSince(start))
                    .as("call was not properly delayed")
                    .isGreaterThanOrEqualTo(Duration.ofMillis(delayMillis));
        }

        // ported from PekkoRpcServiceTest#testExecuteRunnable
        @Test
        void executesRunnable() throws Exception {
            final CountDownLatch ran = new CountDownLatch(1);

            localService().getScheduledExecutor().execute(ran::countDown);

            assertThat(ran.await(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)).isTrue();
        }

        // ported from PekkoRpcServiceTest#testScheduledExecutorServiceSimpleSchedule
        @Test
        void scheduledFutureCompletesAfterRunnableRan() throws Exception {
            final CountDownLatch ran = new CountDownLatch(1);

            final ScheduledFuture<?> future =
                    localService()
                            .getScheduledExecutor()
                            .schedule(ran::countDown, 10L, TimeUnit.MILLISECONDS);
            future.get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);

            assertThat(ran.getCount()).isZero();
        }

        // contract: the scheduled future of a callable returns its result
        @Test
        void scheduledCallableReturnsResult() throws Exception {
            final ScheduledFuture<String> future =
                    localService()
                            .getScheduledExecutor()
                            .schedule(() -> "result", 10L, TimeUnit.MILLISECONDS);

            assertThat(future.get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)).isEqualTo("result");
        }

        // ported from PekkoRpcServiceTest#testScheduledExecutorServicePeriodicSchedule
        @Test
        void schedulesAtFixedRate() throws Exception {
            final ScheduledExecutor scheduledExecutor = localService().getScheduledExecutor();
            final int tries = 4;
            final long delayMillis = 10L;
            final CountDownLatch countDownLatch = new CountDownLatch(tries);
            final long start = System.nanoTime();

            final ScheduledFuture<?> future =
                    scheduledExecutor.scheduleAtFixedRate(
                            countDownLatch::countDown,
                            delayMillis,
                            delayMillis,
                            TimeUnit.MILLISECONDS);

            assertThat((Future<?>) future).isNotDone();
            assertThat(countDownLatch.await(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)).isTrue();
            // the future should not complete since we have a periodic task
            assertThat((Future<?>) future).isNotDone();
            assertThat(elapsedSince(start))
                    .isGreaterThanOrEqualTo(Duration.ofMillis(tries * delayMillis));

            future.cancel(true);
        }

        // ported from PekkoRpcServiceTest#testScheduledExecutorServiceWithFixedDelaySchedule
        @Test
        void schedulesWithFixedDelay() throws Exception {
            final ScheduledExecutor scheduledExecutor = localService().getScheduledExecutor();
            final int tries = 4;
            final long delayMillis = 10L;
            final CountDownLatch countDownLatch = new CountDownLatch(tries);
            final long start = System.nanoTime();

            final ScheduledFuture<?> future =
                    scheduledExecutor.scheduleWithFixedDelay(
                            countDownLatch::countDown,
                            delayMillis,
                            delayMillis,
                            TimeUnit.MILLISECONDS);

            assertThat((Future<?>) future).isNotDone();
            assertThat(countDownLatch.await(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)).isTrue();
            // the future should not complete since we have a periodic task
            assertThat((Future<?>) future).isNotDone();
            assertThat(elapsedSince(start))
                    .isGreaterThanOrEqualTo(Duration.ofMillis(tries * delayMillis));

            future.cancel(true);
        }

        // ported from PekkoRpcServiceTest#testScheduledExecutorServiceCancelWithFixedDelay
        @Test
        void cancelledPeriodicTaskDoesNotRunAgain() throws Exception {
            final ScheduledExecutor scheduledExecutor = localService().getScheduledExecutor();
            final long delayMillis = 10L;
            final CountDownLatch firstRunStarted = new CountDownLatch(1);
            final CountDownLatch releaseFirstRun = new CountDownLatch(1);
            final CountDownLatch ranAgain = new CountDownLatch(1);

            final ScheduledFuture<?> future =
                    scheduledExecutor.scheduleWithFixedDelay(
                            () -> {
                                try {
                                    if (firstRunStarted.getCount() == 0) {
                                        ranAgain.countDown();
                                    } else {
                                        firstRunStarted.countDown();
                                        releaseFirstRun.await();
                                    }
                                } catch (InterruptedException ignored) {
                                    // ignore
                                }
                            },
                            delayMillis,
                            delayMillis,
                            TimeUnit.MILLISECONDS);

            assertThat(firstRunStarted.await(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)).isTrue();
            future.cancel(false);
            releaseFirstRun.countDown();

            assertThat(ranAgain.await(5 * delayMillis, TimeUnit.MILLISECONDS)).isFalse();
        }
    }

    // ------------------------------------------------------------------------
    //  Timeouts
    // ------------------------------------------------------------------------

    /** Timeouts of calls with a result. */
    @Nested
    class Timeouts {

        // contract: a call without a timeout parameter fails with a TimeoutException after the
        // configured ask timeout
        @Topology.LocalAndRemote
        void defaultTimeoutIsTakenFromConfiguration(Topology topology) throws Exception {
            final Duration askTimeout = Duration.ofMillis(500L);
            final PendingGateway gateway = pendingGateway(topology, askTimeout);

            final long start = System.nanoTime();
            final Throwable failure = awaitFailure(gateway.pendingWithDefaultTimeout());
            final Duration elapsed = elapsedSince(start);

            assertThat(failure).isInstanceOf(TimeoutException.class);
            assertThat(elapsed)
                    .isBetween(askTimeout.multipliedBy(9).dividedBy(10), askTimeout.plus(SLACK));
        }

        // contract: the timeout parameter of a call overrides a longer configured ask timeout
        @Topology.LocalAndRemote
        void timeoutParameterShortensDefaultTimeout(Topology topology) throws Exception {
            final Duration callTimeout = Duration.ofMillis(300L);
            final PendingGateway gateway = pendingGateway(topology, Duration.ofMinutes(10L));

            final long start = System.nanoTime();
            final Throwable failure = awaitFailure(gateway.pending(callTimeout));
            final Duration elapsed = elapsedSince(start);

            assertThat(failure).isInstanceOf(TimeoutException.class);
            assertThat(elapsed)
                    .isBetween(callTimeout.multipliedBy(9).dividedBy(10), callTimeout.plus(SLACK));
        }

        // M-12: Per-call timeout (@RpcTimeout), also for local calls and infinite timeouts
        // contract: the timeout parameter of a call overrides a shorter configured ask timeout
        @Topology.LocalAndRemote
        void timeoutParameterExtendsDefaultTimeout(Topology topology) throws Exception {
            final Duration askTimeout = Duration.ofMillis(300L);
            final ServicePair pair = services(topology, configurationWithAskTimeout(askTimeout));
            final PendingEndpoint endpoint = new PendingEndpoint(pair.server);
            endpoint.start();
            final PendingGateway gateway = connect(pair, endpoint, PendingGateway.class);

            final CompletableFuture<Integer> result = gateway.pending(TIMEOUT);
            final CompletableFuture<Integer> response =
                    endpoint.getPendingResponses().poll(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            assertThat(response).isNotNull();
            assertThatFuture(result).willNotCompleteWithin(askTimeout.multipliedBy(3));

            response.complete(7);

            assertThat(await(result)).isEqualTo(7);
        }

        // M-13: A timeout does not say which call, which option, or whether the callee was busy
        // ported from TimeoutCallStackTest#testTimeoutExceptionWithTime and
        // #testTimeoutExceptionWithDuration
        @Topology.LocalAndRemote
        void timeoutExceptionNamesMethodAndCallSite(Topology topology) throws Exception {
            final PendingGateway gateway = pendingGateway(topology, Duration.ofSeconds(10L));

            final CompletableFuture<Integer> result = callThatTimesOutFromHere(gateway);

            assertThatThrownBy(() -> result.get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS))
                    .hasCauseInstanceOf(TimeoutException.class)
                    .hasStackTraceContaining("callThatTimesOutFromHere")
                    .extracting(Throwable::getCause)
                    .extracting(Throwable::getMessage)
                    .satisfies(message -> assertThat(message).contains("pending"));
        }

        // M-10: Caller-side timeout neither cancels the call nor says it was not delivered
        // contract: a response which arrives after the timeout is dropped; the call stays failed
        // and the endpoint and the gateway stay usable
        @Topology.LocalAndRemote
        void lateResponseAfterTimeoutIsDropped(Topology topology) throws Exception {
            final ServicePair pair =
                    services(topology, configurationWithAskTimeout(Duration.ofSeconds(10L)));
            final PendingEndpoint endpoint = new PendingEndpoint(pair.server);
            endpoint.start();
            final PendingGateway gateway = connect(pair, endpoint, PendingGateway.class);

            final CompletableFuture<Integer> result = gateway.pending(Duration.ofMillis(200L));
            final CompletableFuture<Integer> response =
                    endpoint.getPendingResponses().poll(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            assertThat(response).isNotNull();
            assertThat(awaitFailure(result)).isInstanceOf(TimeoutException.class);

            response.complete(7);

            assertThat(await(gateway.quick())).isEqualTo(42);
            assertThat(awaitFailure(result)).isInstanceOf(TimeoutException.class);
            assertThat(endpoint.getTerminationFuture()).isNotDone();
        }

        private CompletableFuture<Integer> callThatTimesOutFromHere(PendingGateway gateway) {
            return gateway.pending(Duration.ofMillis(1L));
        }

        private PendingGateway pendingGateway(Topology topology, Duration askTimeout)
                throws Exception {
            final ServicePair pair = services(topology, configurationWithAskTimeout(askTimeout));
            final PendingEndpoint endpoint = new PendingEndpoint(pair.server);
            endpoint.start();
            return connect(pair, endpoint, PendingGateway.class);
        }

        private Configuration configurationWithAskTimeout(Duration askTimeout) {
            final Configuration configuration = configuration();
            configuration.set(RpcOptions.ASK_TIMEOUT_DURATION, askTimeout);
            return configuration;
        }
    }

    // ------------------------------------------------------------------------
    //  Frame size
    // ------------------------------------------------------------------------

    /** Messages around the configured maximum frame size. */
    @Nested
    class FrameSize {

        private final String oversizedPayload = new String(new byte[SMALL_FRAME_SIZE]);

        private static final String PAYLOAD = "Hello";

        // contract: the RPC system reports the configured frame size as maximum message size
        @Test
        void maximumMessageSizeFollowsConfiguration() {
            assertThat(
                            rpcSystem.getMaximumMessageSizeInBytes(
                                    frameSizeConfiguration(SMALL_FRAME_SIZE)))
                    .isEqualTo(SMALL_FRAME_SIZE);
        }

        // M-15: Oversized response
        // ported from PekkoRpcActorOversizedResponseMessageTest#testOverSizedResponseMsgAsync
        @Test
        void oversizedAsyncResponseFailsWithRpcException() throws Exception {
            final MessageGateway gateway = messageGateway(Topology.REMOTE, oversizedPayload);

            assertThat(awaitFailure(gateway.messageAsync()))
                    .isInstanceOf(RpcException.class)
                    .hasMessageContaining(String.valueOf(SMALL_FRAME_SIZE));
        }

        // ported from PekkoRpcActorOversizedResponseMessageTest#testOverSizedResponseMsgSync
        @Test
        void oversizedSyncResponseFailsWithRpcException() throws Exception {
            final MessageGateway gateway = messageGateway(Topology.REMOTE, oversizedPayload);

            assertThatThrownBy(gateway::messageSync)
                    .satisfies(
                            FlinkAssertions.anyCauseMatches(
                                    RpcException.class, String.valueOf(SMALL_FRAME_SIZE)));
        }

        // ported from PekkoRpcActorOversizedResponseMessageTest#testNormalSizedResponseMsgAsync
        @Test
        void normalSizedAsyncResponseIsDelivered() throws Exception {
            final MessageGateway gateway = messageGateway(Topology.REMOTE, PAYLOAD);

            assertThat(await(gateway.messageAsync())).isEqualTo(PAYLOAD);
        }

        // ported from PekkoRpcActorOversizedResponseMessageTest#testNormalSizedResponseMsgSync
        @Test
        void normalSizedSyncResponseIsDelivered() throws Exception {
            final MessageGateway gateway = messageGateway(Topology.REMOTE, PAYLOAD);

            assertThat(gateway.messageSync()).isEqualTo(PAYLOAD);
        }

        // ported from
        // PekkoRpcActorOversizedResponseMessageTest#testLocalOverSizedResponseMsgSync
        @Topology.SameService
        void localSyncResponseIsNotLimited(Topology topology) throws Exception {
            final MessageGateway gateway = messageGateway(topology, oversizedPayload);

            assertThat(gateway.messageSync()).isEqualTo(oversizedPayload);
        }

        // ported from
        // PekkoRpcActorOversizedResponseMessageTest#testLocalOverSizedResponseMsgAsync
        @Topology.SameService
        void localAsyncResponseIsNotLimited(Topology topology) throws Exception {
            final MessageGateway gateway = messageGateway(topology, oversizedPayload);

            assertThat(await(gateway.messageAsync())).isEqualTo(oversizedPayload);
        }

        // contract: requests and responses of the frame size minus 64 KiB are delivered
        @Test
        void payloadBelowFrameSizeIsDelivered() throws Exception {
            final int frameSize = 256 * 1024;
            final byte[] payload = new byte[frameSize - 64 * 1024];
            payload[payload.length - 1] = 1;
            final ServicePair pair = services(Topology.REMOTE, frameSizeConfiguration(frameSize));
            final MessageEndpoint endpoint = new MessageEndpoint(pair.server, PAYLOAD);
            endpoint.start();
            final MessageGateway gateway = connect(pair, endpoint, MessageGateway.class);

            assertThat(await(gateway.length(payload, TIMEOUT))).isEqualTo(payload.length);
            assertThat(await(gateway.echo(payload))).isEqualTo(payload);
            gateway.tellPayload(payload);
            assertThat(endpoint.getToldLengths().poll(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS))
                    .isEqualTo(payload.length);
        }

        // M-14: Oversized or non-serializable request
        // contract: a request larger than the frame size fails that call with an explicit error
        // within one second, not with a timeout; MessageSerializationTest
        // #testMaximumFramesizeRemoteMessageTransfer expects a TimeoutException instead
        @Test
        void oversizedRequestFailsExplicitlyWithinOneSecond() throws Exception {
            final MessageGateway gateway = messageGateway(Topology.REMOTE, PAYLOAD);
            final Duration callTimeout = Duration.ofSeconds(5L);

            final long start = System.nanoTime();
            Throwable failure;
            try {
                failure = awaitFailure(gateway.length(new byte[SMALL_FRAME_SIZE + 1], callTimeout));
            } catch (TimeoutException | AssertionError e) {
                throw e;
            } catch (Throwable thrownByCall) {
                failure = thrownByCall;
            }
            final Duration elapsed = elapsedSince(start);
            record("request larger than the frame size", describe(failure, elapsed));

            assertThat(failure).isNotInstanceOf(TimeoutException.class);
            assertThat(elapsed).isLessThan(Duration.ofSeconds(1L));
        }

        // contract: after a request larger than the frame size the connection delivers the next
        // calls
        @Test
        void connectionStaysUsableAfterOversizedRequest() throws Exception {
            final ServicePair pair =
                    services(Topology.REMOTE, frameSizeConfiguration(SMALL_FRAME_SIZE));
            final MessageEndpoint endpoint = new MessageEndpoint(pair.server, PAYLOAD);
            endpoint.start();
            final MessageGateway gateway = connect(pair, endpoint, MessageGateway.class);

            try {
                gateway.length(new byte[SMALL_FRAME_SIZE + 1], Duration.ofSeconds(5L));
            } catch (Throwable thrownByCall) {
                // the failure of the oversized call is the subject of another test
            }
            assertThat(await(gateway.messageAsync())).isEqualTo(PAYLOAD);

            String oversizedTellOutcome = "returned normally";
            try {
                gateway.tellPayload(new byte[SMALL_FRAME_SIZE + 1]);
            } catch (Throwable thrownByCall) {
                oversizedTellOutcome = "threw " + thrownByCall.getClass().getName();
            }
            record("fire-and-forget request larger than the frame size", oversizedTellOutcome);
            gateway.tellPayload(new byte[10]);

            assertThat(endpoint.getToldLengths().poll(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS))
                    .isEqualTo(10);
            assertThat(await(gateway.messageAsync())).isEqualTo(PAYLOAD);
        }

        private MessageGateway messageGateway(Topology topology, String message) throws Exception {
            final ServicePair pair = services(topology, frameSizeConfiguration(SMALL_FRAME_SIZE));
            final MessageEndpoint endpoint = new MessageEndpoint(pair.server, message);
            endpoint.start();
            return connect(pair, endpoint, MessageGateway.class);
        }

        private Configuration frameSizeConfiguration(int frameSize) {
            final Configuration configuration = configuration();
            configuration.set(RpcOptions.FRAMESIZE, frameSize + "b");
            return configuration;
        }
    }

    // ------------------------------------------------------------------------
    //  Connection
    // ------------------------------------------------------------------------

    /** Connecting, failing to connect and reconnecting. */
    @Nested
    class Connection {

        // ported from PekkoRpcActorTest#testFailingAddressResolution
        @Topology.SameService
        void connectToMalformedAddressFailsWithRpcConnectionException(Topology topology)
                throws Exception {
            final RpcService service = services(topology).server;

            assertThat(awaitFailure(service.connect("foobar", ValueGateway.class)))
                    .isInstanceOf(RpcConnectionException.class);
        }

        // M-26: Connect failure, timeout and cancellation must be distinguishable
        // contract: connecting to an address at which no endpoint runs on a live service fails
        // with an RpcConnectionException
        @Topology.All
        void connectToMissingEndpointFailsWithRpcConnectionException(Topology topology)
                throws Exception {
            final ServicePair pair = services(topology);
            final ValueEndpoint endpoint = new ValueEndpoint(pair.server, 1);
            endpoint.start();
            final String address = endpoint.getAddress();
            await(endpoint.closeAsync());

            final long start = System.nanoTime();
            final Throwable failure =
                    awaitFailure(pair.client.connect(address, ValueGateway.class));
            record(
                    "connect to a missing endpoint on a live service (" + topology + ")",
                    describe(failure, elapsedSince(start)));

            assertThat(failure).isInstanceOf(RpcConnectionException.class);
        }

        // contract: connecting to an address at which nothing listens fails with an
        // RpcConnectionException within the ask timeout
        @Test
        void connectToDeadAddressFailsWithinTimeout() throws Exception {
            final Duration askTimeout = Duration.ofSeconds(3L);
            final Configuration configuration = configuration();
            configuration.set(RpcOptions.ASK_TIMEOUT_DURATION, askTimeout);
            final RpcService service = remoteService(configuration);
            final String deadAddress =
                    rpcSystem.getRpcUrl(
                            "localhost",
                            freePort(),
                            "missing",
                            AddressResolution.NO_ADDRESS_RESOLUTION,
                            configuration);

            final long start = System.nanoTime();
            final Throwable failure =
                    awaitFailure(service.connect(deadAddress, ValueGateway.class));
            final Duration elapsed = elapsedSince(start);
            record("connect to an address at which nothing listens", describe(failure, elapsed));

            assertThat(failure).isInstanceOf(RpcConnectionException.class);
            assertThat(elapsed).isLessThan(askTimeout.plus(SLACK));
        }

        // M-57: The advertised address must be usable by peers; unresolvable hosts
        // ported from RpcConnectionTest#testConnectFailure
        @Test
        void connectToUnresolvableHostFailsWithoutWaitingForTimeout() throws Exception {
            // the timeout is very long to ensure that the test can only pass if the connection
            // problem is not recognized merely via a timeout
            final Configuration configuration = configuration();
            configuration.set(RpcOptions.ASK_TIMEOUT_DURATION, Duration.ofSeconds(10000000));
            final RpcService service = remoteService(configuration);
            final String invalidAddress =
                    rpcSystem.getRpcUrl(
                            service.getAddress() + ".invalid",
                            service.getPort(),
                            "foo",
                            AddressResolution.NO_ADDRESS_RESOLUTION,
                            configuration);

            assertThat(awaitFailure(service.connect(invalidAddress, ValueGateway.class)))
                    .isInstanceOf(RpcConnectionException.class)
                    .hasMessageContaining(invalidAddress);
        }

        // M-28: Handshake on connect: protocol version and gateway type
        // ported from PekkoRpcActorHandshakeTest#testWrongGatewayEndpointConnection
        @Topology.All
        void connectWithWrongGatewayTypeFailsWithHandshakeException(Topology topology)
                throws Exception {
            final ServicePair pair = services(topology);
            final ValueEndpoint endpoint = new ValueEndpoint(pair.server, 1);
            endpoint.start();

            assertThat(awaitFailure(pair.client.connect(endpoint.getAddress(), WrongGateway.class)))
                    .isInstanceOf(HandshakeException.class);
        }

        // ported from PekkoRpcActorTest#resolvesRunningRpcActor
        @ParameterizedTest
        @EnumSource(
                value = Topology.class,
                names = {"SELF", "REMOTE"})
        void wildcardNameResolvesRunningEndpoint(Topology topology) throws Exception {
            final ServicePair pair = services(topology);
            final SimpleEndpoint terminated =
                    new SimpleEndpoint(pair.server, RpcServiceUtils.createRandomName("foobar"));
            final SimpleEndpoint running =
                    new SimpleEndpoint(pair.server, RpcServiceUtils.createRandomName("foobar"));
            await(terminated.closeAsync());

            final String wildcardAddress =
                    rpcUrl(pair.server, RpcServiceUtils.createWildcardName("foobar"));
            final RpcGateway gateway =
                    await(pair.client.connect(wildcardAddress, RpcGateway.class));

            assertThat(gateway.getAddress()).isEqualTo(running.getAddress());
        }

        // M-27: Reconnect to the same address after a disconnect or peer restart
        // contract: after the peer was replaced by a new service on the same address with an
        // endpoint of the same name, a new connect succeeds and its first call succeeds
        @Test
        void connectAfterPeerRestartSucceeds() throws Exception {
            final RpcService client = remoteService();
            final RpcService firstServer = remoteService();
            final int port = firstServer.getPort();
            final ValueEndpoint firstEndpoint = new ValueEndpoint(firstServer, "restarted", 1);
            firstEndpoint.start();
            final String address = firstEndpoint.getAddress();
            assertThat(await(await(client.connect(address, ValueGateway.class)).foobar()))
                    .isEqualTo(1);

            closeService(firstServer);
            final RpcService secondServer = remoteServiceOnPort(configuration(), port);
            new ValueEndpoint(secondServer, "restarted", 2).start();

            final ValueGateway gateway = await(client.connect(address, ValueGateway.class));
            assertThat(await(gateway.foobar())).isEqualTo(2);
        }

        // M-38: A gateway to a terminated endpoint must not reach its successor of the same name
        // contract (pins the current behaviour): a gateway obtained before the peer was replaced
        // does not reach the new endpoint; its calls fail with a RecipientUnreachableException
        @Test
        void gatewayFromBeforePeerRestartDoesNotReachNewEndpoint() throws Exception {
            final RpcService client = remoteService();
            final RpcService firstServer = remoteService();
            final int port = firstServer.getPort();
            final ValueEndpoint firstEndpoint = new ValueEndpoint(firstServer, "restarted", 1);
            firstEndpoint.start();
            final String address = firstEndpoint.getAddress();
            final ValueGateway staleGateway = await(client.connect(address, ValueGateway.class));
            assertThat(await(staleGateway.foobar())).isEqualTo(1);

            closeService(firstServer);
            final RpcService secondServer = remoteServiceOnPort(configuration(), port);
            new ValueEndpoint(secondServer, "restarted", 2).start();
            // make sure that the client is connected to the new service
            assertThat(await(connectEventually(client, address, ValueGateway.class).foobar()))
                    .isEqualTo(2);

            final long start = System.nanoTime();
            String outcome;
            Throwable failure = null;
            try {
                outcome = "returned " + await(staleGateway.foobar());
            } catch (ExecutionException e) {
                failure = ExceptionUtils.stripExecutionException(e);
                outcome = describe(failure, elapsedSince(start));
            }
            record("call through a gateway obtained before the peer restarted", outcome);

            assertThat(failure).isInstanceOf(RecipientUnreachableException.class);
        }

        // M-23: Gated address: sends dropped and reconnects suppressed after a failed connect
        // contract: a failed connect is not remembered; once a service listens on the address the
        // next connect succeeds
        @Test
        void failedConnectIsNotCached() throws Exception {
            final Configuration configuration = configuration();
            configuration.set(RpcOptions.ASK_TIMEOUT_DURATION, Duration.ofSeconds(5L));
            final RpcService client = remoteService(configuration);
            final int port = freePort();
            final String address =
                    rpcSystem.getRpcUrl(
                            "localhost",
                            port,
                            "late",
                            AddressResolution.NO_ADDRESS_RESOLUTION,
                            configuration);

            assertThat(awaitFailure(client.connect(address, ValueGateway.class)))
                    .isInstanceOf(RpcConnectionException.class);

            final RpcService server = remoteServiceOnPort(configuration, port);
            final ValueEndpoint endpoint = new ValueEndpoint(server, "late", 3);
            endpoint.start();
            assertThat(endpoint.getAddress()).isEqualTo(address);

            final long start = System.nanoTime();
            final ValueGateway gateway = await(client.connect(address, ValueGateway.class));
            assertThat(await(gateway.foobar())).isEqualTo(3);
            record(
                    "connect and first call after a failed connect to the same address",
                    "succeeded after " + elapsedSince(start).toMillis() + " ms");
        }

        // contract: a failed connect is not remembered, even when the next connect follows
        // immediately
        @Test
        void connectImmediatelyAfterFailedConnectSucceeds() throws Exception {
            final RpcService client = remoteService();
            final RpcService server = remoteService();
            final ValueEndpoint endpoint = new ValueEndpoint(server, 3);
            endpoint.start();
            final String missingAddress = rpcUrl(server, "missing");

            assertThat(awaitFailure(client.connect(missingAddress, ValueGateway.class)))
                    .isInstanceOf(RpcConnectionException.class);

            final ValueGateway gateway =
                    await(client.connect(endpoint.getAddress(), ValueGateway.class));
            assertThat(await(gateway.foobar())).isEqualTo(3);
        }

        // contract: calls in flight when the peer service stops complete exceptionally within
        // their timeout
        @Test
        void callsInFlightWhenPeerStopsFailWithinTimeout() throws Exception {
            final Duration callTimeout = Duration.ofSeconds(5L);
            final ServicePair pair = services(Topology.REMOTE);
            final PendingEndpoint endpoint = new PendingEndpoint(pair.server);
            endpoint.start();
            final PendingGateway gateway = connect(pair, endpoint, PendingGateway.class);

            final List<CompletableFuture<Integer>> calls = new ArrayList<>();
            for (int i = 0; i < 3; i++) {
                calls.add(gateway.pending(callTimeout));
                assertThat(
                                endpoint.getPendingResponses()
                                        .poll(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS))
                        .isNotNull();
            }

            final long start = System.nanoTime();
            closeService(pair.server);
            for (CompletableFuture<Integer> call : calls) {
                final Throwable failure = awaitFailure(call);
                final Duration elapsed = elapsedSince(start);
                record("call in flight when the peer service stopped", describe(failure, elapsed));
                assertThat(elapsed).isLessThan(callTimeout.plus(SLACK));
            }
        }
    }

    // ------------------------------------------------------------------------
    //  Security
    // ------------------------------------------------------------------------

    /** Mutual authentication; only runs when the base configuration enables internal SSL. */
    @Nested
    class Security {

        @TempDir Path temporaryFolder;

        // M-61: Internal SSL: mutual authentication, pinning, store types, no host name
        //   verification
        // ported from RpcSSLAuthITCase#testConnectFailure, which creates its services with the
        // local service builder and therefore never opens an SSL connection
        @Test
        void peerWithUntrustedCertificateCannotConnect() throws Exception {
            assumeTrue(SecurityOptions.isInternalSSLEnabled(baseConfiguration()));
            // the timeout is very long to ensure that the test can only pass if the connection
            // problem is not recognized merely via a timeout
            final Configuration trusted = configuration();
            trusted.set(RpcOptions.TCP_TIMEOUT, Duration.ofSeconds(1));
            trusted.set(RpcOptions.ASK_TIMEOUT_DURATION, Duration.ofSeconds(10000000));
            // the client trusts the server, but the server does not trust the client
            final Configuration untrusted = new Configuration(trusted);
            untrusted.set(
                    SecurityOptions.SSL_INTERNAL_KEYSTORE,
                    SslTestUtils.generateInternalKeystore(temporaryFolder, "untrusted.keystore")
                            .toString());

            final RpcService server = remoteService(trusted);
            final RpcService client = remoteService(untrusted);
            final ValueEndpoint endpoint = new ValueEndpoint(server, 1);
            endpoint.start();

            assertThatThrownBy(
                            () -> {
                                final ValueGateway gateway =
                                        await(
                                                client.connect(
                                                        endpoint.getAddress(), ValueGateway.class));
                                await(gateway.foobar());
                            })
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(RpcConnectionException.class);
        }

        // contract: a service without SSL cannot connect to an endpoint of a service with SSL
        @Test
        void peerWithoutSslCannotConnect() throws Exception {
            assumeTrue(SecurityOptions.isInternalSSLEnabled(baseConfiguration()));
            final Configuration withSsl = configuration();
            withSsl.set(RpcOptions.TCP_TIMEOUT, Duration.ofSeconds(1));
            final Configuration withoutSsl = new Configuration(withSsl);
            withoutSsl.set(SecurityOptions.SSL_INTERNAL_ENABLED, false);

            final RpcService server = remoteService(withSsl);
            final RpcService client = remoteService(withoutSsl);
            final ValueEndpoint endpoint = new ValueEndpoint(server, 1);
            endpoint.start();

            assertThatThrownBy(
                            () -> {
                                final ValueGateway gateway =
                                        await(
                                                client.connect(
                                                        endpoint.getAddress(), ValueGateway.class));
                                await(gateway.foobar());
                            })
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(RpcConnectionException.class);
        }
    }

    // ------------------------------------------------------------------------
    //  Addressing
    // ------------------------------------------------------------------------

    /** Addresses of services and endpoints. */
    @Nested
    class Addressing {

        // M-56: Bind address of a second RpcService; a local-only service opens no socket
        // contract: a service which is only reachable locally has no address and no port
        @Test
        void localServiceHasNoAddressAndPort() throws Exception {
            final RpcService service = localService();

            assertThat(service.getAddress()).isEmpty();
            assertThat(service.getPort()).isEqualTo(-1);
        }

        // ported from PekkoRpcServiceTest#testGetAddress and #testGetPort
        @Test
        void remoteServiceReportsExternalAddressAndBoundPort() throws Exception {
            final RpcService service = remoteService();

            assertThat(service.getAddress()).isEqualTo("localhost");
            assertThat(service.getPort()).isBetween(1, 65535);

            // something listens on the reported port
            try (Socket socket = new Socket()) {
                socket.connect(
                        new InetSocketAddress("localhost", service.getPort()),
                        (int) TIMEOUT.toMillis());
                assertThat(socket.isConnected()).isTrue();
            }
        }

        // contract: a service can be started on a given port
        @Test
        void remoteServiceBindsRequestedPort() throws Exception {
            final int port = freePort();

            final RpcService service = remoteServiceOnPort(configuration(), port);

            assertThat(service.getPort()).isEqualTo(port);
        }

        // contract: the RPC URL built from the address and port of a service and the name of an
        // endpoint is the address of that endpoint
        @Test
        void rpcUrlOfServiceAndEndpointNameIsEndpointAddress() throws Exception {
            final ServicePair pair = services(Topology.REMOTE);
            final ValueEndpoint endpoint = new ValueEndpoint(pair.server, "named", 5);
            endpoint.start();

            final String address = rpcUrl(pair.server, endpoint.getEndpointId());

            assertThat(address).isEqualTo(endpoint.getAddress());
            assertThat(await(await(pair.client.connect(address, ValueGateway.class)).foobar()))
                    .isEqualTo(5);
        }

        // contract: the address of an endpoint resolves to the socket address of its service
        @Test
        void endpointAddressResolvesToSocketAddressOfService() throws Exception {
            final RpcService service = remoteService();
            final ValueEndpoint endpoint = new ValueEndpoint(service, 1);

            final InetSocketAddress socketAddress =
                    rpcSystem.getInetSocketAddressFromRpcUrl(endpoint.getAddress());

            assertThat(socketAddress.getHostString()).isEqualTo(service.getAddress());
            assertThat(socketAddress.getPort()).isEqualTo(service.getPort());
            assertThat(endpoint.getHostname()).isEqualTo(service.getAddress());
        }

        // M-55: IPv6 addresses
        // contract: host and port survive the round trip through an RPC URL, including IPv6
        // literals
        @ParameterizedTest
        @ValueSource(strings = {"localhost", "127.0.0.1", "::1", "2001:db8:0:0:0:0:0:1"})
        void rpcUrlRoundTripsHostAndPort(String host) throws Exception {
            final String url =
                    rpcSystem.getRpcUrl(
                            host,
                            6123,
                            "endpoint",
                            AddressResolution.NO_ADDRESS_RESOLUTION,
                            configuration());

            final InetSocketAddress socketAddress = rpcSystem.getInetSocketAddressFromRpcUrl(url);

            assertThat(socketAddress.getPort()).isEqualTo(6123);
            if (host.contains(":")) {
                assertThat(socketAddress.getAddress()).isEqualTo(InetAddress.getByName(host));
            } else {
                assertThat(socketAddress.getHostString()).isEqualTo(host);
            }
        }

        // contract: with address resolution an unresolvable host fails fast, without it the URL
        // is built
        @Test
        void rpcUrlWithAddressResolutionFailsForUnresolvableHost() throws Exception {
            assertThatThrownBy(
                            () ->
                                    rpcSystem.getRpcUrl(
                                            "unresolvable.invalid",
                                            6123,
                                            "endpoint",
                                            AddressResolution.TRY_ADDRESS_RESOLUTION,
                                            configuration()))
                    .isInstanceOf(UnknownHostException.class);

            assertThat(
                            rpcSystem.getRpcUrl(
                                    "unresolvable.invalid",
                                    6123,
                                    "endpoint",
                                    AddressResolution.NO_ADDRESS_RESOLUTION,
                                    configuration()))
                    .contains("unresolvable.invalid");
        }

        // contract: a string which is not an RPC URL is rejected
        @Test
        void invalidRpcUrlIsRejected() {
            assertThatThrownBy(() -> rpcSystem.getInetSocketAddressFromRpcUrl("not an rpc url"))
                    .isInstanceOf(Exception.class);
        }
    }

    // ------------------------------------------------------------------------
    //  Context class loader
    // ------------------------------------------------------------------------

    /**
     * The context class loader with which code of the Flink runtime runs: the class loader of the
     * RPC interfaces, never the one of the thread which created the service.
     *
     * <p>Tests that apply a synchronous operation to a future accept the class loader of the test
     * thread as well, because the test thread runs the operation if the future is already complete.
     */
    @Nested
    class ContextClassLoader {

        private final ClassLoader flinkClassLoader = RpcService.class.getClassLoader();

        private final ClassLoader testClassLoader =
                new URLClassLoader(new URL[0], RpcContractTestSuite.class.getClassLoader());

        private final ClassLoader creatorClassLoader =
                new URLClassLoader(new URL[0], RpcContractTestSuite.class.getClassLoader());

        // ported from ContextClassLoadingSettingTest
        // #testRpcService_ExecuteRunnableSetsFlinkContextClassLoader
        @Test
        void scheduledExecutorExecutesRunnableWithFlinkClassLoader() throws Exception {
            final CompletableFuture<ClassLoader> contextClassLoader = new CompletableFuture<>();

            service()
                    .getScheduledExecutor()
                    .execute(
                            () ->
                                    contextClassLoader.complete(
                                            Thread.currentThread().getContextClassLoader()));

            assertThat(await(contextClassLoader)).isSameAs(flinkClassLoader);
        }

        // ported from ContextClassLoadingSettingTest
        // #testRpcService_ScheduleCallableSetsFlinkContextClassLoader
        @Test
        void scheduledExecutorSchedulesCallableWithFlinkClassLoader() throws Exception {
            final ClassLoader contextClassLoader =
                    service()
                            .getScheduledExecutor()
                            .schedule(
                                    () -> Thread.currentThread().getContextClassLoader(),
                                    0,
                                    TimeUnit.MILLISECONDS)
                            .get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);

            assertThat(contextClassLoader).isSameAs(flinkClassLoader);
        }

        // ported from ContextClassLoadingSettingTest
        // #testRpcService_ScheduleRunnableSetsFlinkContextClassLoader
        @Test
        void scheduledExecutorSchedulesRunnableWithFlinkClassLoader() throws Exception {
            final CompletableFuture<ClassLoader> contextClassLoader = new CompletableFuture<>();

            service()
                    .getScheduledExecutor()
                    .schedule(
                            () ->
                                    contextClassLoader.complete(
                                            Thread.currentThread().getContextClassLoader()),
                            5,
                            TimeUnit.MILLISECONDS);

            assertThat(await(contextClassLoader)).isSameAs(flinkClassLoader);
        }

        // ported from ContextClassLoadingSettingTest
        // #testRpcService_ScheduleRunnableWithFixedRateSetsFlinkContextClassLoader
        @Test
        void scheduledExecutorSchedulesAtFixedRateWithFlinkClassLoader() throws Exception {
            final Collection<ClassLoader> contextClassLoaders = new CopyOnWriteArrayList<>();
            final CompletableFuture<Void> terminalFuture = new CompletableFuture<>();

            service()
                    .getScheduledExecutor()
                    .scheduleAtFixedRate(
                            () -> periodicRun(contextClassLoaders, terminalFuture),
                            0,
                            1,
                            TimeUnit.MILLISECONDS);

            await(terminalFuture);
            assertThat(contextClassLoaders)
                    .hasSize(2)
                    .allSatisfy(classLoader -> assertThat(classLoader).isSameAs(flinkClassLoader));
        }

        // ported from ContextClassLoadingSettingTest
        // #testRpcService_ScheduleRunnableWithFixedDelaySetsFlinkContextClassLoader
        @Test
        void scheduledExecutorSchedulesWithFixedDelayWithFlinkClassLoader() throws Exception {
            final Collection<ClassLoader> contextClassLoaders = new CopyOnWriteArrayList<>();
            final CompletableFuture<Void> terminalFuture = new CompletableFuture<>();

            service()
                    .getScheduledExecutor()
                    .scheduleWithFixedDelay(
                            () -> periodicRun(contextClassLoaders, terminalFuture),
                            0,
                            1,
                            TimeUnit.MILLISECONDS);

            await(terminalFuture);
            assertThat(contextClassLoaders)
                    .hasSize(2)
                    .allSatisfy(classLoader -> assertThat(classLoader).isSameAs(flinkClassLoader));
        }

        // ported from ContextClassLoadingSettingTest
        // #testRpcService_ConnectFutureCompletedWithFlinkContextClassLoader
        @Test
        void connectFutureIsCompletedWithFlinkClassLoader() throws Exception {
            final RpcService service = service();
            final ClassLoaderEndpoint endpoint = new ClassLoaderEndpoint(service);

            final ClassLoader contextClassLoader;
            try (TemporaryClassLoaderContext ignored =
                    TemporaryClassLoaderContext.of(testClassLoader)) {
                contextClassLoader =
                        await(
                                service.connect(endpoint.getAddress(), ClassLoaderGateway.class)
                                        .thenApply(
                                                gateway ->
                                                        Thread.currentThread()
                                                                .getContextClassLoader()));
            }

            assertIsFlinkOrTestClassLoader(contextClassLoader);
        }

        // ported from ContextClassLoadingSettingTest
        // #testRpcService_TerminationFutureCompletedWithFlinkContextClassLoader
        @Test
        void serviceTerminationFutureIsCompletedWithFlinkClassLoader() throws Exception {
            final RpcService service = service();

            final ClassLoader contextClassLoader;
            try (TemporaryClassLoaderContext ignored =
                    TemporaryClassLoaderContext.of(testClassLoader)) {
                contextClassLoader =
                        await(
                                service.closeAsync()
                                        .thenApply(
                                                nothing ->
                                                        Thread.currentThread()
                                                                .getContextClassLoader()));
            }

            assertIsFlinkOrTestClassLoader(contextClassLoader);
        }

        // ported from ContextClassLoadingSettingTest
        // #testRpcActor_OnStartCalledWithFlinkContextClassLoader
        @Test
        void onStartIsCalledWithFlinkClassLoader() throws Exception {
            final ClassLoaderEndpoint endpoint = new ClassLoaderEndpoint(service());

            endpoint.start();

            assertThat(await(endpoint.getOnStartClassLoader())).isSameAs(flinkClassLoader);
        }

        // ported from ContextClassLoadingSettingTest
        // #testRpcActor_OnStopCalledWithFlinkContextClassLoader
        @Test
        void onStopIsCalledWithFlinkClassLoader() throws Exception {
            final ClassLoaderEndpoint endpoint = new ClassLoaderEndpoint(service());
            endpoint.start();

            await(endpoint.closeAsync());

            assertThat(await(endpoint.getOnStopClassLoader())).isSameAs(flinkClassLoader);
        }

        // ported from ContextClassLoadingSettingTest
        // #testRpcActor_CallAsyncCalledWithFlinkContextClassLoader
        @Test
        void callAsyncIsCalledWithFlinkClassLoader() throws Exception {
            final ClassLoaderEndpoint endpoint = new ClassLoaderEndpoint(service());
            endpoint.start();

            assertThat(await(endpoint.doCallAsync())).isSameAs(flinkClassLoader);
        }

        // ported from ContextClassLoadingSettingTest
        // #testRpcActor_RunAsyncCalledWithFlinkContextClassLoader
        @Test
        void runAsyncIsCalledWithFlinkClassLoader() throws Exception {
            final ClassLoaderEndpoint endpoint = new ClassLoaderEndpoint(service());
            endpoint.start();

            assertThat(await(endpoint.doRunAsync())).isSameAs(flinkClassLoader);
        }

        // contract: a runnable scheduled with scheduleRunAsync runs with the Flink class loader
        @Test
        void scheduleRunAsyncIsCalledWithFlinkClassLoader() throws Exception {
            final ClassLoaderEndpoint endpoint = new ClassLoaderEndpoint(service());
            endpoint.start();

            assertThat(await(endpoint.doScheduleRunAsync())).isSameAs(flinkClassLoader);
        }

        // ported from ContextClassLoadingSettingTest
        // #testRpcActor_RPCReturningVoidCalledWithFlinkContextClassLoader
        @Test
        void fireAndForgetRpcIsCalledWithFlinkClassLoader() throws Exception {
            final RpcService service = service();
            final ClassLoaderEndpoint endpoint = new ClassLoaderEndpoint(service);
            endpoint.start();

            await(service.connect(endpoint.getAddress(), ClassLoaderGateway.class))
                    .doSomethingWithoutReturningAnything();

            assertThat(await(endpoint.getVoidOperationClassLoader())).isSameAs(flinkClassLoader);
        }

        // ported from ContextClassLoadingSettingTest
        // #testRpcActor_RPCCalledWithFlinkContextClassLoader
        @Test
        void rpcIsCalledWithFlinkClassLoader() throws Exception {
            final RpcService service = service();
            final ClassLoaderEndpoint endpoint = new ClassLoaderEndpoint(service);
            endpoint.start();

            final ClassLoaderGateway gateway =
                    await(service.connect(endpoint.getAddress(), ClassLoaderGateway.class));

            assertThat(await(gateway.getContextClassLoader())).isSameAs(flinkClassLoader);
        }

        // ported from ContextClassLoadingSettingTest
        // #testRpcInvocationHandler_RPCFutureCompletedWithFlinkContextClassLoader
        @Test
        void rpcResultFutureIsCompletedWithFlinkClassLoader() throws Exception {
            final RpcService service = service();
            final ClassLoaderEndpoint endpoint = new ClassLoaderEndpoint(service);
            endpoint.start();
            final ClassLoaderGateway gateway =
                    await(service.connect(endpoint.getAddress(), ClassLoaderGateway.class));

            final CompletableFuture<ClassLoader> contextClassLoader;
            try (TemporaryClassLoaderContext ignored =
                    TemporaryClassLoaderContext.of(testClassLoader)) {
                contextClassLoader =
                        gateway.doSomethingAsync()
                                .thenApply(
                                        nothing -> Thread.currentThread().getContextClassLoader());
            }
            endpoint.completeRpcFuture();

            assertIsFlinkOrTestClassLoader(await(contextClassLoader));
        }

        // M-18: Wrong class loader for (de)serialization and callbacks
        // ported from ContextClassLoadingSettingTest
        // #testRpcInvocationHandler_ContextClassLoaderUsedForDeserialization
        @Test
        void rpcResultIsDeserializedWithFlinkClassLoader() throws Exception {
            final RpcService server = remoteService();
            final RpcService client = service(true);
            final ClassLoaderEndpoint endpoint = new ClassLoaderEndpoint(server);
            endpoint.start();
            final ClassLoaderGateway gateway =
                    await(client.connect(endpoint.getAddress(), ClassLoaderGateway.class));

            final AtomicReference<ClassLoader> deserializingClassLoader = new AtomicReference<>();
            PickyObject.classLoaderAssertion = deserializingClassLoader::set;
            try (TemporaryClassLoaderContext ignored =
                    TemporaryClassLoaderContext.of(testClassLoader)) {
                await(gateway.getPickyObject());
            } finally {
                PickyObject.classLoaderAssertion = classLoader -> {};
            }

            assertIsFlinkOrTestClassLoader(deserializingClassLoader.get());
        }

        // ported from ContextClassLoadingSettingTest
        // #testSupervisorActor_TerminationFutureCompletedWithFlinkContextClassLoader
        @Test
        void endpointTerminationFutureIsCompletedWithFlinkClassLoader() throws Exception {
            final ClassLoaderEndpoint endpoint = new ClassLoaderEndpoint(service());
            endpoint.start();

            final ClassLoader contextClassLoader;
            try (TemporaryClassLoaderContext ignored =
                    TemporaryClassLoaderContext.of(testClassLoader)) {
                contextClassLoader =
                        await(
                                endpoint.closeAsync()
                                        .thenApply(
                                                nothing ->
                                                        Thread.currentThread()
                                                                .getContextClassLoader()));
            }

            assertIsFlinkOrTestClassLoader(contextClassLoader);
        }

        private void periodicRun(
                Collection<ClassLoader> contextClassLoaders,
                CompletableFuture<Void> terminalFuture) {
            if (contextClassLoaders.size() < 2) {
                contextClassLoaders.add(Thread.currentThread().getContextClassLoader());
            } else {
                terminalFuture.complete(null);
                throw new RuntimeException("cancel task");
            }
        }

        private RpcService service() throws Exception {
            return service(false);
        }

        /** Creates a service from a thread whose context class loader is not Flink's. */
        private RpcService service(boolean remote) throws Exception {
            try (TemporaryClassLoaderContext ignored =
                    TemporaryClassLoaderContext.of(creatorClassLoader)) {
                return remote ? remoteService() : localService();
            }
        }

        private void assertIsFlinkOrTestClassLoader(ClassLoader classLoader) {
            assertThat(classLoader)
                    .satisfiesAnyOf(
                            cl -> assertThat(cl).isSameAs(flinkClassLoader),
                            cl -> assertThat(cl).isSameAs(testClassLoader));
        }
    }
}
