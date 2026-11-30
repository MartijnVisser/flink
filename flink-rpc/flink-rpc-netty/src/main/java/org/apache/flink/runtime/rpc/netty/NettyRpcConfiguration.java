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

import org.apache.flink.configuration.ConfigOption;
import org.apache.flink.configuration.ConfigOptions;
import org.apache.flink.configuration.Configuration;
import org.apache.flink.configuration.MemorySize;
import org.apache.flink.configuration.RpcOptions;
import org.apache.flink.configuration.SecurityOptions;

import java.time.Duration;

/** Settings of a {@link NettyRpcService}, read from the transport-neutral subset of RpcOptions. */
final class NettyRpcConfiguration {

    /**
     * Not documented: whether two RPC services share one connection, as Pekko does, instead of each
     * dialing the other for its own calls. Both sides must have it enabled. It is a switch so that
     * the two layouts can be measured against each other.
     */
    static final ConfigOption<Boolean> SHARED_CONNECTIONS =
            ConfigOptions.key("internal.rpc.netty.shared-connections")
                    .booleanType()
                    .defaultValue(true);

    final Configuration configuration;
    final Duration askTimeout;
    final Duration connectTimeout;
    final long maximumFramesize;
    final boolean captureAskCallStack;
    final boolean forceInvocationSerialization;
    final boolean sslEnabled;
    final boolean sharedConnections;

    /** Bytes of requests a sender may have queued per connection before calls are rejected. */
    final long outboundLimit;

    /** Bytes of unprocessed requests per connection above which the receiver stops reading. */
    final long inboundHighWaterMark;

    NettyRpcConfiguration(Configuration configuration) {
        this.configuration = configuration;
        this.askTimeout = configuration.get(RpcOptions.ASK_TIMEOUT_DURATION);
        this.connectTimeout = configuration.get(RpcOptions.TCP_TIMEOUT);
        this.maximumFramesize = extractMaximumFramesize(configuration);
        this.captureAskCallStack = configuration.get(RpcOptions.CAPTURE_ASK_CALLSTACK);
        this.forceInvocationSerialization =
                RpcOptions.isForceRpcInvocationSerializationEnabled(configuration);
        this.sslEnabled =
                configuration.get(RpcOptions.SSL_ENABLED)
                        && SecurityOptions.isInternalSSLEnabled(configuration);
        this.sharedConnections = configuration.get(SHARED_CONNECTIONS);
        this.outboundLimit = Math.max(64L << 20, 4 * maximumFramesize);
        this.inboundHighWaterMark = Math.max(16L << 20, 2 * maximumFramesize);
    }

    static long extractMaximumFramesize(Configuration configuration) {
        return MemorySize.parse(configuration.get(RpcOptions.FRAMESIZE)).getBytes();
    }
}
