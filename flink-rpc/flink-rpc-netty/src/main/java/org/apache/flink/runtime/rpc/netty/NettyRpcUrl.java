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

import javax.annotation.Nullable;

import java.net.MalformedURLException;

/**
 * RPC URLs of the form {@code flink-rpc://host:port/endpoint}, or {@code flink-rpc:///endpoint}.
 */
final class NettyRpcUrl {

    static final String PREFIX = "flink-rpc://";

    /** Normalized {@code host:port}, or null for an endpoint without a network address. */
    @Nullable final String hostPort;

    @Nullable final String host;
    final int port;
    final String endpointName;

    private NettyRpcUrl(
            @Nullable String hostPort, @Nullable String host, int port, String endpointName) {
        this.hostPort = hostPort;
        this.host = host;
        this.port = port;
        this.endpointName = endpointName;
    }

    static String format(@Nullable String hostPort, String endpointName) {
        return PREFIX + (hostPort == null ? "" : hostPort) + '/' + endpointName;
    }

    static NettyRpcUrl parse(String url) throws MalformedURLException {
        if (url == null || !url.startsWith(PREFIX)) {
            throw new MalformedURLException(
                    "Not an RPC URL of this RPC system (expected " + PREFIX + "...): " + url);
        }
        final int slash = url.indexOf('/', PREFIX.length());
        if (slash < 0 || slash == url.length() - 1) {
            throw new MalformedURLException("RPC URL without endpoint name: " + url);
        }
        final String hostPort = url.substring(PREFIX.length(), slash);
        final String endpointName = url.substring(slash + 1);
        if (hostPort.isEmpty()) {
            return new NettyRpcUrl(null, null, -1, endpointName);
        }
        final int colon = hostPort.lastIndexOf(':');
        if (colon <= 0) {
            throw new MalformedURLException("RPC URL without port: " + url);
        }
        final int port;
        try {
            port = Integer.parseInt(hostPort.substring(colon + 1));
        } catch (NumberFormatException e) {
            throw new MalformedURLException("RPC URL with invalid port: " + url);
        }
        String host = hostPort.substring(0, colon);
        if (host.startsWith("[") && host.endsWith("]")) {
            host = host.substring(1, host.length() - 1);
        }
        return new NettyRpcUrl(hostPort, host, port, endpointName);
    }
}
