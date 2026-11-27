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

import org.apache.flink.api.java.tuple.Tuple2;
import org.apache.flink.runtime.rpc.FencedRpcEndpoint;
import org.apache.flink.runtime.rpc.FencedRpcGateway;
import org.apache.flink.runtime.rpc.RpcEndpoint;
import org.apache.flink.runtime.rpc.RpcGateway;
import org.apache.flink.runtime.rpc.RpcServer;
import org.apache.flink.runtime.rpc.RpcService;
import org.apache.flink.runtime.rpc.RpcUtils;
import org.apache.flink.runtime.rpc.exceptions.HandshakeException;
import org.apache.flink.runtime.rpc.exceptions.RpcConnectionException;
import org.apache.flink.runtime.rpc.exceptions.RpcRuntimeException;
import org.apache.flink.util.concurrent.ExecutorThreadFactory;
import org.apache.flink.util.concurrent.FutureUtils;
import org.apache.flink.util.concurrent.ScheduledExecutor;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.annotation.Nullable;

import java.io.Serializable;
import java.lang.reflect.Proxy;
import java.net.MalformedURLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.apache.flink.runtime.concurrent.ClassLoadingUtils.guardCompletionWithContextClassLoader;
import static org.apache.flink.util.Preconditions.checkNotNull;
import static org.apache.flink.util.Preconditions.checkState;

/**
 * {@link RpcService} on Flink's shaded Netty. Endpoints share one dispatcher pool; each is run
 * through a mailbox. Endpoints of the same service talk by reference, remote ones over one
 * connection per pair of services, or over one per direction if the services do not share
 * connections.
 */
public class NettyRpcService implements RpcService {

    private static final Logger LOG = LoggerFactory.getLogger(NettyRpcService.class);

    /** Lookups of host names in flight at a time; further ones wait for a free thread. */
    static final int RESOLVER_THREADS = 4;

    private final Object lock = new Object();
    private final NettyRpcConfiguration configuration;
    private final ClassLoader flinkClassLoader = RpcService.class.getClassLoader();
    private final ExecutorService dispatcher;
    private final ScheduledThreadPoolExecutor timer;

    /**
     * Looks up the host names of the services this one dials. A lookup can block, so it has
     * threads of its own: an I/O thread serves many connections, and the dispatcher runs the
     * endpoints.
     */
    private final ThreadPoolExecutor resolver;

    private final ScheduledExecutor scheduledExecutor;
    private final Map<String, EndpointActor> endpoints = new ConcurrentHashMap<>();
    private final CompletableFuture<Void> terminationFuture = new CompletableFuture<>();

    /** Null for a service that is only reachable from within the process. */
    @Nullable private final Transport transport;

    private final String address;
    private final int port;
    @Nullable private final String hostPort;
    private volatile boolean stopped;

    /** Identifies this service to the services it connects to. */
    private final String id = java.util.UUID.randomUUID().toString();

    NettyRpcService(
            NettyRpcConfiguration configuration,
            String componentName,
            ExecutorService dispatcher,
            @Nullable String externalAddress,
            int externalPort,
            @Nullable String bindAddress,
            int bindPort)
            throws Exception {
        this.configuration = configuration;
        this.dispatcher = dispatcher;
        this.timer =
                new ScheduledThreadPoolExecutor(1, threadFactory(componentName + "-rpc-timer"));
        this.timer.setRemoveOnCancelPolicy(true);
        // one thread that lives exactly as long as the service, also for one without a network
        this.timer.prestartCoreThread();
        this.resolver =
                new ThreadPoolExecutor(
                        RESOLVER_THREADS,
                        RESOLVER_THREADS,
                        10L,
                        TimeUnit.SECONDS,
                        new LinkedBlockingQueue<>(),
                        threadFactory(componentName + "-rpc-resolver"));
        // its threads only live while there are lookups
        this.resolver.allowCoreThreadTimeOut(true);
        this.scheduledExecutor = new DispatchingScheduledExecutor(timer, dispatcher);
        if (externalAddress == null) {
            this.transport = null;
            this.address = "";
            this.port = -1;
            this.hostPort = null;
        } else {
            final Transport bound;
            try {
                bound = new Transport(this, configuration, componentName, bindAddress, bindPort);
            } catch (Throwable t) {
                stopAfterFailedStart(null);
                throw t;
            }
            final int servicePort = externalPort == 0 ? bound.getPort() : externalPort;
            final String normalizedHostPort;
            try {
                // rejects an address that is neither a host name nor an IP address
                normalizedHostPort =
                        org.apache.flink.util.NetUtils.unresolvedHostAndPortToNormalizedString(
                                externalAddress, servicePort);
            } catch (Throwable t) {
                stopAfterFailedStart(bound);
                throw t;
            }
            this.transport = bound;
            this.address = externalAddress;
            this.port = servicePort;
            this.hostPort = normalizedHostPort;
        }
        LOG.info(
                "Started RPC service {}at {}.",
                transport == null ? "(local only) " : "",
                addressOf(""));
    }

    /**
     * Ends what the constructor has started. The threads of the service are not daemons, so a
     * service that failed to start would keep the JVM alive, and its port bound.
     */
    private void stopAfterFailedStart(@Nullable Transport bound) {
        timer.shutdownNow();
        resolver.shutdown();
        if (bound != null) {
            bound.close();
        }
    }

    /**
     * The threads of an RPC service are not daemon threads: as with Pekko ({@code daemonic = off}),
     * a JVM stays alive until its RPC services have been closed. {@link #closeAsync()} ends them
     * all.
     */
    static ThreadFactory threadFactory(String poolName) {
        final ThreadFactory daemonThreads = new ExecutorThreadFactory(poolName);
        return runnable -> {
            final Thread thread = daemonThreads.newThread(runnable);
            thread.setDaemon(false);
            return thread;
        };
    }

    NettyRpcConfiguration getConfiguration() {
        return configuration;
    }

    @Nullable
    Transport getTransport() {
        return transport;
    }

    /** The address other services dial; null without a network, and until the port is known. */
    @Nullable
    String getHostPort() {
        return hostPort;
    }

    ClassLoader getFlinkClassLoader() {
        return flinkClassLoader;
    }

    ExecutorService getDispatcher() {
        return dispatcher;
    }

    String getId() {
        return id;
    }

    @Nullable
    EndpointActor lookup(String endpointName) {
        if (endpointName.endsWith("*")) {
            // RpcServiceUtils#createWildcardName: any endpoint whose name starts with the prefix
            final String prefix = endpointName.substring(0, endpointName.length() - 1);
            return endpoints.entrySet().stream()
                    .filter(entry -> entry.getKey().startsWith(prefix))
                    .min(Map.Entry.comparingByKey())
                    .map(Map.Entry::getValue)
                    .orElse(null);
        }
        return endpoints.get(endpointName);
    }

    /**
     * Resolves the name a remote gateway sends, {@code name#incarnation}. A gateway to an endpoint
     * that has been replaced by one with the same name must not reach the new one.
     */
    @Nullable
    EndpointActor lookupIncarnation(String wireName) {
        final int separator = wireName.lastIndexOf('#');
        if (separator < 0) {
            return null;
        }
        final EndpointActor actor = endpoints.get(wireName.substring(0, separator));
        return actor != null
                        && Long.toHexString(actor.getIncarnation())
                                .equals(wireName.substring(separator + 1))
                ? actor
                : null;
    }

    void unregister(EndpointActor actor) {
        endpoints.remove(actor.getEndpoint().getEndpointId(), actor);
    }

    String addressOf(String endpointName) {
        return NettyRpcUrl.format(hostPort, endpointName);
    }

    /** Number of requests to other services that have neither a response nor failed yet. */
    public int getPendingRequests() {
        return transport == null ? 0 : transport.getPendingRequests();
    }

    /** Runs on the dispatcher, or in the calling thread once the dispatcher has shut down. */
    void runDetached(Runnable runnable) {
        try {
            dispatcher.execute(runnable);
        } catch (RejectedExecutionException e) {
            runnable.run();
        }
    }

    /**
     * Runs a task that looks up a host name on a thread for lookups, or in the calling thread once
     * the service has stopped.
     */
    void runLookup(Runnable lookup) {
        try {
            resolver.execute(lookup);
        } catch (RejectedExecutionException e) {
            lookup.run();
        }
    }

    ScheduledFuture<?> schedule(Runnable runnable, long delay, TimeUnit unit) {
        try {
            return timer.schedule(runnable, delay, unit);
        } catch (RejectedExecutionException e) {
            return null;
        }
    }

    /** Fails the response once the timeout has passed; an infinite timeout arms no timer. */
    void timeoutAfter(CompletableFuture<?> response, Duration timeout, String recipient) {
        if (timeout.compareTo(RpcUtils.INF_TIMEOUT) >= 0) {
            return;
        }
        final long millis = timeout.toMillis();
        final ScheduledFuture<?> timerFuture =
                schedule(
                        () ->
                                runDetached(
                                        () ->
                                                response.completeExceptionally(
                                                        new AskTimeoutException(
                                                                recipient, millis))),
                        millis,
                        TimeUnit.MILLISECONDS);
        if (timerFuture != null) {
            response.whenComplete((ignored, failure) -> timerFuture.cancel(false));
        }
    }

    static boolean supportsGateway(EndpointActor actor, String gatewayName, ClassLoader loader) {
        try {
            return Class.forName(gatewayName, false, loader)
                    .isAssignableFrom(actor.getEndpoint().getClass());
        } catch (ClassNotFoundException e) {
            return false;
        }
    }

    // ------------------------------------------------------------------------
    //  RpcService
    // ------------------------------------------------------------------------

    @Override
    public String getAddress() {
        return address;
    }

    @Override
    public int getPort() {
        return port;
    }

    @Override
    public <C extends RpcGateway> C getSelfGateway(Class<C> selfGatewayType, RpcServer rpcServer) {
        if (selfGatewayType.isInstance(rpcServer)) {
            return selfGatewayType.cast(rpcServer);
        }
        throw new ClassCastException(
                "RpcEndpoint does not implement the RpcGateway interface of type "
                        + selfGatewayType
                        + '.');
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

    private <C extends RpcGateway> CompletableFuture<C> connectInternal(
            String address,
            Class<C> clazz,
            @Nullable Supplier<? extends Serializable> fencingTokenSupplier) {
        checkState(!stopped, "RpcService is stopped");
        LOG.debug(
                "Try to connect to remote RPC endpoint with address {}. Returning a {} gateway.",
                address,
                clazz.getName());

        final NettyRpcUrl url;
        try {
            url = NettyRpcUrl.parse(address);
        } catch (MalformedURLException e) {
            return FutureUtils.completedExceptionally(connectionException(address, e));
        }

        // the target and the address of the endpoint, which differs from the requested address
        // for wildcard names
        final CompletableFuture<Tuple2<RpcTarget, String>> targetFuture;
        final String hostname;
        if (url.hostPort == null || url.hostPort.equals(hostPort)) {
            hostname = this.address.isEmpty() ? "localhost" : this.address;
            targetFuture =
                    CompletableFuture.supplyAsync(
                            () -> {
                                final EndpointActor actor = lookup(url.endpointName);
                                if (actor == null) {
                                    throw new CompletionException(
                                            connectionException(address, null));
                                } else if (!clazz.isAssignableFrom(
                                        actor.getEndpoint().getClass())) {
                                    throw new CompletionException(
                                            new HandshakeException(
                                                    String.format(
                                                            "The rpc endpoint does not support the gateway %s.",
                                                            clazz.getSimpleName())));
                                }
                                return Tuple2.of(
                                        new LocalTarget(this, actor),
                                        url.endpointName.endsWith("*")
                                                ? actor.getAddress()
                                                : address);
                            },
                            dispatcher);
        } else if (transport == null) {
            return FutureUtils.completedExceptionally(
                    connectionException(
                            address,
                            new RpcRuntimeException("This RPC service has no network access.")));
        } else {
            hostname = url.host;
            targetFuture =
                    transport
                            .handshake(url, clazz, address)
                            .thenApply(
                                    wireName -> {
                                        final String endpointName =
                                                wireName.substring(0, wireName.lastIndexOf('#'));
                                        final String endpointAddress =
                                                endpointName.equals(url.endpointName)
                                                        ? address
                                                        : NettyRpcUrl.format(
                                                                url.hostPort, endpointName);
                                        return Tuple2.of(
                                                new RemoteTarget(
                                                        this,
                                                        transport,
                                                        url,
                                                        endpointAddress,
                                                        wireName),
                                                endpointAddress);
                                    });
        }

        final CompletableFuture<C> gatewayFuture =
                targetFuture.thenApply(
                        target ->
                                clazz.cast(
                                        Proxy.newProxyInstance(
                                                getClass().getClassLoader(),
                                                new Class<?>[] {clazz},
                                                new NettyInvocationHandler(
                                                        target.f1,
                                                        hostname,
                                                        target.f0,
                                                        configuration,
                                                        flinkClassLoader,
                                                        null,
                                                        fencingTokenSupplier))));
        return guardCompletionWithContextClassLoader(gatewayFuture, flinkClassLoader);
    }

    private static RpcConnectionException connectionException(
            String address, @Nullable Throwable cause) {
        return new RpcConnectionException(
                String.format("Could not connect to rpc endpoint under address %s.", address),
                cause);
    }

    @Override
    public <C extends RpcEndpoint & RpcGateway> RpcServer startServer(
            C rpcEndpoint, Map<String, String> loggingContext) {
        checkNotNull(rpcEndpoint, "rpc endpoint");
        final String endpointAddress = addressOf(rpcEndpoint.getEndpointId());
        final EndpointActor actor =
                new EndpointActor(rpcEndpoint, this, endpointAddress, loggingContext);
        synchronized (lock) {
            checkState(!stopped, "RpcService is stopped");
            if (endpoints.putIfAbsent(rpcEndpoint.getEndpointId(), actor) != null) {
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

        final Set<Class<? extends RpcGateway>> implementedRpcGateways =
                RpcUtils.extractImplementedRpcGateways(rpcEndpoint.getClass());
        final Collection<Class<?>> interfaces = new ArrayList<>(implementedRpcGateways);
        interfaces.add(RpcServer.class);
        interfaces.add(NettyBasedEndpoint.class);

        final Supplier<? extends Serializable> fencingTokenSupplier =
                rpcEndpoint instanceof FencedRpcEndpoint
                        ? ((FencedRpcEndpoint<?>) rpcEndpoint)::getFencingToken
                        : null;
        return (RpcServer)
                Proxy.newProxyInstance(
                        getClass().getClassLoader(),
                        interfaces.toArray(new Class<?>[0]),
                        new NettyInvocationHandler(
                                endpointAddress,
                                address.isEmpty() ? "localhost" : address,
                                new LocalTarget(this, actor),
                                configuration,
                                flinkClassLoader,
                                actor.getTerminationFuture(),
                                fencingTokenSupplier));
    }

    @Override
    public void stopServer(RpcServer selfGateway) {
        if (selfGateway instanceof NettyBasedEndpoint) {
            final EndpointActor actor = ((NettyBasedEndpoint) selfGateway).getActor();
            if (!stopped && lookup(actor.getEndpoint().getEndpointId()) == actor) {
                actor.control(EndpointActor.Control.TERMINATE);
            } else {
                LOG.debug(
                        "RPC endpoint {} already stopped or from different RPC service",
                        selfGateway.getAddress());
            }
        }
    }

    @Override
    public CompletableFuture<Void> closeAsync() {
        final Collection<CompletableFuture<Void>> endpointTerminationFutures = new ArrayList<>();
        synchronized (lock) {
            if (stopped) {
                return terminationFuture;
            }
            LOG.info("Stopping RPC service at {}.", addressOf(""));
            stopped = true;
            for (EndpointActor actor : endpoints.values()) {
                endpointTerminationFutures.add(actor.getTerminationFuture());
                actor.control(EndpointActor.Control.TERMINATE);
            }
        }
        FutureUtils.waitForAll(endpointTerminationFutures)
                .handle(
                        (ignored, failure) -> {
                            final CompletableFuture<Void> transportClosed =
                                    transport == null
                                            ? CompletableFuture.completedFuture(null)
                                            : transport.close();
                            transportClosed.whenComplete(
                                    (alsoIgnored, transportFailure) -> {
                                        timer.shutdownNow();
                                        dispatcher.shutdown();
                                        // lookups that are waiting still run, so that the
                                        // calls behind them fail
                                        resolver.shutdown();
                                        final Thread completer =
                                                new Thread(
                                                        () -> {
                                                            FutureUtils.doForward(
                                                                    null,
                                                                    failure,
                                                                    terminationFuture);
                                                            LOG.info(
                                                                    "Stopped RPC service at {}.",
                                                                    addressOf(""));
                                                        },
                                                        "flink-rpc-shutdown");
                                        // the JVM must not exit before the callbacks have run
                                        completer.setDaemon(false);
                                        completer.start();
                                    });
                            return null;
                        });
        return terminationFuture;
    }

    @Override
    public ScheduledExecutor getScheduledExecutor() {
        return scheduledExecutor;
    }
}
