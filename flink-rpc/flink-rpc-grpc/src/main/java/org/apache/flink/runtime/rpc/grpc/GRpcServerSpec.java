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

import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.ServerCallHandler;
import io.grpc.ServerServiceDefinition;
import io.grpc.ServiceDescriptor;

import static io.grpc.MethodDescriptor.generateFullMethodName;

/** This class contains the gRPC spec for the transport layer. */
public class GRpcServerSpec {

    private static final String SERVICE = "Server";

    /**
     * The version of the frames and of the handshake. A service only accepts streams of its own
     * version, so that a change of either is refused when the stream starts instead of being
     * misread.
     */
    static final String VERSION = "1";

    static final Metadata.Key<String> VERSION_KEY =
            Metadata.Key.of("flink-rpc-version", Metadata.ASCII_STRING_MARSHALLER);

    /** One stream per pair of services and direction carries all calls, in order. */
    static final MethodDescriptor<Frame, Frame> METHOD =
            MethodDescriptor.<Frame, Frame>newBuilder()
                    .setType(MethodDescriptor.MethodType.BIDI_STREAMING)
                    .setFullMethodName(generateFullMethodName(SERVICE, "setupConnection"))
                    .setRequestMarshaller(Frame.MARSHALLER)
                    .setResponseMarshaller(Frame.MARSHALLER)
                    .build();

    static ServerServiceDefinition createService(ServerCallHandler<Frame, Frame> handler) {
        return ServerServiceDefinition.builder(
                        ServiceDescriptor.newBuilder(SERVICE).addMethod(METHOD).build())
                .addMethod(METHOD, handler)
                .build();
    }

    private GRpcServerSpec() {}
}
