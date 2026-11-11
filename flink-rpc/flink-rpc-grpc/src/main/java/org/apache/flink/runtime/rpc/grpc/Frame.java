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

import io.grpc.MethodDescriptor;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;

/**
 * What travels over a connection: the kind of message, the id which ties a response to its request,
 * the endpoint it is for, and the serialized message. The payload is opaque to the transport, so
 * that a message which cannot be deserialized fails only its own call.
 */
final class Frame {

    static final byte TELL = 0;
    static final byte ASK = 1;
    static final byte CONNECT = 2;
    static final byte RESULT = 3;
    static final byte FAILURE = 4;

    /** Bytes of a frame in addition to its payload, at most. */
    static final int MAX_OVERHEAD = 128 * 1024;

    final byte type;
    final long id;
    final String target;
    final byte[] payload;

    Frame(byte type, long id, String target, byte[] payload) {
        this.type = type;
        this.id = id;
        this.target = target;
        this.payload = payload;
    }

    static final MethodDescriptor.Marshaller<Frame> MARSHALLER =
            new MethodDescriptor.Marshaller<Frame>() {
                @Override
                public InputStream stream(Frame frame) {
                    final ByteArrayOutputStream bytes =
                            new ByteArrayOutputStream(frame.payload.length + 64);
                    try (DataOutputStream out = new DataOutputStream(bytes)) {
                        out.writeByte(frame.type);
                        out.writeLong(frame.id);
                        out.writeUTF(frame.target);
                        out.write(frame.payload);
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                    return new ByteArrayInputStream(bytes.toByteArray());
                }

                @Override
                public Frame parse(InputStream stream) {
                    try (DataInputStream in = new DataInputStream(stream)) {
                        return new Frame(
                                in.readByte(), in.readLong(), in.readUTF(), in.readAllBytes());
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                }
            };
}
