/*
 * Copyright The RESTEasy Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.resteasy.netty.client.internal;

import java.util.concurrent.TimeUnit;

import io.netty.channel.Channel;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.handler.codec.http2.DefaultHttp2WindowUpdateFrame;
import io.netty.handler.codec.http2.Http2CodecUtil;
import io.netty.handler.codec.http2.Http2FrameCodec;
import io.netty.handler.codec.http2.Http2FrameCodecBuilder;
import io.netty.handler.codec.http2.Http2FrameStreamException;
import io.netty.handler.codec.http2.Http2GoAwayFrame;
import io.netty.handler.codec.http2.Http2MultiplexHandler;
import io.netty.handler.codec.http2.Http2Settings;
import io.netty.handler.codec.http2.Http2SettingsFrame;
import io.netty.handler.codec.http2.Http2StreamChannel;
import io.netty.handler.codec.http2.Http2StreamChannelBootstrap;
import io.netty.handler.codec.http2.Http2StreamFrameToHttpObjectCodec;
import io.netty.handler.stream.ChunkedWriteHandler;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.concurrent.Future;
import io.netty.util.concurrent.Promise;
import io.netty.util.concurrent.ScheduledFuture;

import dev.resteasy.netty.client.i18n.Messages;

/**
 * An HTTP/2 connection, which carries each exchange on its own stream.
 * <p>
 * Each stream is a child channel whose pipeline converts the exchange's HTTP/1.1 messages to HTTP/2 frames and back.
 * Request header names are sent in lowercase, without the headers HTTP/2 does not allow, such as
 * {@code Connection} and {@code Transfer-Encoding}. The {@code Host} header becomes {@code :authority}. A response
 * has the standard reason phrase of its status, because HTTP/2 does not send one. A stream that is not reading
 * does not send {@code WINDOW_UPDATE}, so the server stops sending data on that stream until it reads again.
 * </p>
 * <p>
 * The connection is ready once a {@code SETTINGS} frame from the server allows at least one stream. After a
 * {@code GOAWAY} from the
 * server it takes no new streams, and it closes once its last active stream ends. Streams the server did not process
 * fail so they can be sent again on another connection.
 * </p>
 *
 * @author <a href="mailto:jperkins@ibm.com">James R. Perkins</a>
 */
public final class Http2Connection extends PooledConnection {
    private final Http2FrameCodec codec;
    private final int maxConcurrentStreams;
    private final Http2StreamChannelBootstrap streams;
    private final Promise<Void> settingsReceived;

    private Http2Connection(final Route route, final Channel channel, final Http2FrameCodec codec,
            final int maxConcurrentStreams) {
        super(route, channel);
        this.codec = codec;
        this.maxConcurrentStreams = maxConcurrentStreams;
        this.settingsReceived = channel.eventLoop().newPromise();
        this.streams = new Http2StreamChannelBootstrap(channel).handler(new ChannelInitializer<Http2StreamChannel>() {
            @Override
            protected void initChannel(final Http2StreamChannel stream) {
                stream.pipeline().addLast(new Http2StreamFrameToHttpObjectCodec(false), new ChunkedWriteHandler(),
                        new ExchangeHandler());
            }
        });
    }

    /**
     * Returns the lower of the local limit on concurrent streams and the server's
     * {@code SETTINGS_MAX_CONCURRENT_STREAMS}. Must be called on the event loop.
     *
     * @return the most exchanges this connection carries at the same time
     */
    @Override
    int capacity() {
        return Math.min(maxConcurrentStreams, codec.connection().local().maxActiveStreams());
    }

    /**
     * Returns the future that completes when a {@code SETTINGS} frame from the server allows at least one stream. It
     * fails if that does not happen within the timeout given to {@link #initialize}, or the connection closes first.
     */
    @Override
    Future<Void> ready() {
        return settingsReceived;
    }

    @Override
    Future<Channel> newStream() {
        final Promise<Channel> promise = channel().eventLoop().newPromise();
        streams.open().addListener((Future<Http2StreamChannel> opened) -> {
            if (opened.isSuccess()) {
                promise.trySuccess(opened.getNow());
            } else {
                promise.tryFailure(opened.cause());
            }
        });
        return promise;
    }

    @Override
    void endStream(final Channel stream, final boolean complete) {
        // Closing a stream that has not ended resets it, and leaves the connection's other streams alone
        if (stream != null) {
            stream.close();
        }
    }

    /**
     * Adds the HTTP/2 handlers to the pipeline of a channel whose TLS handshake selected {@code h2}, and returns its
     * connection. The connection preface and the client settings are sent at once. Server push is disabled.
     *
     * @param route           the route the connection serves
     * @param channel         the channel, after its TLS handshake and host name verification
     * @param settings        the engine settings, which set the flow-control windows, the header list limit and the
     *                        local limit on concurrent streams
     * @param settingsTimeout how long to wait, in milliseconds, for the server's settings to allow a stream. The
     *                        connection is not ready before then, and fails with a
     *                        {@link java.util.concurrent.TimeoutException} after the wait.
     *
     * @return the connection
     */
    public static Http2Connection initialize(final Route route, final Channel channel, final EngineSettings settings,
            final long settingsTimeout) {
        final Http2Settings initial = Http2Settings.defaultSettings()
                .pushEnabled(false)
                .initialWindowSize(settings.http2StreamWindowSize())
                .maxHeaderListSize(settings.maxHeaderSize());
        // The pool frees a slot when an exchange ends, which can be before the codec closes the stream. Buffering
        // HEADERS over the server's limit, until the stream closes, keeps such a stream from being refused.
        final Http2FrameCodec codec = Http2FrameCodecBuilder.forClient()
                .initialSettings(initial)
                .encoderEnforceMaxConcurrentStreams(true)
                .build();
        final Http2Connection connection = new Http2Connection(route, channel, codec,
                settings.http2MaxConcurrentStreams());
        // The session handler sees GOAWAY before the multiplex handler fails the streams it did not process, so a
        // stream sent again does not pick this connection
        channel.pipeline().addLast(codec, connection.new SessionHandler(),
                new Http2MultiplexHandler(RefuseInboundStreams.INSTANCE));
        // A stream window above the protocol default makes the codec grow the connection window on its own, by
        // Http2FrameCodec.tryExpandConnectionFlowControlWindow's doubled delta, so send only what that leaves
        final int streamDelta = settings.http2StreamWindowSize() - Http2CodecUtil.DEFAULT_WINDOW_SIZE;
        final long codecIncrement = streamDelta > 0 ? Math.max(streamDelta << 1, streamDelta) : 0;
        final long connectionWindowIncrement = settings.http2ConnectionWindowSize()
                - Http2CodecUtil.DEFAULT_WINDOW_SIZE - codecIncrement;
        if (connectionWindowIncrement > 0) {
            // A window update without a stream applies to the connection
            channel.writeAndFlush(new DefaultHttp2WindowUpdateFrame((int) connectionWindowIncrement));
        }
        // A server that selects h2 and never sends usable settings would otherwise keep the route's acquires waiting
        final ScheduledFuture<?> timer = channel.eventLoop().schedule(() -> connection.settingsReceived
                .tryFailure(Messages.MESSAGES.http2SettingsTimeout(settingsTimeout)), settingsTimeout,
                TimeUnit.MILLISECONDS);
        connection.settingsReceived.addListener(ignored -> timer.cancel(false));
        return connection;
    }

    /**
     * Tracks the connection-level frames from the server.
     */
    private final class SessionHandler extends ChannelInboundHandlerAdapter {

        @Override
        public void channelRead(final ChannelHandlerContext ctx, final Object msg) {
            if (msg instanceof Http2SettingsFrame) {
                // Applied to the codec before it is passed on, so capacity() sees the server's limit. A limit of 0
                // allows no streams, so the connection is not ready until a later SETTINGS frame raises it.
                // The first SETTINGS that allows a stream makes the connection ready. A later one can change its
                // capacity, so acquires that wait for room are served again.
                if (capacity() > 0 && !settingsReceived.trySuccess(null)) {
                    changed();
                }
                ReferenceCountUtil.release(msg);
                return;
            }
            if (msg instanceof Http2GoAwayFrame) {
                markNotReusable();
                // Its open streams finish, but it no longer counts against the limits, so a new connection can open
                changed();
                // The multiplex handler fails the streams above the last stream id, which releases their slots
                ctx.fireChannelRead(msg);
                if (activeCount() == 0) {
                    ctx.close();
                }
                return;
            }
            ctx.fireChannelRead(msg);
        }

        @Override
        public void channelInactive(final ChannelHandlerContext ctx) {
            settingsReceived.tryFailure(Messages.MESSAGES.connectionClosedBeforeResponse());
            ctx.fireChannelInactive();
        }

        @Override
        public void exceptionCaught(final ChannelHandlerContext ctx, final Throwable cause) {
            if (cause instanceof Http2FrameStreamException) {
                // The multiplex handler passes it to the stream it belongs to
                ctx.fireExceptionCaught(cause);
                return;
            }
            settingsReceived.tryFailure(cause);
            ctx.close();
        }
    }

    /**
     * Closes streams the server opens. With push disabled the server must not open any.
     */
    @ChannelHandler.Sharable
    private static final class RefuseInboundStreams extends ChannelInboundHandlerAdapter {
        private static final RefuseInboundStreams INSTANCE = new RefuseInboundStreams();

        @Override
        public void handlerAdded(final ChannelHandlerContext ctx) {
            ctx.close();
        }
    }
}
