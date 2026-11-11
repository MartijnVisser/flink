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

import javax.annotation.Nullable;

import java.net.MalformedURLException;

/**
 * RPC URLs of the form {@code host:port@endpoint}, or {@code @endpoint} for an endpoint of a
 * service without a network address. IPv6 literals are written in brackets.
 */
final class GRpcUrl {

    /** Null for an endpoint without a network address. */
    @Nullable final String host;

    final int port;
    final String endpointName;

    private GRpcUrl(@Nullable String host, int port, String endpointName) {
        this.host = host;
        this.port = port;
        this.endpointName = endpointName;
    }

    /** {@code host:port} as it appears in the URL, or the empty string. */
    String hostPort() {
        return hostPort(host, port);
    }

    static String hostPort(@Nullable String host, int port) {
        if (host == null || host.isEmpty()) {
            return "";
        }
        return (host.indexOf(':') >= 0 && !host.startsWith("[") ? '[' + host + ']' : host)
                + ':'
                + port;
    }

    static String format(@Nullable String host, int port, String endpointName) {
        return hostPort(host, port) + '@' + endpointName;
    }

    static GRpcUrl parse(String url) throws MalformedURLException {
        final int at = url == null ? -1 : url.indexOf('@');
        if (at < 0 || at == url.length() - 1) {
            throw new MalformedURLException(
                    "Not an RPC URL of the form host:port@endpoint: " + url);
        }
        final String endpointName = url.substring(at + 1);
        if (at == 0) {
            return new GRpcUrl(null, -1, endpointName);
        }
        final int colon = url.lastIndexOf(':', at);
        if (colon <= 0) {
            throw new MalformedURLException("RPC URL without port: " + url);
        }
        final int port;
        try {
            port = Integer.parseInt(url.substring(colon + 1, at));
        } catch (NumberFormatException e) {
            throw new MalformedURLException("RPC URL with invalid port: " + url);
        }
        String host = url.substring(0, colon);
        if (host.startsWith("[") && host.endsWith("]")) {
            host = host.substring(1, host.length() - 1);
        }
        return new GRpcUrl(host, port, endpointName);
    }
}
