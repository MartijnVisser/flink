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

import org.apache.flink.annotation.VisibleForTesting;
import org.apache.flink.runtime.rpc.exceptions.HandshakeException;
import org.apache.flink.runtime.rpc.exceptions.RecipientUnreachableException;
import org.apache.flink.runtime.rpc.exceptions.RpcConnectionException;
import org.apache.flink.runtime.rpc.exceptions.RpcException;
import org.apache.flink.util.InstantiationUtil;
import org.apache.flink.util.SerializedThrowable;
import org.apache.flink.util.function.FunctionWithException;

import org.apache.flink.shaded.netty4.io.netty.bootstrap.Bootstrap;
import org.apache.flink.shaded.netty4.io.netty.bootstrap.ServerBootstrap;
import org.apache.flink.shaded.netty4.io.netty.buffer.UnpooledByteBufAllocator;
import org.apache.flink.shaded.netty4.io.netty.channel.Channel;
import org.apache.flink.shaded.netty4.io.netty.channel.ChannelFutureListener;
import org.apache.flink.shaded.netty4.io.netty.channel.ChannelHandlerContext;
import org.apache.flink.shaded.netty4.io.netty.channel.ChannelInitializer;
import org.apache.flink.shaded.netty4.io.netty.channel.ChannelOption;
import org.apache.flink.shaded.netty4.io.netty.channel.EventLoopGroup;
import org.apache.flink.shaded.netty4.io.netty.channel.SimpleChannelInboundHandler;
import org.apache.flink.shaded.netty4.io.netty.channel.group.ChannelGroup;
import org.apache.flink.shaded.netty4.io.netty.channel.group.DefaultChannelGroup;
import org.apache.flink.shaded.netty4.io.netty.channel.nio.NioEventLoopGroup;
import org.apache.flink.shaded.netty4.io.netty.channel.socket.nio.NioServerSocketChannel;
import org.apache.flink.shaded.netty4.io.netty.channel.socket.nio.NioSocketChannel;
import org.apache.flink.shaded.netty4.io.netty.handler.codec.LengthFieldBasedFrameDecoder;
import org.apache.flink.shaded.netty4.io.netty.handler.flush.FlushConsolidationHandler;
import org.apache.flink.shaded.netty4.io.netty.handler.ssl.SslContext;
import org.apache.flink.shaded.netty4.io.netty.handler.ssl.SslHandler;
import org.apache.flink.shaded.netty4.io.netty.util.NetUtil;
import org.apache.flink.shaded.netty4.io.netty.util.concurrent.GlobalEventExecutor;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.annotation.Nullable;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The network side of a {@link NettyRpcService}: a server that accepts connections from other RPC
 * services and one outgoing {@link Connection} per remote service. Requests travel on the
 * connection of the service that makes them, responses travel back on the same connection.
 */
final class Transport {

    private static final Logger LOG = LoggerFactory.getLogger(Transport.class);

    private static final int IO_THREADS = 2;

    private final NettyRpcService service;
    private final NettyRpcConfiguration configuration;
    private final ClassLoader flinkClassLoader;
    private final EventLoopGroup eventLoopGroup;
    private final ChannelGroup channels = new DefaultChannelGroup(GlobalEventExecutor.INSTANCE);
    private final Map<String, Connection> connections = new ConcurrentHashMap<>();

    /**
     * Per connecting service, its latest connection. A new connection of that service closes it and
     * waits until its requests have all been handled, so that a reconnect cannot overtake requests
     * that arrived on the old connection.
     */
    private final Map<String, ChannelHandler> peers = new ConcurrentHashMap<>();

    private final ConnectionLossLog lossLog = new ConnectionLossLog(System::nanoTime);

    /** Set when this side closes its connections, which is then not worth a report. */
    private volatile boolean closing;

    private volatile FunctionWithException<String, InetAddress, UnknownHostException> hostResolver =
            InetAddress::getByName;

    private final Bootstrap bootstrap;
    @Nullable private final SslContext clientSslContext;
    @Nullable private final SslContext serverSslContext;
    private final int port;

    /**
     * How long a connection that this side dialed may stay without the answer to its {@link
     * Frame#HELLO}. The time starts when the TCP connection is up, so it also has to cover an SSL
     * handshake, whose own timeout is 10 seconds by default. 20 seconds is the default of the
     * timeout for the TCP connection as well.
     */
    private volatile long handshakeTimeoutMillis = 20_000L;

    Transport(
            NettyRpcService service,
            NettyRpcConfiguration configuration,
            String componentName,
            String bindAddress,
            int bindPort)
            throws Exception {
        this.service = service;
        this.configuration = configuration;
        this.flinkClassLoader = service.getFlinkClassLoader();
        this.clientSslContext =
                configuration.sslEnabled
                        ? NettyRpcSsl.createContext(configuration.configuration, true)
                        : null;
        this.serverSslContext =
                configuration.sslEnabled
                        ? NettyRpcSsl.createContext(configuration.configuration, false)
                        : null;
        this.eventLoopGroup =
                new NioEventLoopGroup(
                        IO_THREADS, NettyRpcService.threadFactory(componentName + "-rpc-io"));
        this.bootstrap =
                new Bootstrap()
                        .group(eventLoopGroup)
                        .channel(NioSocketChannel.class)
                        .option(ChannelOption.ALLOCATOR, UnpooledByteBufAllocator.DEFAULT)
                        .option(ChannelOption.TCP_NODELAY, true)
                        .option(ChannelOption.SO_KEEPALIVE, true)
                        .option(
                                ChannelOption.CONNECT_TIMEOUT_MILLIS,
                                (int) configuration.connectTimeout.toMillis());
        try {
            final Channel serverChannel =
                    new ServerBootstrap()
                            .group(eventLoopGroup)
                            .channel(NioServerSocketChannel.class)
                            .childOption(ChannelOption.ALLOCATOR, UnpooledByteBufAllocator.DEFAULT)
                            .childOption(ChannelOption.TCP_NODELAY, true)
                            .childOption(ChannelOption.SO_KEEPALIVE, true)
                            .childHandler(
                                    new ChannelInitializer<Channel>() {
                                        @Override
                                        protected void initChannel(Channel channel) {
                                            channels.add(channel);
                                            initPipeline(channel, null, null, -1);
                                        }
                                    })
                            .bind(bindAddress, bindPort)
                            .syncUninterruptibly()
                            .channel();
            channels.add(serverChannel);
            this.port = ((InetSocketAddress) serverChannel.localAddress()).getPort();
        } catch (Throwable t) {
            eventLoopGroup.shutdownGracefully(0, 1, TimeUnit.SECONDS);
            throw t;
        }
    }

    int getPort() {
        return port;
    }

    /** Sum over all connections; exposed for leak checks. */
    int getPendingRequests() {
        return connections.values().stream().mapToInt(Connection::getPendingRequests).sum();
    }

    @VisibleForTesting
    void setHandshakeTimeoutMillis(long handshakeTimeoutMillis) {
        this.handshakeTimeoutMillis = handshakeTimeoutMillis;
    }

    private void initPipeline(
            Channel channel,
            @Nullable Connection connection,
            @Nullable String host,
            int remotePort) {
        if (configuration.sslEnabled) {
            final SslHandler sslHandler =
                    connection == null
                            ? serverSslContext.newHandler(channel.alloc())
                            : clientSslContext.newHandler(channel.alloc(), host, remotePort);
            NettyRpcSsl.applyTimeouts(sslHandler, configuration.configuration);
            channel.pipeline().addLast(sslHandler);
        }
        channel.pipeline()
                .addLast(new FlushConsolidationHandler(256, true))
                .addLast(
                        new LengthFieldBasedFrameDecoder(
                                (int)
                                        Math.min(
                                                Integer.MAX_VALUE,
                                                configuration.maximumFramesize
                                                        + FrameCodec.HEADER_ALLOWANCE),
                                0,
                                FrameCodec.LENGTH_FIELD_BYTES,
                                0,
                                FrameCodec.LENGTH_FIELD_BYTES))
                .addLast(new FrameCodec())
                .addLast(new ChannelHandler(connection));
    }

    /** Returns the connection to the given service, dialing if there is none. */
    Connection connection(NettyRpcUrl url) {
        final Connection existing = connections.get(url.hostPort);
        if (existing != null && !existing.isClosed()) {
            return existing;
        }
        final Connection fresh = new Connection(service, url.hostPort);
        final Connection current =
                connections.compute(
                        url.hostPort,
                        (hostPort, known) -> known != null && !known.isClosed() ? known : fresh);
        if (current == fresh) {
            if (NetUtil.isValidIpV4Address(url.host) || NetUtil.isValidIpV6Address(url.host)) {
                // nothing to look up, so nothing to wait for behind the lookups of other hosts
                dial(fresh, url);
            } else {
                // the lookup of a host name can block: it gets neither an I/O thread, which
                // serves many connections, nor a dispatcher thread, which the endpoints need
                service.runLookup(() -> dial(fresh, url));
            }
        }
        return current;
    }

    private void dial(Connection connection, NettyRpcUrl url) {
        try {
            final InetSocketAddress address =
                    new InetSocketAddress(hostResolver.apply(url.host), url.port);
            bootstrap
                    .clone()
                    .handler(
                            new ChannelInitializer<Channel>() {
                                @Override
                                protected void initChannel(Channel channel) {
                                    channels.add(channel);
                                    initPipeline(channel, connection, url.host, url.port);
                                }
                            })
                    .connect(address)
                    .addListener(
                            (ChannelFutureListener)
                                    connected -> {
                                        if (connected.isSuccess()) {
                                            // calls wait in the connection for the answer
                                            connected
                                                    .channel()
                                                    .writeAndFlush(hello())
                                                    .addListener(
                                                            ChannelFutureListener
                                                                    .FIRE_EXCEPTION_ON_FAILURE);
                                        } else {
                                            connectFailed(connection, connected.cause());
                                        }
                                    });
        } catch (Throwable t) {
            // also an unknown host; nothing may escape: from a lookup thread it would end the JVM
            connectFailed(connection, t);
        }
    }

    private void connectFailed(Connection connection, Throwable cause) {
        final String hostPort = connection.getRemoteHostPort();
        if (!closing) {
            lossLog.report(hostPort, "Could not connect to the RPC service at", hostPort, cause);
        }
        connections.remove(hostPort, connection);
        connection.close(cause);
    }

    @VisibleForTesting
    void setHostResolver(
            FunctionWithException<String, InetAddress, UnknownHostException> resolver) {
        this.hostResolver = resolver;
    }

    private Frame hello() {
        return new Frame(Frame.HELLO, 0L, service.getId(), ProtocolVersions.SUPPORTED.toBytes());
    }

    /** Asks the remote service whether it has the endpoint and whether it supports the gateway. */
    CompletableFuture<String> handshake(NettyRpcUrl url, Class<?> gateway, String address) {
        final CompletableFuture<Object> response = new CompletableFuture<>();
        connection(url)
                .request(
                        Frame.CONNECT,
                        url.endpointName,
                        gateway.getName().getBytes(StandardCharsets.UTF_8),
                        response);
        service.timeoutAfter(response, configuration.askTimeout, address);
        return response.handle(
                (incarnation, failure) -> {
                    if (failure instanceof HandshakeException) {
                        throw new java.util.concurrent.CompletionException(failure);
                    } else if (failure != null) {
                        throw new java.util.concurrent.CompletionException(
                                new RpcConnectionException(
                                        String.format(
                                                "Could not connect to rpc endpoint under address %s.",
                                                address),
                                        failure));
                    }
                    // the name of the endpoint, which differs from the requested one for
                    // wildcard names, followed by its incarnation
                    return new String((byte[]) incarnation, StandardCharsets.UTF_8);
                });
    }

    private static final long SHUTDOWN_DRAIN_SECONDS = 5L;

    CompletableFuture<Void> close() {
        closing = true;
        final CompletableFuture<Void> closed = new CompletableFuture<>();
        // calls made before the close are sent, unless their serialization takes too long
        final CompletableFuture<?>[] drained =
                connections.values().stream()
                        .map(Connection::drained)
                        .toArray(CompletableFuture<?>[]::new);
        CompletableFuture.allOf(drained)
                .orTimeout(SHUTDOWN_DRAIN_SECONDS, TimeUnit.SECONDS)
                .whenComplete(
                        (drainedIgnored, drainFailure) ->
                                channels.close()
                                        .addListener(
                                                ignored ->
                                                        eventLoopGroup
                                                                .shutdownGracefully(
                                                                        0, 1, TimeUnit.SECONDS)
                                                                .addListener(
                                                                        alsoIgnored ->
                                                                                closed.complete(
                                                                                        null))));
        return closed;
    }

    private static byte[] serializeFailure(Throwable failure) {
        try {
            return InstantiationUtil.serializeObject(failure);
        } catch (Throwable t) {
            // an exception that cannot travel must not turn into a timeout at the caller
            try {
                return InstantiationUtil.serializeObject(new SerializedThrowable(failure));
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    /** Handles the frames of one channel, in either direction. */
    private final class ChannelHandler extends SimpleChannelInboundHandler<Frame> {

        /** Null for channels accepted by the server. */
        @Nullable private final Connection connection;

        private final AtomicLong inboundBytes = new AtomicLong();
        private Mailbox<Frame> requests;
        private final CompletableFuture<Void> drained = new CompletableFuture<>();
        private volatile CompletableFuture<Void> previousConnectionDrained =
                CompletableFuture.completedFuture(null);
        @Nullable private volatile String peerId;
        private volatile Channel channel;

        /** The protocol version both sides agreed on; 0 until the handshake is done. */
        private volatile int version;

        /** What broke the connection, if anything did; only used by the I/O thread. */
        @Nullable private Throwable failure;

        private ChannelHandler(@Nullable Connection connection) {
            this.connection = connection;
        }

        @Override
        public void handlerAdded(ChannelHandlerContext ctx) {
            channel = ctx.channel();
            // one mailbox per channel keeps the order of requests while they are deserialized
            // off the I/O thread
            requests =
                    new Mailbox<>(
                            runnable ->
                                    previousConnectionDrained.whenComplete(
                                            (ignored, failure) -> service.runDetached(runnable)),
                            this::handleRequest,
                            frame -> {});
        }

        @Override
        public void channelActive(ChannelHandlerContext ctx) throws Exception {
            if (connection != null) {
                // this side dialed: a listener that accepts the connection and then says nothing
                // must not keep the calls waiting for good
                final long timeoutMillis = handshakeTimeoutMillis;
                ctx.executor()
                        .schedule(
                                () -> {
                                    if (version == 0 && ctx.channel().isActive()) {
                                        exceptionCaught(
                                                ctx,
                                                new HandshakeException(
                                                        String.format(
                                                                "The RPC service at %s did not answer the handshake within %d ms.",
                                                                ctx.channel().remoteAddress(),
                                                                timeoutMillis)));
                                    }
                                },
                                timeoutMillis,
                                TimeUnit.MILLISECONDS);
            }
            super.channelActive(ctx);
        }

        @Override
        protected void channelRead0(ChannelHandlerContext ctx, Frame frame)
                throws HandshakeException {
            if (version == 0) {
                handleHello(frame);
            } else if (frame.isRequest()) {
                if (inboundBytes.addAndGet(frame.payload.length)
                        > configuration.inboundHighWaterMark) {
                    // stop reading until the endpoints have caught up; the sender's TCP window
                    // fills and its outbound limit takes over
                    channel.config().setAutoRead(false);
                    resumeReadingIfCaughtUp();
                }
                requests.offer(frame);
            } else if (connection != null) {
                service.runDetached(() -> handleResponse(frame));
            }
        }

        private void handleHello(Frame frame) throws HandshakeException {
            if (frame.type != Frame.HELLO) {
                throw new HandshakeException(
                        "The first frame of an RPC connection must announce the protocol versions.");
            }
            final ProtocolVersions peerVersions = ProtocolVersions.fromBytes(frame.payload);
            final String peer = "the RPC service at " + channel.remoteAddress();
            if (connection != null) {
                // a failure reaches the waiting calls through exceptionCaught
                version = ProtocolVersions.SUPPORTED.negotiate(peerVersions, peer);
                connection.handshakeDone(channel);
                return;
            }
            try {
                version = ProtocolVersions.SUPPORTED.negotiate(peerVersions, peer);
            } catch (HandshakeException e) {
                LOG.warn("Rejecting an RPC connection. {}", e.getMessage());
                // the answer lets the dialing side report both ranges
                channel.writeAndFlush(hello()).addListener(ChannelFutureListener.CLOSE);
                return;
            }
            peerId = frame.name;
            final ChannelHandler previous = peers.put(frame.name, this);
            if (previous != null) {
                previousConnectionDrained = previous.drained;
                // A service dials again only after it has given its earlier connection up, and
                // this side may never see that one close: a reset can reach one end only. Calls
                // not yet read from it are dropped with it, so none runs after a call of this
                // connection.
                previous.channel.close();
            }
            channel.writeAndFlush(hello());
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx) {
            // requests that arrived before the close are still handled
            requests.offer(Frame.empty(Frame.DRAINED, 0L));
            service.schedule(() -> drained.complete(null), 30, TimeUnit.SECONDS);
            if (connection != null) {
                connections.remove(connection.getRemoteHostPort(), connection);
                connection.close(null);
            }
            reportLoss();
            ctx.fireChannelInactive();
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            LOG.debug("Closing RPC connection {} after an error.", ctx.channel(), cause);
            if (failure == null) {
                failure = cause;
            }
            if (connection != null) {
                connections.remove(connection.getRemoteHostPort(), connection);
                connection.close(cause);
            }
            ctx.close();
        }

        private void reportLoss() {
            if (closing) {
                return;
            }
            if (connection != null) {
                lossLog.report(
                        connection.getRemoteHostPort(),
                        "Lost the RPC connection to",
                        connection.getRemoteHostPort(),
                        failure);
            } else if (peerId != null) {
                lossLog.report(
                        peerId, "Lost the RPC connection from", channel.remoteAddress(), failure);
            } else {
                // not a peer: a port probe, or a dialer whose protocol versions were rejected
                LOG.debug(
                        "Connection from {} closed before the handshake.",
                        channel.remoteAddress(),
                        failure);
            }
        }

        private void release(int size) {
            if (inboundBytes.addAndGet(-size) <= configuration.inboundHighWaterMark / 2
                    && !channel.config().isAutoRead()) {
                channel.eventLoop().execute(this::resumeReadingIfCaughtUp);
            }
        }

        /** Runs in the I/O thread, like the pause, so the two cannot interleave. */
        private void resumeReadingIfCaughtUp() {
            if (inboundBytes.get() <= configuration.inboundHighWaterMark / 2
                    && !channel.config().isAutoRead()) {
                channel.config().setAutoRead(true);
            }
        }

        private void handleResponse(Frame frame) {
            try {
                if (frame.type != Frame.CONNECT_OK && !frame.hasKnownEncoding()) {
                    connection.complete(
                            frame.id,
                            null,
                            new RpcException(
                                    "Could not read the RPC response: unknown payload encoding "
                                            + frame.encoding
                                            + '.'));
                } else if (frame.type == Frame.FAILURE) {
                    final Throwable failure =
                            InstantiationUtil.deserializeObject(frame.payload, flinkClassLoader);
                    connection.complete(frame.id, null, failure);
                } else if (frame.type == Frame.RESPONSE) {
                    connection.complete(frame.id, new SerializedResult(frame.payload), null);
                } else {
                    connection.complete(frame.id, frame.payload, null);
                }
            } catch (Throwable t) {
                connection.complete(
                        frame.id, null, new RpcException("Could not read the RPC response.", t));
            }
        }

        private void handleRequest(Frame frame) {
            final int size = frame.payload.length;
            if (frame.type == Frame.DRAINED) {
                drained.complete(null);
                if (peerId != null) {
                    peers.remove(peerId, this);
                }
                requests.close();
                return;
            }
            try {
                if (frame.type == Frame.CONNECT) {
                    handleConnect(frame);
                    release(size);
                    return;
                }
                final Envelope.Responder responder =
                        frame.type == Frame.ASK ? responder(frame.id) : null;
                if (!frame.hasKnownEncoding()) {
                    // only this call is lost; the frame boundaries do not depend on the encoding
                    if (responder != null) {
                        responder.failure(
                                new RpcException(
                                        "Could not read the RPC sent to "
                                                + frame.name
                                                + ": unknown payload encoding "
                                                + frame.encoding
                                                + '.'));
                    } else {
                        LOG.warn(
                                "Dropping a one-way RPC sent to {} by {}: unknown payload encoding {}.",
                                frame.name,
                                channel.remoteAddress(),
                                frame.encoding);
                    }
                    release(size);
                    return;
                }
                final EndpointActor actor = service.lookupIncarnation(frame.name);
                if (actor == null) {
                    if (responder != null) {
                        responder.failure(
                                new RecipientUnreachableException(
                                        String.valueOf(channel.remoteAddress()),
                                        service.addressOf(frame.name),
                                        "no such endpoint"));
                    }
                    release(size);
                    return;
                }
                final Object message;
                try {
                    message = InstantiationUtil.deserializeObject(frame.payload, flinkClassLoader);
                } catch (Throwable t) {
                    LOG.warn("Could not deserialize an RPC sent to {}.", frame.name, t);
                    if (responder != null) {
                        responder.failure(
                                new RpcException(
                                        "Could not deserialize the RPC sent to " + frame.name + '.',
                                        t));
                    }
                    release(size);
                    return;
                }
                actor.enqueue(new Envelope(message, responder, true, () -> release(size)));
            } catch (Throwable t) {
                LOG.error("Unexpected error while handling an RPC for {}.", frame.name, t);
                release(size);
            }
        }

        private void handleConnect(Frame frame) {
            final Envelope.Responder responder = responder(frame.id);
            final String gatewayName = new String(frame.payload, StandardCharsets.UTF_8);
            final EndpointActor actor = service.lookup(frame.name);
            if (actor == null) {
                responder.failure(
                        new RpcConnectionException(
                                "No rpc endpoint with name "
                                        + frame.name
                                        + " at "
                                        + service.addressOf(frame.name)
                                        + '.'));
            } else if (!NettyRpcService.supportsGateway(actor, gatewayName, flinkClassLoader)) {
                responder.failure(
                        new HandshakeException(
                                String.format(
                                        "The rpc endpoint does not support the gateway %s.",
                                        gatewayName.substring(gatewayName.lastIndexOf('.') + 1))));
            } else {
                channel.writeAndFlush(
                        new Frame(
                                Frame.CONNECT_OK,
                                frame.id,
                                "",
                                actor.getWireName().getBytes(StandardCharsets.UTF_8)));
            }
        }

        private Envelope.Responder responder(long id) {
            return new Envelope.Responder() {
                @Override
                public void success(@Nullable Object value) {
                    channel.writeAndFlush(
                            new Frame(Frame.RESPONSE, id, "", ((SerializedResult) value).bytes));
                }

                @Override
                public void failure(Throwable cause) {
                    channel.writeAndFlush(
                            new Frame(Frame.FAILURE, id, "", serializeFailure(cause)));
                }
            };
        }
    }
}
