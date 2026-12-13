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
import org.apache.flink.runtime.rpc.RpcEndpoint;
import org.apache.flink.runtime.rpc.RpcGateway;
import org.apache.flink.runtime.rpc.RpcService;
import org.apache.flink.runtime.rpc.RpcSystem;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;

/** Services and endpoints for the tests of this module. */
final class NettyRpcTestUtils {

    static NettyRpcService startRemoteService() throws Exception {
        return startRemoteService(new Configuration());
    }

    static NettyRpcService startRemoteService(Configuration configuration) throws Exception {
        return startRemoteService(configuration, "flink");
    }

    static NettyRpcService startRemoteService(Configuration configuration, String componentName)
            throws Exception {
        return (NettyRpcService)
                new NettyRpcSystem()
                        .remoteServiceBuilder(configuration, "localhost", "0")
                        .withBindAddress("localhost")
                        .withComponentName(componentName)
                        .createAndStart();
    }

    /** A service whose endpoints and incoming calls all share a single thread. */
    static NettyRpcService startRemoteServiceWithOneDispatcherThread(Configuration configuration)
            throws Exception {
        return (NettyRpcService)
                new NettyRpcSystem()
                        .remoteServiceBuilder(configuration, "localhost", "0")
                        .withBindAddress("localhost")
                        .withExecutorConfiguration(
                                new RpcSystem.FixedThreadPoolExecutorConfiguration(
                                        1, 1, Thread.NORM_PRIORITY))
                        .createAndStart();
    }

    static NettyRpcService startLocalService(String componentName) throws Exception {
        return (NettyRpcService)
                new NettyRpcSystem()
                        .localServiceBuilder(new Configuration())
                        .withComponentName(componentName)
                        .createAndStart();
    }

    /** Gateway of {@link EchoEndpoint}. */
    interface EchoGateway extends RpcGateway {

        CompletableFuture<String> echo(String value);

        void record(String value);
    }

    /** Answers asks with their argument and remembers the arguments of one-way calls. */
    static final class EchoEndpoint extends RpcEndpoint implements EchoGateway {

        final List<String> recorded = new CopyOnWriteArrayList<>();

        EchoEndpoint(RpcService service, String endpointId) {
            super(service, endpointId);
        }

        @Override
        public CompletableFuture<String> echo(String value) {
            return CompletableFuture.completedFuture(value);
        }

        @Override
        public void record(String value) {
            recorded.add(value);
        }
    }

    private NettyRpcTestUtils() {}
}
