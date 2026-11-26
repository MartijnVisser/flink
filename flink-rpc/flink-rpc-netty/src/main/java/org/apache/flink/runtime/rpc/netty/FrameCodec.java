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

import org.apache.flink.shaded.netty4.io.netty.buffer.ByteBuf;
import org.apache.flink.shaded.netty4.io.netty.buffer.Unpooled;
import org.apache.flink.shaded.netty4.io.netty.channel.ChannelHandlerContext;
import org.apache.flink.shaded.netty4.io.netty.handler.codec.MessageToMessageCodec;

import java.nio.charset.StandardCharsets;
import java.util.List;

/** Translates between {@link Frame}s and bytes. Expects length-delimited input. */
final class FrameCodec extends MessageToMessageCodec<ByteBuf, Frame> {

    static final int LENGTH_FIELD_BYTES = 4;

    /** Room for the header and the endpoint name on top of the configured frame size. */
    static final int HEADER_ALLOWANCE = 64 * 1024;

    @Override
    protected void encode(ChannelHandlerContext ctx, Frame frame, List<Object> out) {
        final byte[] name = frame.name.getBytes(StandardCharsets.UTF_8);
        final int headerLength = 1 + 1 + 8 + 2 + name.length;
        final ByteBuf header = ctx.alloc().buffer(LENGTH_FIELD_BYTES + headerLength);
        header.writeInt(headerLength + frame.payload.length);
        header.writeByte(frame.type);
        header.writeByte(frame.encoding);
        header.writeLong(frame.id);
        header.writeShort(name.length);
        header.writeBytes(name);
        out.add(header);
        if (frame.payload.length > 0) {
            out.add(Unpooled.wrappedBuffer(frame.payload));
        }
    }

    @Override
    protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) {
        final byte type = in.readByte();
        final byte encoding = in.readByte();
        final long id = in.readLong();
        final byte[] name = new byte[in.readUnsignedShort()];
        in.readBytes(name);
        final byte[] payload = new byte[in.readableBytes()];
        in.readBytes(payload);
        out.add(new Frame(type, encoding, id, new String(name, StandardCharsets.UTF_8), payload));
    }
}
