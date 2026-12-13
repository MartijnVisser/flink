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

/** A message on its way to an endpoint, with the means to answer it. */
final class Envelope {

    /** Receives the outcome of an ask. */
    interface Responder {
        void success(@Nullable Object value);

        void failure(Throwable cause);
    }

    final Object message;
    @Nullable final Responder responder;

    /** Whether the message arrived over the network, in which case the response is serialized. */
    final boolean remote;

    /** Run once the endpoint is done with the message; releases inbound back-pressure. */
    @Nullable final Runnable onDone;

    Envelope(
            Object message,
            @Nullable Responder responder,
            boolean remote,
            @Nullable Runnable onDone) {
        this.message = message;
        this.responder = responder;
        this.remote = remote;
        this.onDone = onDone;
    }

    void done() {
        if (onDone != null) {
            onDone.run();
        }
    }
}
