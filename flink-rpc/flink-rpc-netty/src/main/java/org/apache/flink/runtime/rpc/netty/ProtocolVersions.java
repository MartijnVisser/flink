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

import org.apache.flink.runtime.rpc.exceptions.HandshakeException;

import java.nio.ByteBuffer;

import static org.apache.flink.util.Preconditions.checkArgument;

/**
 * An inclusive range of versions of the wire protocol. Each side of a connection announces the
 * range it speaks in its {@link Frame#HELLO}, and the connection uses the highest version that both
 * ranges contain.
 *
 * <p>A new protocol version raises the upper bound of {@link #SUPPORTED}; code that differs between
 * versions branches on the version negotiated for the connection.
 */
final class ProtocolVersions {

    static final ProtocolVersions SUPPORTED = new ProtocolVersions(1, 1);

    /** Length of a range on the wire. */
    static final int BYTES = 2 * Integer.BYTES;

    final int min;
    final int max;

    ProtocolVersions(int min, int max) {
        checkArgument(min <= max, "Invalid range of protocol versions: %s to %s.", min, max);
        this.min = min;
        this.max = max;
    }

    byte[] toBytes() {
        return ByteBuffer.allocate(BYTES).putInt(min).putInt(max).array();
    }

    static ProtocolVersions fromBytes(byte[] bytes) throws HandshakeException {
        if (bytes.length < BYTES) {
            throw new HandshakeException("The peer did not announce its RPC protocol versions.");
        }
        final ByteBuffer buffer = ByteBuffer.wrap(bytes);
        final int min = buffer.getInt();
        final int max = buffer.getInt();
        if (min > max) {
            throw new HandshakeException(
                    String.format(
                            "The peer announced an invalid range of RPC protocol versions: %d to %d.",
                            min, max));
        }
        return new ProtocolVersions(min, max);
    }

    /**
     * Returns the highest version that this range and the peer's range have in common.
     *
     * @throws HandshakeException if the ranges do not overlap
     */
    int negotiate(ProtocolVersions peerVersions, String peer) throws HandshakeException {
        final int version = Math.min(max, peerVersions.max);
        if (version < Math.max(min, peerVersions.min)) {
            throw new HandshakeException(
                    String.format(
                            "No common RPC protocol version: this side speaks versions %d to %d, %s speaks versions %d to %d. Please verify that all components run compatible Flink versions.",
                            min, max, peer, peerVersions.min, peerVersions.max));
        }
        return version;
    }
}
