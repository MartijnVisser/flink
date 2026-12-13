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

import org.apache.flink.util.InstantiationUtil;

import javax.annotation.Nullable;

import java.io.IOException;

/** The serialized return value of an RPC. */
final class SerializedResult {

    private static final byte[] NULL = new byte[0];

    final byte[] bytes;

    SerializedResult(byte[] bytes) {
        this.bytes = bytes;
    }

    static SerializedResult of(@Nullable Object value) throws IOException {
        return new SerializedResult(
                value == null ? NULL : InstantiationUtil.serializeObject(value));
    }

    @Nullable
    Object deserialize(ClassLoader classLoader) throws IOException, ClassNotFoundException {
        return bytes.length == 0 ? null : InstantiationUtil.deserializeObject(bytes, classLoader);
    }
}
