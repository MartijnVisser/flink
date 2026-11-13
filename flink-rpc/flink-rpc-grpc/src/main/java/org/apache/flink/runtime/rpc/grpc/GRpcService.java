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

import org.apache.flink.configuration.Configuration;
import org.apache.flink.configuration.MemorySize;
import org.apache.flink.configuration.RpcOptions;
import org.apache.flink.configuration.SecurityOptions;
import org.apache.flink.runtime.net.SSLUtils;
import org.apache.flink.runtime.rpc.FencedRpcEndpoint;
import org.apache.flink.runtime.rpc.FencedRpcGateway;
import org.apache.flink.runtime.rpc.RpcEndpoint;
import org.apache.flink.runtime.rpc.RpcGateway;
import org.apache.flink.runtime.rpc.RpcServer;
import org.apache.flink.runtime.rpc.RpcService;
import org.apache.flink.runtime.rpc.RpcUtils;
import org.apache.flink.runtime.rpc.exceptions.HandshakeException;
import org.apache.flink.runtime.rpc.exceptions.RecipientUnreachableException;
import org.apache.flink.runtime.rpc.exceptions.RpcConnectionException;
import org.apache.flink.runtime.rpc.exceptions.RpcException;
import org.apache.flink.runtime.rpc.exceptions.RpcRuntimeException;
import org.apache.flink.util.ExceptionUtils;
import org.apache.flink.util.InstantiationUtil;
import org.apache.flink.util.concurrent.FutureUtils;
import org.apache.flink.util.concurrent.ScheduledExecutor;
import org.apache.flink.util.concurrent.ScheduledExecutorServiceAdapter;

import io.grpc.BindableService;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.ServerCall;
import io.grpc.ServerServiceDefinition;
import io.grpc.Status;
import io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.NettyChannelBuilder;
import io.grpc.netty.NettyServerBuilder;
import io.netty.buffer.UnpooledByteBufAllocator;
import io.netty.channel.ChannelOption;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.annotation.Nullable;

import java.io.IOException;
import java.io.Serializable;
import java.lang.reflect.Proxy;
import java.net.BindException;
import java.net.InetSocketAddress;
import java.net.MalformedURLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import java.util.function.Supplier;

import static org.apache.flink.runtime.concurrent.ClassLoadingUtils.guardCompletionWithContextClassLoader;

/**
 * A gRPC-based {@link RpcService}. Endpoints of the same service talk by reference; remote ones
 * over one gRPC stream per pair of services and direction, which the service receiving the calls
 * dispatches to the correct {@link RpcEndpoint}. A service which is only reachable locally opens no
 * socket.
 */
public class GRpcService implements RpcService, BindableService {

    private static final Logger LOG = LoggerFactory.getLogger(GRpcService.class);

    /** How long a closing service waits for its connections to end before it cuts them. */
    private static final Duration SHUTDOWN_TIMEOUT = Duration.ofSeconds(5L);

    /**
     * A connection on which nothing has arrived for this long is probed with a ping, and dropped if
     * the ping is not answered within {@link #KEEPALIVE_TIMEOUT}. Without it a connection which
     * stalls without being closed, as under heavy packet loss or when the remote host disappears,
     * is kept and used for every later call and connect. Dropping a connection fails its open calls
     * as unreachable, which the heartbeats count, so both together are longer than the default
     * heartbeat timeout of 50 s: the heartbeat decides whether a silent peer is lost, the keepalive
     * makes sure that what follows does not use the dead connection.
     */
    private static final Duration KEEPALIVE_TIME = Duration.ofSeconds(30L);

    private static final Duration KEEPALIVE_TIMEOUT = Duration.ofSeconds(30L);

    private static final Status STOPPING =
            Status.UNAVAILABLE.withDescription("The RPC service is stopping.");

    /** Marks the timeout of an ask, as opposed to a timeout the called method reports. */
    static final class AskTimeoutException extends TimeoutException {
        private static final long serialVersionUID = 1L;
    }

    private final Object lock = new Object();
    private final Configuration configuration;
    private final ScheduledExecutorService executorService;
    private final ScheduledExecutor scheduledExecutor;
    private final ClassLoader flinkClassLoader;
    private final Duration rpcTimeout;
    private final boolean captureAskCallStack;
    private final boolean forceRpcInvocationSerialization;
    private final long maximumFramesize;

    /** Bytes which may wait to be sent on a connection before calls are rejected. */
    private final long maximumWaitingBytes;

    /** Bytes of calls which the endpoints may have pending per incoming connection. */
    private final long maximumQueuedBytes;

    /** Null for a service that is only reachable from within the process. */
    @Nullable private final Server server;

    @Nullable private final SslContext clientSslContext;
    @Nullable private final String externalAddress;
    private final int port;

    private final Map<String, GRpcServer> endpoints = new ConcurrentHashMap<>();
    private final Map<String, ClientConnection> connections = new ConcurrentHashMap<>();
    private final Set<ServerConnection> serverConnections = ConcurrentHashMap.newKeySet();

    /** Connections which ended, until their channels have terminated. */
    private final Set<ClientConnection> endedConnections = ConcurrentHashMap.newKeySet();

    private final CompletableFuture<Void> terminationFuture = new CompletableFuture<>();
    private volatile boolean stopped;
    private volatile boolean serverStopped;

    public GRpcService(
            Configuration configuration,
            String componentName,
            String bindAddress,
            @Nullable String externalAddress,
            @Nullable Integer bindPort,
            Iterator<Integer> externalPortRange,
            ScheduledExecutorService executorService,
            ClassLoader flinkClassLoader)
            throws IOException {
        this.configuration = configuration;
        this.executorService = executorService;
        this.scheduledExecutor = new ScheduledExecutorServiceAdapter(executorService);
        this.flinkClassLoader = flinkClassLoader;
        this.externalAddress = externalAddress;
        this.rpcTimeout = configuration.get(RpcOptions.ASK_TIMEOUT_DURATION);
        this.captureAskCallStack = configuration.get(RpcOptions.CAPTURE_ASK_CALLSTACK);
        this.forceRpcInvocationSerialization =
                RpcOptions.isForceRpcInvocationSerializationEnabled(configuration);
        this.maximumFramesize = getMaximumMessageSizeInBytes(configuration);
        // both leave room for several messages of the maximum size; what a sender may hold
        // follows the heap, because it is the heap that this limit protects
        this.maximumWaitingBytes =
                Math.max(4 * maximumFramesize, Runtime.getRuntime().maxMemory() / 8);
        this.maximumQueuedBytes = Math.max(16L << 20, 2 * maximumFramesize);

        if (externalAddress == null) {
            this.server = null;
            this.clientSslContext = null;
            this.port = -1;
            return;
        }
        try {
            this.clientSslContext = createSslContext(configuration, true);
            this.server =
                    startServerOnOpenPort(
                            bindAddress,
                            bindPort != null
                                    ? Collections.singleton(bindPort).iterator()
                                    : externalPortRange);
        } catch (Throwable t) {
            executorService.shutdownNow();
            throw t;
        }
        this.port =
                bindPort != null && externalPortRange.hasNext()
                        ? externalPortRange.next()
                        : this.server.getPort();
    }

    @Nullable
    private static SslContext createSslContext(Configuration configuration, boolean clientMode) {
        try {
            final SslContextBuilder builder =
                    SSLUtils.createInternalNettySSLContext(configuration, clientMode);
            if (builder == null) {
                return null;
            }
            GrpcSslContexts.configure(builder);
            if (configuration.contains(SecurityOptions.SSL_ALGORITHMS)) {
                // gRPC replaces the cipher suites with its own list for HTTP/2; suites which
                // were configured explicitly take precedence
                builder.ciphers(
                        Arrays.asList(
                                configuration.get(SecurityOptions.SSL_ALGORITHMS).split(",")));
            }
            if (clientMode) {
                // gRPC enables hostname verification by default; internal certificates do not
                // carry the hosts' names. gRPC only leaves a non-null algorithm alone, so use
                // the empty one.
                builder.endpointIdentificationAlgorithm("");
            }
            return builder.build();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private Server startServerOnOpenPort(String bindAddress, Iterator<Integer> bindPorts)
            throws IOException {
        final SslContext sslContext = createSslContext(configuration, false);

        while (bindPorts.hasNext()) {
            int bindPort = bindPorts.next();
            try {
                return NettyServerBuilder.forAddress(new InetSocketAddress(bindAddress, bindPort))
                        .addService(this)
                        .executor(executorService)
                        .withOption(ChannelOption.ALLOCATOR, new UnpooledByteBufAllocator(true))
                        .sslContext(sslContext)
                        .maxInboundMessageSize(maximumInboundMessageSize())
                        .keepAliveTime(KEEPALIVE_TIME.toMillis(), TimeUnit.MILLISECONDS)
                        .keepAliveTimeout(KEEPALIVE_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)
                        // a server refuses pings which come faster than it permits
                        .permitKeepAliveTime(KEEPALIVE_TIME.toMillis() / 2, TimeUnit.MILLISECONDS)
                        .build()
                        .start();
            } catch (IOException e) {
                if (!(e.getCause() instanceof BindException)) {
                    throw e;
                }
                LOG.debug("Could not start RPC server on port {}.", bindPort, e);
            }
        }
        throw new BindException("Could not start RPC server on any port.");
    }

    /** Returns the maximum size of a single message, as configured by the frame size option. */
    static int getMaximumMessageSizeInBytes(Configuration configuration) {
        return (int)
                Math.min(
                        Integer.MAX_VALUE,
                        MemorySize.parse(configuration.get(RpcOptions.FRAMESIZE)).getBytes());
    }

    /**
     * The limit gRPC enforces. Senders check the frame size themselves and fail only the call
     * concerned, because gRPC ends the whole stream when a message exceeds its limit.
     */
    private int maximumInboundMessageSize() {
        return (int) Math.min(Integer.MAX_VALUE, maximumFramesize + Frame.MAX_OVERHEAD);
    }

    long getMaximumFramesize() {
        return maximumFramesize;
    }

    ClassLoader getFlinkClassLoader() {
        return flinkClassLoader;
    }

    ScheduledExecutorService getExecutor() {
        return executorService;
    }

    /** Runs on the executor, or in the calling thread once the executor has shut down. */
    void runDetached(Runnable runnable) {
        try {
            executorService.execute(runnable);
        } catch (RejectedExecutionException e) {
            runnable.run();
        }
    }

    /** Fails the future once the timeout has passed; an infinite timeout arms no timer. */
    static <T> CompletableFuture<T> withTimeout(CompletableFuture<T> future, Duration timeout) {
        if (timeout.compareTo(RpcUtils.INF_TIMEOUT) < 0 && !future.isDone()) {
            final CompletableFuture<Void> timer = new CompletableFuture<>();
            FutureUtils.orTimeout(timer, timeout.toMillis(), TimeUnit.MILLISECONDS, null);
            timer.whenComplete(
                    (ignored, timedOut) -> {
                        if (timedOut != null) {
                            future.completeExceptionally(new AskTimeoutException());
                        }
                    });
            future.whenComplete((ignored, failure) -> timer.complete(null));
        }
        return future;
    }

    // ------------------------------------------------------------------------
    //  RpcService
    // ------------------------------------------------------------------------

    @Override
    public String getAddress() {
        return externalAddress != null ? externalAddress : "";
    }

    @Override
    public int getPort() {
        return port;
    }

    @Override
    public ScheduledExecutor getScheduledExecutor() {
        return scheduledExecutor;
    }

    @Override
    public <C extends RpcGateway> C getSelfGateway(Class<C> selfGatewayType, RpcServer rpcServer) {
        final GRpcServer endpoint = (GRpcServer) rpcServer;
        final RpcEndpoint rpcEndpoint = endpoint.getRpcEndpoint();
        if (!selfGatewayType.isInstance(rpcEndpoint)) {
            throw new RuntimeException(
                    "RpcEndpoint does not implement the RpcGateway interface of type "
                            + selfGatewayType
                            + '.');
        }
        return createGateway(
                selfGatewayType,
                endpoint.getAddress(),
                getAddress(),
                endpoint,
                rpcEndpoint instanceof FencedRpcEndpoint
                        ? ((FencedRpcEndpoint<?>) rpcEndpoint)::getFencingToken
                        : null);
    }

    @Override
    public <C extends RpcGateway> CompletableFuture<C> connect(String address, Class<C> clazz) {
        return connectInternal(address, clazz, null);
    }

    @Override
    public <F extends Serializable, C extends FencedRpcGateway<F>> CompletableFuture<C> connect(
            String address, F fencingToken, Class<C> clazz) {
        return connectInternal(address, clazz, () -> fencingToken);
    }

    private <C> CompletableFuture<C> connectInternal(
            String address,
            Class<C> clazz,
            @Nullable Supplier<? extends Serializable> fencingTokenSupplier) {
        LOG.debug(
                "Try to connect to remote RPC endpoint with address {}. Returning a {} gateway.",
                address,
                clazz.getName());
        final GRpcUrl url;
        try {
            url = GRpcUrl.parse(address);
        } catch (MalformedURLException e) {
            return FutureUtils.completedExceptionally(connectionException(address, e));
        }

        if (url.host == null || url.hostPort().equalsIgnoreCase(hostPort())) {
            try {
                final GRpcServer endpoint = resolve(url.endpointName);
                checkGateway(endpoint, clazz);
                return CompletableFuture.completedFuture(
                        createGateway(
                                clazz,
                                endpoint.getAddress(),
                                getAddress(),
                                endpoint,
                                fencingTokenSupplier));
            } catch (RpcException e) {
                return FutureUtils.completedExceptionally(e);
            }
        } else if (server == null) {
            return FutureUtils.completedExceptionally(
                    connectionException(
                            address, new RpcException("This RPC service has no network access.")));
        }

        final CompletableFuture<C> gatewayFuture =
                handshake(url, clazz.getName(), true)
                        .handle(
                                (wireName, failure) -> {
                                    if (failure != null) {
                                        final Throwable cause =
                                                ExceptionUtils.stripCompletionException(failure);
                                        throw new CompletionException(
                                                cause instanceof RpcConnectionException
                                                        ? cause
                                                        : connectionException(address, cause));
                                    }
                                    final String name =
                                            wireName.substring(0, wireName.lastIndexOf('#'));
                                    return createGateway(
                                            clazz,
                                            GRpcUrl.format(url.host, url.port, name),
                                            url.host,
                                            new RemoteTarget(url, wireName),
                                            fencingTokenSupplier);
                                });
        return guardCompletionWithContextClassLoader(gatewayFuture, flinkClassLoader);
    }

    private static RpcConnectionException connectionException(String address, Throwable cause) {
        return new RpcConnectionException(
                String.format("Could not connect to rpc endpoint under address %s.", address),
                cause);
    }

    @SuppressWarnings("unchecked")
    private <C> C createGateway(
            Class<C> clazz,
            String address,
            String hostname,
            GRpcGateway.Target target,
            @Nullable Supplier<? extends Serializable> fencingTokenSupplier) {
        return (C)
                Proxy.newProxyInstance(
                        clazz.getClassLoader(),
                        new Class<?>[] {clazz},
                        new GRpcGateway(
                                address,
                                hostname,
                                target,
                                fencingTokenSupplier,
                                rpcTimeout,
                                forceRpcInvocationSerialization,
                                captureAskCallStack,
                                flinkClassLoader));
    }

    @Override
    public <C extends RpcEndpoint & RpcGateway> RpcServer startServer(
            C rpcEndpoint, Map<String, String> loggingContext) {
        final String endpointAddress =
                GRpcUrl.format(externalAddress, port, rpcEndpoint.getEndpointId());
        final GRpcServer endpoint =
                new GRpcServer(rpcEndpoint, this, endpointAddress, loggingContext);
        synchronized (lock) {
            if (stopped) {
                throw new IllegalStateException("RpcService is stopped");
            }
            if (endpoints.putIfAbsent(rpcEndpoint.getEndpointId(), endpoint) != null) {
                throw new RpcRuntimeException(
                        String.format(
                                "Could not create the RPC endpoint %s: the name is not unique.",
                                rpcEndpoint.getEndpointId()));
            }
        }
        LOG.info(
                "Starting RPC endpoint for {} at {} .",
                rpcEndpoint.getClass().getName(),
                endpointAddress);
        return endpoint;
    }

    @Override
    public void stopServer(RpcServer server) {
        ((GRpcServer) server).control(GRpcServer.Control.TERMINATE);
    }

    // ------------------------------------------------------------------------
    //  Endpoints
    // ------------------------------------------------------------------------

    private String hostPort() {
        return GRpcUrl.hostPort(externalAddress, port);
    }

    void unregister(GRpcServer endpoint) {
        endpoints.remove(endpoint.getEndpointId(), endpoint);
    }

    /** Finds an endpoint by its name; a name which ends with {@code *} matches a prefix. */
    private GRpcServer resolve(String name) throws RpcConnectionException {
        GRpcServer endpoint = endpoints.get(name);
        if (endpoint == null && name.endsWith("*")) {
            final String prefix = name.substring(0, name.length() - 1);
            endpoint =
                    endpoints.values().stream()
                            .filter(candidate -> candidate.getEndpointId().startsWith(prefix))
                            .findFirst()
                            .orElse(null);
        }
        if (endpoint == null) {
            throw new RpcConnectionException(
                    String.format(
                            "Could not connect to rpc endpoint under address %s: no such endpoint.",
                            GRpcUrl.format(externalAddress, port, name)));
        }
        return endpoint;
    }

    private static void checkGateway(GRpcServer endpoint, Class<?> gateway)
            throws HandshakeException {
        if (!gateway.isAssignableFrom(endpoint.getRpcEndpoint().getClass())) {
            throw new HandshakeException(
                    String.format(
                            "The rpc endpoint does not support the gateway %s.",
                            gateway.getSimpleName()));
        }
    }

    /**
     * Answers the connect of a gateway of another service.
     *
     * @return the name under which the gateway addresses the endpoint from now on
     */
    String handshake(String endpointName, String gatewayClassName) throws RpcException {
        final GRpcServer endpoint = resolve(endpointName);
        final Class<?> gateway;
        try {
            gateway = Class.forName(gatewayClassName, false, flinkClassLoader);
        } catch (ClassNotFoundException e) {
            throw new HandshakeException(
                    String.format(
                            "The rpc endpoint does not know the gateway %s.", gatewayClassName),
                    e);
        }
        checkGateway(endpoint, gateway);
        return endpoint.getWireName();
    }

    /**
     * Resolves the name a remote gateway sends. A gateway to an endpoint that has been replaced by
     * one with the same name must not reach the new one.
     */
    @Nullable
    GRpcServer lookupWireName(String wireName) {
        final int separator = wireName.lastIndexOf('#');
        final GRpcServer endpoint =
                separator < 0 ? null : endpoints.get(wireName.substring(0, separator));
        return endpoint != null && endpoint.getWireName().equals(wireName) ? endpoint : null;
    }

    // ------------------------------------------------------------------------
    //  Connections
    // ------------------------------------------------------------------------

    @Override
    public ServerServiceDefinition bindService() {
        return GRpcServerSpec.createService(
                (call, headers) -> {
                    final String version = headers.get(GRpcServerSpec.VERSION_KEY);
                    if (!GRpcServerSpec.VERSION.equals(version)) {
                        call.close(
                                Status.FAILED_PRECONDITION.withDescription(
                                        String.format(
                                                "This RPC service speaks version %s of the RPC protocol, the caller version %s.",
                                                GRpcServerSpec.VERSION, version)),
                                new Metadata());
                        return new ServerCall.Listener<Frame>() {};
                    }
                    final ServerConnection connection =
                            new ServerConnection(this, call, maximumQueuedBytes);
                    serverConnections.add(connection);
                    if (serverStopped) {
                        connection.close(STOPPING);
                    }
                    return connection;
                });
    }

    void forget(ServerConnection connection) {
        serverConnections.remove(connection);
    }

    void forget(String remoteHostPort, ClientConnection connection) {
        connections.remove(remoteHostPort, connection);
        endedConnections.removeIf(ClientConnection::isTerminated);
        endedConnections.add(connection);
    }

    /** The connection to a remote service; dials if there is none or the last one ended. */
    private ClientConnection connection(GRpcUrl url) {
        return connections.compute(
                url.hostPort().toLowerCase(Locale.ROOT),
                (remoteHostPort, existing) -> {
                    if (existing != null && !existing.isClosed()) {
                        return existing;
                    } else if (stopped) {
                        throw new IllegalStateException("RpcService is stopped");
                    }
                    return new ClientConnection(
                            this, remoteHostPort, newChannel(url), maximumWaitingBytes);
                });
    }

    private ManagedChannel newChannel(GRpcUrl url) {
        final NettyChannelBuilder builder =
                NettyChannelBuilder.forAddress(url.host, url.port)
                        .executor(executorService)
                        .offloadExecutor(executorService)
                        // a stream which ends fails its calls; they are not replayed
                        .disableRetry()
                        .maxInboundMessageSize(maximumInboundMessageSize())
                        .keepAliveTime(KEEPALIVE_TIME.toMillis(), TimeUnit.MILLISECONDS)
                        .keepAliveTimeout(KEEPALIVE_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)
                        .withOption(
                                ChannelOption.CONNECT_TIMEOUT_MILLIS,
                                (int) configuration.get(RpcOptions.TCP_TIMEOUT).toMillis())
                        .withOption(ChannelOption.ALLOCATOR, new UnpooledByteBufAllocator(true));
        if (clientSslContext == null) {
            // need to explicitly opt-in to use plain text
            builder.usePlaintext();
        } else {
            builder.sslContext(clientSslContext);
        }
        return builder.build();
    }

    /**
     * Asks the remote service for the endpoint. A connection which ended since its last use is only
     * noticed now, so the handshake is repeated once on a new connection in that case.
     */
    private CompletableFuture<String> handshake(
            GRpcUrl url, String gatewayClassName, boolean retry) {
        final ClientConnection connection;
        try {
            connection = connection(url);
        } catch (RuntimeException e) {
            return FutureUtils.completedExceptionally(e);
        }
        final boolean reused = connection.isEstablished();
        return withTimeout(
                        connection.ask(Frame.CONNECT, url.endpointName, gatewayClassName),
                        rpcTimeout)
                .handle(
                        (value, failure) -> {
                            if (failure == null) {
                                return deserializeWireName(value);
                            } else if (retry
                                    && reused
                                    && failure instanceof RecipientUnreachableException) {
                                return handshake(url, gatewayClassName, false);
                            }
                            return FutureUtils.<String>completedExceptionally(failure);
                        })
                .thenCompose(Function.identity());
    }

    private CompletableFuture<String> deserializeWireName(Object value) {
        try {
            return CompletableFuture.completedFuture(
                    InstantiationUtil.deserializeObject(
                            ((GRpcServer.SerializedResult) value).bytes, flinkClassLoader));
        } catch (IOException | ClassNotFoundException e) {
            return FutureUtils.completedExceptionally(e);
        }
    }

    /** Target for an endpoint of another RPC service; messages are serialized. */
    private final class RemoteTarget implements GRpcGateway.Target {
        private final GRpcUrl url;
        private final String wireName;

        RemoteTarget(GRpcUrl url, String wireName) {
            this.url = url;
            this.wireName = wireName;
        }

        @Override
        public boolean isLocal() {
            return false;
        }

        @Override
        public void tell(Object message) {
            final ClientConnection connection;
            try {
                connection = connection(url);
            } catch (RuntimeException e) {
                LOG.debug("Dropping {} sent to {}.", message, url.hostPort(), e);
                return;
            }
            // throws if too much is waiting to be sent already
            connection.tell(wireName, message);
        }

        @Override
        public CompletableFuture<Object> ask(Object message, boolean serializeResult) {
            try {
                return connection(url).ask(Frame.ASK, wireName, message);
            } catch (RuntimeException e) {
                final RecipientUnreachableException exception =
                        new RecipientUnreachableException(
                                hostPort(), url.hostPort(), String.valueOf(e));
                exception.initCause(e);
                return FutureUtils.completedExceptionally(exception);
            }
        }
    }

    // ------------------------------------------------------------------------
    //  Shutdown
    // ------------------------------------------------------------------------

    @Override
    public CompletableFuture<Void> closeAsync() {
        final List<CompletableFuture<Void>> endpointTerminations = new ArrayList<>();
        synchronized (lock) {
            if (stopped) {
                return terminationFuture;
            }
            LOG.info("Stopping RPC service at {}.", hostPort());
            stopped = true;
            for (GRpcServer endpoint : endpoints.values()) {
                endpointTerminations.add(endpoint.getTerminationFuture());
                endpoint.control(GRpcServer.Control.TERMINATE);
            }
        }

        FutureUtils.waitForAll(endpointTerminations)
                .whenComplete(
                        (ignored, failure) -> {
                            final List<ClientConnection> outgoing =
                                    new ArrayList<>(connections.values());
                            final List<CompletableFuture<Void>> written = new ArrayList<>();
                            outgoing.forEach(connection -> written.add(connection.closeAsync()));
                            FutureUtils.waitForAll(written)
                                    .whenComplete(
                                            (alsoIgnored, writeFailure) -> {
                                                // waiting for the connections must not block a
                                                // thread of the executor or of an endpoint
                                                final Thread shutdown =
                                                        new Thread(
                                                                () -> shutDown(outgoing, failure),
                                                                "flink-grpc-shutdown");
                                                shutdown.setDaemon(true);
                                                shutdown.setContextClassLoader(flinkClassLoader);
                                                shutdown.start();
                                            });
                        });
        return terminationFuture;
    }

    private void shutDown(List<ClientConnection> outgoing, @Nullable Throwable failure) {
        final long deadline = System.nanoTime() + SHUTDOWN_TIMEOUT.toNanos();
        try {
            outgoing.addAll(endedConnections);
            for (ClientConnection connection : outgoing) {
                connection.awaitTermination(deadline - System.nanoTime());
            }
            if (server != null) {
                server.shutdown();
                serverStopped = true;
                new ArrayList<>(serverConnections)
                        .forEach(connection -> connection.close(STOPPING));
                if (!server.awaitTermination(
                        Math.max(0L, deadline - System.nanoTime()), TimeUnit.NANOSECONDS)) {
                    server.shutdownNow();
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Throwable t) {
            LOG.warn("Error while closing the connections of the RPC service.", t);
        }
        executorService.shutdown();
        LOG.info("Stopped RPC service at {}.", hostPort());
        if (failure != null) {
            terminationFuture.completeExceptionally(failure);
        } else {
            terminationFuture.complete(null);
        }
    }
}
