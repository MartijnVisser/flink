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

/**
 * One message on the wire: {@code int length | byte type | byte encoding | long id | short
 * nameLength | name | payload}. The id correlates a response with its request; the name is the
 * target endpoint. The encoding says how the payload of a call ({@link #ASK}, {@link #TELL}) or of
 * its outcome ({@link #RESPONSE}, {@link #FAILURE}) is serialized, so that a receiver never has to
 * guess; the payload of the other frames is fixed by the protocol version.
 */
final class Frame {

    /** Internal marker: the channel closed and everything before it has been handled. */
    static final byte DRAINED = 0;

    static final byte CONNECT = 1;
    static final byte CONNECT_OK = 2;
    static final byte ASK = 3;
    static final byte TELL = 4;
    static final byte RESPONSE = 5;
    static final byte FAILURE = 6;

    /**
     * First frame in each direction of a connection, sent by the dialing side and answered by the
     * accepting side. The name identifies the sending RPC service, the payload starts with the
     * range of {@link ProtocolVersions} it speaks. This frame is the same in every protocol
     * version.
     *
     * <p>The dialing side appends the address under which it accepts connections if it offers to
     * share this connection. The accepting side appends {@link #HELLO_GO}, {@link #HELLO_SHARED} or
     * {@link #HELLO_WAIT}.
     */
    static final byte HELLO = 7;

    /** The dialing side may send its calls; the accepting side sends its own elsewhere. */
    static final byte HELLO_GO = 0;

    /**
     * The accepting side is dialing the other side itself at this moment and its address is the
     * smaller one, so its connection is to be the shared one. The dialing side waits: for that
     * connection, or for a second {@link #HELLO} on this one once that dial is settled or has taken
     * too long.
     */
    static final byte HELLO_WAIT = 1;

    /**
     * The dialing side may send its calls, and the accepting side sends its own calls on this
     * connection as well from now on.
     */
    static final byte HELLO_SHARED = 2;

    /** The only payload encoding so far: Java serialization. */
    static final byte JAVA_SERIALIZATION = 1;

    private static final byte[] EMPTY = new byte[0];

    final byte type;
    final byte encoding;
    final long id;
    final String name;
    final byte[] payload;

    Frame(byte type, long id, String name, byte[] payload) {
        this(type, JAVA_SERIALIZATION, id, name, payload);
    }

    Frame(byte type, byte encoding, long id, String name, byte[] payload) {
        this.type = type;
        this.encoding = encoding;
        this.id = id;
        this.name = name;
        this.payload = payload;
    }

    static Frame empty(byte type, long id) {
        return new Frame(type, id, "", EMPTY);
    }

    /** Whether this side can read the payload of a call or of its outcome. */
    boolean hasKnownEncoding() {
        return encoding == JAVA_SERIALIZATION;
    }

    boolean isRequest() {
        return type == CONNECT || type == ASK || type == TELL || type == DRAINED;
    }
}
