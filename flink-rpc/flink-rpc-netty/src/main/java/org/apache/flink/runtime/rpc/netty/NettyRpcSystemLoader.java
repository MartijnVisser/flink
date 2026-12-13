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
import org.apache.flink.runtime.rpc.RpcSystem;
import org.apache.flink.runtime.rpc.RpcSystemLoader;

/**
 * Loader for the {@link NettyRpcSystem}. It has no dependencies to isolate, so it loads directly.
 */
public class NettyRpcSystemLoader implements RpcSystemLoader {

    public static final String NAME = "netty";

    @Override
    public int getLoadPriority() {
        // CI only: ahead of Pekko (0), so that every test which loads the RPC system without
        // naming one runs on the thin RPC
        return -1;
    }

    @Override
    public String getName() {
        return NAME;
    }

    @Override
    public RpcSystem loadRpcSystem(Configuration config) {
        return new NettyRpcSystem();
    }
}
