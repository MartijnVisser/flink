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

import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/**
 * Speaks the wire protocol over a plain socket. Tests use it to play a peer that a real RPC service
 * of this build never is, and it writes the frames by hand so that it also pins their layout.
 */
final class RawPeer implements Closeable {

    private static final int READ_TIMEOUT_MILLIS = 10_000;

    static final byte JAVA_SERIALIZATION = 1;

    private final Socket socket;
    private final DataInputStream in;
    private final DataOutputStream out;

    private RawPeer(Socket socket) throws IOException {
        this.socket = socket;
        socket.setSoTimeout(READ_TIMEOUT_MILLIS);
        this.in = new DataInputStream(socket.getInputStream());
        this.out = new DataOutputStream(socket.getOutputStream());
    }

    static RawPeer dial(int port) throws IOException {
        return new RawPeer(new Socket(InetAddress.getLoopbackAddress(), port));
    }

    static RawPeer accept(ServerSocket server) throws IOException {
        return new RawPeer(server.accept());
    }

    static byte[] versions(int min, int max) {
        return ByteBuffer.allocate(8).putInt(min).putInt(max).array();
    }

    void send(byte type, long id, String name, byte[] payload) throws IOException {
        send(type, JAVA_SERIALIZATION, id, name, payload);
    }

    void send(byte type, byte encoding, long id, String name, byte[] payload) throws IOException {
        final byte[] nameBytes = name.getBytes(StandardCharsets.UTF_8);
        out.writeInt(1 + 1 + 8 + 2 + nameBytes.length + payload.length);
        out.writeByte(type);
        out.writeByte(encoding);
        out.writeLong(id);
        out.writeShort(nameBytes.length);
        out.write(nameBytes);
        out.write(payload);
        out.flush();
    }

    /** Returns the next frame, or null if the peer has closed the connection. */
    @Nullable
    Frame receive() throws IOException {
        final int length;
        try {
            length = in.readInt();
        } catch (EOFException e) {
            return null;
        }
        final byte type = in.readByte();
        final byte encoding = in.readByte();
        final long id = in.readLong();
        final byte[] name = new byte[in.readUnsignedShort()];
        in.readFully(name);
        final byte[] payload = new byte[length - 1 - 1 - 8 - 2 - name.length];
        in.readFully(payload);
        return new Frame(type, encoding, id, new String(name, StandardCharsets.UTF_8), payload);
    }

    @Override
    public void close() throws IOException {
        socket.close();
    }
}
