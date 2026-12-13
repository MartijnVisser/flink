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

import java.time.Duration;
import java.util.concurrent.CompletableFuture;

/** Target for an endpoint of the same RPC service; messages are passed by reference. */
final class LocalTarget implements RpcTarget {

    private final NettyRpcService service;
    private final EndpointActor actor;

    LocalTarget(NettyRpcService service, EndpointActor actor) {
        this.service = service;
        this.actor = actor;
    }

    EndpointActor getActor() {
        return actor;
    }

    @Override
    public boolean isLocal() {
        return true;
    }

    @Override
    public void tell(Object message) {
        actor.enqueue(new Envelope(message, null, false, null));
    }

    @Override
    public CompletableFuture<Object> ask(Object message, Duration timeout) {
        final CompletableFuture<Object> response = new CompletableFuture<>();
        service.timeoutAfter(response, timeout, actor.getAddress());
        actor.enqueue(
                new Envelope(
                        message,
                        new Envelope.Responder() {
                            @Override
                            public void success(Object value) {
                                response.complete(value);
                            }

                            @Override
                            public void failure(Throwable cause) {
                                response.completeExceptionally(cause);
                            }
                        },
                        false,
                        null));
        return response;
    }
}
