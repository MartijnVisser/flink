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

import org.apache.flink.configuration.Configuration;
import org.apache.flink.configuration.RpcOptions;
import org.apache.flink.runtime.rpc.AddressResolution;
import org.apache.flink.runtime.rpc.RpcService;
import org.apache.flink.runtime.rpc.RpcSystem;
import org.apache.flink.util.FatalExitExceptionHandler;
import org.apache.flink.util.NetUtils;

import javax.annotation.Nullable;

import java.net.BindException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MalformedURLException;
import java.net.UnknownHostException;
import java.util.Iterator;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ForkJoinWorkerThread;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.apache.flink.util.Preconditions.checkArgument;
import static org.apache.flink.util.Preconditions.checkNotNull;

/** {@link RpcSystem} without third-party dependencies beyond Flink's shaded Netty. */
public class NettyRpcSystem implements RpcSystem {

    @Override
    public RpcServiceBuilder localServiceBuilder(Configuration configuration) {
        return new Builder(configuration, null, null);
    }

    @Override
    public RpcServiceBuilder remoteServiceBuilder(
            Configuration configuration,
            @Nullable String externalAddress,
            String externalPortRange) {
        return new Builder(
                configuration,
                externalAddress == null
                        ? InetAddress.getLoopbackAddress().getHostAddress()
                        : externalAddress,
                checkNotNull(externalPortRange));
    }

    @Override
    public String getRpcUrl(
            String hostname,
            int port,
            String endpointName,
            AddressResolution addressResolution,
            Configuration config)
            throws UnknownHostException {
        checkNotNull(hostname, "hostname is null");
        checkNotNull(endpointName, "endpointName is null");
        checkArgument(NetUtils.isValidClientPort(port), "port must be in [1, 65535]");
        if (addressResolution == AddressResolution.TRY_ADDRESS_RESOLUTION) {
            // fail fast if the hostname cannot be resolved
            //noinspection ResultOfMethodCallIgnored
            InetAddress.getByName(hostname);
        }
        return NettyRpcUrl.format(
                NetUtils.unresolvedHostAndPortToNormalizedString(hostname, port), endpointName);
    }

    @Override
    public InetSocketAddress getInetSocketAddressFromRpcUrl(String url) throws Exception {
        final NettyRpcUrl rpcUrl;
        try {
            rpcUrl = NettyRpcUrl.parse(url);
        } catch (MalformedURLException e) {
            throw new Exception("Could not retrieve InetSocketAddress from RPC URL " + url, e);
        }
        if (rpcUrl.host == null) {
            throw new Exception("Could not retrieve InetSocketAddress from RPC URL " + url);
        }
        return new InetSocketAddress(rpcUrl.host, rpcUrl.port);
    }

    @Override
    public long getMaximumMessageSizeInBytes(Configuration config) {
        return NettyRpcConfiguration.extractMaximumFramesize(config);
    }

    private static final class Builder implements RpcServiceBuilder {

        private final Configuration configuration;
        @Nullable private final String externalAddress;
        @Nullable private final String externalPortRange;
        private String componentName = "flink";
        private String bindAddress = NetUtils.getWildcardIPAddress();
        @Nullable private Integer bindPort;
        @Nullable private ForkJoinExecutorConfiguration forkJoinConfiguration;
        @Nullable private FixedThreadPoolExecutorConfiguration fixedConfiguration;

        private Builder(
                Configuration configuration,
                @Nullable String externalAddress,
                @Nullable String externalPortRange) {
            this.configuration = checkNotNull(configuration);
            this.externalAddress = externalAddress;
            this.externalPortRange = externalPortRange;
        }

        @Override
        public RpcServiceBuilder withComponentName(String name) {
            this.componentName = checkNotNull(name);
            return this;
        }

        @Override
        public RpcServiceBuilder withBindAddress(String bindAddress) {
            this.bindAddress = checkNotNull(bindAddress);
            return this;
        }

        @Override
        public RpcServiceBuilder withBindPort(int bindPort) {
            checkArgument(NetUtils.isValidHostPort(bindPort), "Invalid port number: " + bindPort);
            this.bindPort = bindPort;
            return this;
        }

        @Override
        public RpcServiceBuilder withExecutorConfiguration(
                FixedThreadPoolExecutorConfiguration executorConfiguration) {
            this.fixedConfiguration = executorConfiguration;
            this.forkJoinConfiguration = null;
            return this;
        }

        @Override
        public RpcServiceBuilder withExecutorConfiguration(
                ForkJoinExecutorConfiguration executorConfiguration) {
            this.forkJoinConfiguration = executorConfiguration;
            this.fixedConfiguration = null;
            return this;
        }

        @Override
        public RpcService createAndStart() throws Exception {
            final NettyRpcConfiguration rpcConfiguration = new NettyRpcConfiguration(configuration);
            if (externalAddress == null) {
                return new NettyRpcService(
                        rpcConfiguration, componentName, createDispatcher(), null, -1, null, -1);
            }

            final Iterator<Integer> ports;
            try {
                ports = NetUtils.getPortRangeFromString(externalPortRange);
            } catch (Exception e) {
                throw new IllegalArgumentException(
                        "Invalid port range definition: " + externalPortRange);
            }
            while (ports.hasNext()) {
                final int externalPort = ports.next();
                final ExecutorService dispatcher = createDispatcher();
                try {
                    return new NettyRpcService(
                            rpcConfiguration,
                            componentName,
                            dispatcher,
                            externalAddress,
                            externalPort,
                            bindAddress,
                            bindPort == null ? externalPort : bindPort);
                } catch (Throwable t) {
                    // an Error as well: the threads of the dispatcher are not daemons
                    dispatcher.shutdownNow();
                    if (!(t instanceof BindException)) {
                        throw t;
                    } // else try the next port
                }
            }
            throw new BindException(
                    "Could not start RPC service on any port in port range " + externalPortRange);
        }

        private ExecutorService createDispatcher() {
            final String threadNamePrefix = componentName + "-rpc-dispatcher-";
            final AtomicInteger threadNumber = new AtomicInteger();
            if (fixedConfiguration != null) {
                final int priority = fixedConfiguration.getThreadPriority();
                final ThreadPoolExecutor executor =
                        new ThreadPoolExecutor(
                                fixedConfiguration.getMaxNumThreads(),
                                fixedConfiguration.getMaxNumThreads(),
                                60L,
                                TimeUnit.SECONDS,
                                new LinkedBlockingQueue<>(),
                                runnable -> {
                                    final Thread thread =
                                            new Thread(
                                                    runnable,
                                                    threadNamePrefix
                                                            + threadNumber.incrementAndGet());
                                    thread.setDaemon(false);
                                    thread.setPriority(priority);
                                    thread.setUncaughtExceptionHandler(
                                            FatalExitExceptionHandler.INSTANCE);
                                    return thread;
                                });
                executor.allowCoreThreadTimeOut(true);
                return executor;
            }
            final ForkJoinExecutorConfiguration forkJoin =
                    forkJoinConfiguration != null
                            ? forkJoinConfiguration
                            : new ForkJoinExecutorConfiguration(
                                    configuration.get(
                                            RpcOptions.FORK_JOIN_EXECUTOR_PARALLELISM_FACTOR),
                                    configuration.get(
                                            RpcOptions.FORK_JOIN_EXECUTOR_PARALLELISM_MIN),
                                    configuration.get(
                                            RpcOptions.FORK_JOIN_EXECUTOR_PARALLELISM_MAX));
            final int parallelism =
                    Math.min(
                            forkJoin.getMaxParallelism(),
                            Math.max(
                                    forkJoin.getMinParallelism(),
                                    (int)
                                            Math.ceil(
                                                    Runtime.getRuntime().availableProcessors()
                                                            * forkJoin.getParallelismFactor())));
            return new ForkJoinPool(
                    parallelism,
                    pool -> {
                        final ForkJoinWorkerThread thread =
                                ForkJoinPool.defaultForkJoinWorkerThreadFactory.newThread(pool);
                        thread.setName(threadNamePrefix + threadNumber.incrementAndGet());
                        thread.setDaemon(false);
                        return thread;
                    },
                    FatalExitExceptionHandler.INSTANCE,
                    true);
        }
    }
}
