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
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The network side of a {@link NettyRpcService}: a server that accepts connections from other RPC
 * services and one {@link Connection} per remote service for the requests of this service.
 * Responses travel back on the connection their request came on.
 *
 * <p>Two services share one connection ({@link NettyRpcConfiguration#SHARED_CONNECTIONS}): a
 * service that has been dialed sends its own requests on that connection instead of dialing back.
 * If both dial at the same time, the connection dialed by the service with the smaller address is
 * kept. Without sharing each service dials for its own requests.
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
     * Per remote service, the point at which the requests it sent on its earlier connections have
     * all been handled. The requests of its next connection wait for it, so that they cannot
     * overtake requests that arrived on an earlier connection.
     */
    private final Map<String, CompletableFuture<Void>> peers = new ConcurrentHashMap<>();

    /**
     * Per remote service, the channel it dialed last. A new dial of that service closes it: a
     * service dials again only after it has given its earlier connection up.
     */
    private final Map<String, ChannelHandler> dialedByPeer = new ConcurrentHashMap<>();

    private final ConnectionLossLog lossLog = new ConnectionLossLog(System::nanoTime);

    /** Set when this side closes its connections, which is then not worth a report. */
    private volatile boolean closing;

    private volatile FunctionWithException<String, InetAddress, UnknownHostException> hostResolver =
            InetAddress::getByName;

    /**
     * How long a connection of a peer is kept waiting for the dial of this side, see {@link
     * Frame#HELLO_WAIT}. A dial normally takes a few round trips; after a second it has at least
     * lost its first packet.
     */
    private volatile long parkMillis = 1000L;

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
            if (connection.isEstablished() || connection.isClosed()) {
                // the connection of the peer was taken during the lookup
                return;
            }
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
                                        if (!connected.isSuccess()) {
                                            dialFailed(connection, connected.cause());
                                        } else if (connection.isEstablished()
                                                || connection.isClosed()) {
                                            // the connection of the peer was taken meanwhile
                                            connected.channel().close();
                                        } else {
                                            // calls wait in the connection for the answer
                                            connected
                                                    .channel()
                                                    .writeAndFlush(dialHello())
                                                    .addListener(
                                                            ChannelFutureListener
                                                                    .FIRE_EXCEPTION_ON_FAILURE);
                                        }
                                    });
        } catch (Throwable t) {
            // also an unknown host; nothing may escape: from a lookup thread it would end the JVM
            dialFailed(connection, t);
        }
    }

    /** Called for a dial that did not get as far as a finished handshake. */
    private void dialFailed(Connection connection, @Nullable Throwable cause) {
        // nothing is lost if the connection of the peer is used instead
        if (connection.dialFailed(cause)) {
            final String hostPort = connection.getRemoteHostPort();
            if (!closing) {
                lossLog.report(
                        hostPort, "Could not connect to the RPC service at", hostPort, cause);
            }
            connections.remove(hostPort, connection);
        }
    }

    @VisibleForTesting
    void setParkMillis(long parkMillis) {
        this.parkMillis = parkMillis;
    }

    /** The number of connections to other services, in either direction. */
    @VisibleForTesting
    int getOpenConnections() {
        // all channels but the one of the server
        return channels.size() - 1;
    }

    @VisibleForTesting
    void setHostResolver(
            FunctionWithException<String, InetAddress, UnknownHostException> resolver) {
        this.hostResolver = resolver;
    }

    /** The first frame of a dial; the own address is the offer to share the connection. */
    private Frame dialHello() {
        final String ownAddress = configuration.sharedConnections ? service.getHostPort() : null;
        return hello(
                ownAddress == null ? new byte[0] : ownAddress.getBytes(StandardCharsets.UTF_8));
    }

    private Frame hello(byte... afterVersions) {
        final byte[] versions = ProtocolVersions.SUPPORTED.toBytes();
        final byte[] payload = Arrays.copyOf(versions, versions.length + afterVersions.length);
        System.arraycopy(afterVersions, 0, payload, versions.length, afterVersions.length);
        return new Frame(Frame.HELLO, 0L, service.getId(), payload);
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
    private final class ChannelHandler extends SimpleChannelInboundHandler<Frame>
            implements Connection.Waiter {

        /** Whether this side dialed the channel. */
        private final boolean dialed;

        /**
         * The connection whose requests travel on this channel: the one this channel was dialed
         * for, or the one that shares a channel which the peer dialed. Null for a channel of the
         * peer that only carries its requests.
         */
        @Nullable private volatile Connection connection;

        /** The dial of this side whose outcome this channel of the peer waits for. */
        @Nullable private Connection parkedOn;

        /** Whether the peer has been told that it may send its requests on this channel. */
        private boolean answered;

        /**
         * The connection of this side on a channel that this side dialed and the peer shared, at
         * the time when the peer dialed this channel. Set while this side keeps that connection.
         */
        @Nullable private Connection sharedByPeerBefore;

        private final AtomicLong inboundBytes = new AtomicLong();
        private Mailbox<Frame> requests;
        private final CompletableFuture<Void> drained = new CompletableFuture<>();
        private volatile CompletableFuture<Void> previousConnectionDrained =
                CompletableFuture.completedFuture(null);

        /** The service at the other end, as named in its {@link Frame#HELLO}. */
        private String peerName;

        /** The peer name, once this channel is known to carry requests of the peer. */
        @Nullable private volatile String peerId;

        private volatile Channel channel;

        /** The protocol version both sides agreed on; 0 until the handshake is done. */
        private volatile int version;

        /** What broke the connection, if anything did; only used by the I/O thread. */
        @Nullable private Throwable failure;

        private ChannelHandler(@Nullable Connection connection) {
            this.dialed = connection != null;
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
                if (sharedByPeerBefore != null) {
                    replaceChannelGivenUpByPeer();
                }
                if (peerId == null) {
                    // the peer uses a channel that this side dialed without having said so in
                    // its answer: it took the channel over later, see takeOver
                    registerRequests();
                }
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
            final boolean hasMore = frame.payload.length > ProtocolVersions.BYTES;
            if (dialed) {
                final Connection dialing = connection;
                if (dialing.isEstablished() || dialing.isClosed()) {
                    // the connection of the peer was taken instead of this one
                    channel.close();
                    return;
                }
                // a failure reaches the waiting calls through exceptionCaught
                final int negotiated = ProtocolVersions.SUPPORTED.negotiate(peerVersions, peer);
                if (hasMore && frame.payload[ProtocolVersions.BYTES] == Frame.HELLO_WAIT) {
                    return;
                }
                version = negotiated;
                peerName = frame.name;
                if (hasMore && frame.payload[ProtocolVersions.BYTES] == Frame.HELLO_SHARED) {
                    // the requests of the peer come on this channel from now on. They get their
                    // place behind its earlier channels here and not when the first of them is
                    // read: by then the peer may have replaced this channel by another one
                    registerRequests();
                }
                if (!dialing.handshakeDone(channel, null, false)) {
                    channel.close();
                }
                return;
            }
            try {
                version = ProtocolVersions.SUPPORTED.negotiate(peerVersions, peer);
            } catch (HandshakeException e) {
                LOG.warn("Rejecting an RPC connection. {}", e.getMessage());
                // the answer lets the dialing side report both ranges
                channel.writeAndFlush(hello(Frame.HELLO_GO))
                        .addListener(ChannelFutureListener.CLOSE);
                return;
            }
            peerName = frame.name;
            final ChannelHandler earlierDial = dialedByPeer.put(frame.name, this);
            if (earlierDial != null) {
                // A service dials again only after it has given its earlier connection up, and
                // this side may never see that one close: a reset can reach one end only. Calls
                // not yet read from it are dropped with it, so none runs after a call of this
                // connection.
                earlierDial.channel.close();
            }
            final String ownAddress = service.getHostPort();
            if (configuration.sharedConnections && hasMore && ownAddress != null) {
                answerOffer(
                        ownAddress,
                        new String(
                                frame.payload,
                                ProtocolVersions.BYTES,
                                frame.payload.length - ProtocolVersions.BYTES,
                                StandardCharsets.UTF_8));
            } else {
                accept(null);
            }
        }

        /** Decides whether this side sends its requests to the peer on this channel as well. */
        private void answerOffer(String ownAddress, String peerAddress) {
            while (true) {
                final Connection known = connections.get(peerAddress);
                if (known == null
                        || known.isClosed()
                        || (known.isEstablished() && known.isDialedByPeer())) {
                    // there is no connection, or one that the peer had dialed earlier and has
                    // replaced by this one
                    final Connection shared = new Connection(service, peerAddress);
                    if (known == null
                            ? connections.putIfAbsent(peerAddress, shared) == null
                            : connections.replace(peerAddress, known, shared)) {
                        final Channel replaced = known == null ? null : known.channel();
                        if (replaced != null) {
                            replaced.close();
                        }
                        if (!accept(shared)) {
                            accept(null);
                        }
                        return;
                    }
                } else if (known.isEstablished() || ownAddress.equals(peerAddress)) {
                    // this side dialed earlier and keeps its connection for its requests
                    if (known.isEstablished()
                            && !ownAddress.equals(peerAddress)
                            && carriesRequestsOfPeer(known)) {
                        // unless the peer goes on to use this channel
                        sharedByPeerBefore = known;
                    }
                    accept(null);
                    return;
                } else if (ownAddress.compareTo(peerAddress) < 0) {
                    // both sides are dialing: the connection of the smaller address is to be
                    // the shared one, so the peer waits for the dial of this side
                    if (known.park(this)) {
                        parkedOn = known;
                        channel.writeAndFlush(hello(Frame.HELLO_WAIT));
                        // not for long: the connection of the peer works, and a dial that takes
                        // this long has lost packets or will not arrive at all
                        service.schedule(
                                () -> stopWaitingFor(known), parkMillis, TimeUnit.MILLISECONDS);
                        return;
                    }
                } else if (accept(known)) {
                    // the dial of this side is not needed; it is closed when it is answered
                    return;
                }
                // the dial of this side was settled meanwhile: look again
            }
        }

        private boolean carriesRequestsOfPeer(Connection dialedByThisSide) {
            final Channel used = dialedByThisSide.channel();
            final ChannelHandler handler =
                    used == null ? null : used.pipeline().get(ChannelHandler.class);
            return handler != null && handler.peerId != null;
        }

        /**
         * Called for the first request on this channel if the peer shared a channel that this side
         * dialed when it dialed this one. A service sends its requests on one connection, so the
         * peer has given that channel up, and this side may never see it close: a reset can reach
         * one end only. This side closes it, which lets the requests of this channel run, and sends
         * its own requests on this channel from now on.
         */
        private void replaceChannelGivenUpByPeer() {
            final Connection givenUp = sharedByPeerBefore;
            sharedByPeerBefore = null;
            final String peerAddress = givenUp.getRemoteHostPort();
            final Connection shared = new Connection(service, peerAddress);
            // not if this side has dialed again meanwhile: the peer answers that dial
            final boolean replaced =
                    connections.replace(peerAddress, givenUp, shared)
                            || connections.putIfAbsent(peerAddress, shared) == null;
            final Channel old = givenUp.channel();
            if (old != null) {
                old.close();
            }
            if (replaced) {
                accept(shared);
            }
        }

        /**
         * Lets the peer send its requests on this channel, and sends the requests of the given
         * connection of this side on it as well.
         *
         * @return false if the connection cannot use this channel; nothing was answered then
         */
        private boolean accept(@Nullable Connection toShare) {
            if (peerId == null) {
                registerRequests();
            }
            final Frame go =
                    answered ? null : hello(toShare == null ? Frame.HELLO_GO : Frame.HELLO_SHARED);
            if (toShare != null) {
                if (!toShare.handshakeDone(channel, go, true)) {
                    return false;
                }
                connection = toShare;
            } else if (go != null) {
                channel.writeAndFlush(go);
            }
            answered = true;
            return true;
        }

        /** Puts the requests of the peer on this channel behind those of its earlier channels. */
        private void registerRequests() {
            peerId = peerName;
            peers.compute(
                    peerName,
                    (name, earlier) -> {
                        if (earlier == null) {
                            return drained;
                        }
                        previousConnectionDrained = earlier;
                        // all of them: a channel that the peer gave up unused must not hide the
                        // one before it
                        return CompletableFuture.allOf(earlier, drained);
                    });
        }

        @Override
        public void dialSucceeded() {
            runInEventLoop(
                    () -> {
                        parkedOn = null;
                        if (channel.isActive()) {
                            accept(null);
                        }
                    },
                    () -> {});
        }

        /** Lets the peer use its connection for its requests; both sides then have their own. */
        private void stopWaitingFor(Connection slowDial) {
            runInEventLoop(
                    () -> {
                        if (parkedOn == slowDial) {
                            slowDial.unpark(this);
                            parkedOn = null;
                            if (channel.isActive()) {
                                accept(null);
                            }
                        }
                    },
                    () -> {});
        }

        @Override
        public void takeOver(Connection failedDial, @Nullable Throwable cause) {
            runInEventLoop(
                    () -> {
                        parkedOn = null;
                        if (!channel.isActive() || !accept(failedDial)) {
                            // the peer may still use its channel for its own requests
                            if (channel.isActive()) {
                                accept(null);
                            }
                            dialFailed(failedDial, cause);
                        }
                    },
                    () -> dialFailed(failedDial, cause));
        }

        private void runInEventLoop(Runnable action, Runnable ifShutDown) {
            try {
                channel.eventLoop().execute(action);
            } catch (RejectedExecutionException e) {
                ifShutDown.run();
            }
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx) {
            // requests that arrived before the close are still handled
            requests.offer(Frame.empty(Frame.DRAINED, 0L));
            service.schedule(() -> drained.complete(null), 30, TimeUnit.SECONDS);
            if (parkedOn != null) {
                parkedOn.unpark(this);
                parkedOn = null;
            }
            connectionLost();
            reportLoss();
            ctx.fireChannelInactive();
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            LOG.debug("Closing RPC connection {} after an error.", ctx.channel(), cause);
            if (failure == null) {
                failure = cause;
            }
            connectionLost();
            ctx.close();
        }

        private void connectionLost() {
            final Connection used = connection;
            if (used == null) {
                return;
            }
            if (used.uses(channel)) {
                connections.remove(used.getRemoteHostPort(), used);
                used.close(failure);
            } else if (dialed) {
                dialFailed(used, failure);
            }
        }

        private void reportLoss() {
            if (closing) {
                return;
            }
            final Connection used = connection;
            if (used != null && used.uses(channel)) {
                lossLog.report(
                        used.getRemoteHostPort(),
                        "Lost the RPC connection to",
                        used.getRemoteHostPort(),
                        failure);
            } else if (!dialed && peerId != null) {
                lossLog.report(
                        peerId, "Lost the RPC connection from", channel.remoteAddress(), failure);
            } else {
                // a dial that failed, which is reported as such, or was not needed in the end; a
                // port probe; or a dialer whose protocol versions were rejected
                LOG.debug(
                        "Connection with {} closed before it was used.",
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
            final Connection connection = this.connection;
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
                    peers.computeIfPresent(
                            peerId, (name, streams) -> streams.isDone() ? null : streams);
                }
                if (!dialed && peerName != null) {
                    dialedByPeer.remove(peerName, this);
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
