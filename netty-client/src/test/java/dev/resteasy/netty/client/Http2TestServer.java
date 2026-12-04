/*
 * Copyright The RESTEasy Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.resteasy.netty.client;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLParameters;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http2.DefaultHttp2DataFrame;
import io.netty.handler.codec.http2.DefaultHttp2Headers;
import io.netty.handler.codec.http2.DefaultHttp2HeadersFrame;
import io.netty.handler.codec.http2.DefaultHttp2ResetFrame;
import io.netty.handler.codec.http2.DefaultHttp2SettingsFrame;
import io.netty.handler.codec.http2.Http2DataFrame;
import io.netty.handler.codec.http2.Http2Error;
import io.netty.handler.codec.http2.Http2FrameCodec;
import io.netty.handler.codec.http2.Http2FrameCodecBuilder;
import io.netty.handler.codec.http2.Http2HeadersFrame;
import io.netty.handler.codec.http2.Http2MultiplexHandler;
import io.netty.handler.codec.http2.Http2Settings;
import io.netty.handler.codec.http2.Http2StreamChannel;
import io.netty.handler.codec.http2.Http2StreamFrame;
import io.netty.handler.ssl.SslHandler;
import io.netty.util.ReferenceCountUtil;

/**
 * An HTTP/2 server over TLS that lets a test send {@code GOAWAY} and {@code RST_STREAM} when it chooses. The Undertow
 * server of the other HTTP/2 tests offers no control over either frame.
 * <p>
 * Each request, once the client ended its stream, is passed to the handler as a {@link Request}, which the handler
 * answers, resets or holds. A request with {@code Expect: 100-continue} is passed on as soon as its headers arrive, so
 * the handler can send {@code 100 Continue} or a final status before the body. The server selects only {@code h2} through ALPN.
 * </p>
 *
 * @author <a href="mailto:jperkins@ibm.com">James R. Perkins</a>
 */
final class Http2TestServer implements AutoCloseable {
    private final EventLoopGroup group;
    private final Channel serverChannel;
    private final AtomicInteger connections = new AtomicInteger();
    private final List<String> requests = new CopyOnWriteArrayList<>();

    /**
     * Starts the server on a free port of {@code 127.0.0.1}, with Netty's default settings.
     *
     * @param sslContext the server's SSL context
     * @param handler    called on the event loop with each request
     */
    Http2TestServer(final SSLContext sslContext, final Consumer<Request> handler) throws InterruptedException {
        this(sslContext, Http2Settings.defaultSettings(), handler);
    }

    /**
     * Starts the server on a free port of {@code 127.0.0.1}.
     *
     * @param sslContext the server's SSL context
     * @param settings   the settings the server sends, or {@code null} to select {@code h2} and then send nothing
     * @param handler    called on the event loop with each request
     */
    Http2TestServer(final SSLContext sslContext, final Http2Settings settings, final Consumer<Request> handler)
            throws InterruptedException {
        group = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
        serverChannel = new ServerBootstrap()
                .group(group)
                .channel(NioServerSocketChannel.class)
                .childHandler(new ChannelInitializer<>() {
                    @Override
                    protected void initChannel(final Channel channel) {
                        final int connection = connections.incrementAndGet();
                        final SSLEngine engine = sslContext.createSSLEngine();
                        engine.setUseClientMode(false);
                        final SSLParameters parameters = engine.getSSLParameters();
                        parameters.setApplicationProtocols(new String[] { "h2" });
                        engine.setSSLParameters(parameters);
                        if (settings == null) {
                            channel.pipeline().addLast(new SslHandler(engine), new DiscardHandler());
                            return;
                        }
                        final Http2FrameCodec codec = Http2FrameCodecBuilder.forServer().initialSettings(settings)
                                .build();
                        channel.pipeline().addLast(new SslHandler(engine), codec,
                                new Http2MultiplexHandler(new ChannelInitializer<Http2StreamChannel>() {
                                    @Override
                                    protected void initChannel(final Http2StreamChannel stream) {
                                        stream.pipeline().addLast(new StreamHandler(connection, codec, handler));
                                    }
                                }));
                    }
                })
                .bind("127.0.0.1", 0)
                .sync()
                .channel();
    }

    @Override
    public void close() {
        serverChannel.close().awaitUninterruptibly();
        group.shutdownGracefully(0, 2, TimeUnit.SECONDS).awaitUninterruptibly();
    }

    /**
     * Returns the URI of a path on this server.
     *
     * @param path the path, starting with {@code /}
     *
     * @return the {@code https} URI
     */
    String uri(final String path) {
        return "https://127.0.0.1:" + ((InetSocketAddress) serverChannel.localAddress()).getPort() + path;
    }

    /**
     * Returns the number of connections the server accepted.
     *
     * @return the connection count
     */
    int acceptedConnections() {
        return connections.get();
    }

    /**
     * Returns the requests in the order they arrived, each as {@code <connection>:<path>}, with connections numbered
     * from 1.
     *
     * @return the requests
     */
    List<String> requests() {
        return List.copyOf(requests);
    }

    /**
     * A request on one stream.
     */
    final class Request {
        private final int connection;
        private final String path;
        private final Http2StreamChannel stream;
        private final Http2FrameCodec codec;
        private final ByteArrayOutputStream received = new ByteArrayOutputStream();
        private final AtomicInteger receivedBytes = new AtomicInteger();
        private final CompletableFuture<String> body = new CompletableFuture<>();

        private Request(final int connection, final String path, final Http2StreamChannel stream,
                final Http2FrameCodec codec) {
            this.connection = connection;
            this.path = path;
            this.stream = stream;
            this.codec = codec;
        }

        int connection() {
            return connection;
        }

        String path() {
            return path;
        }

        int streamId() {
            return stream.stream().id();
        }

        /**
         * Returns the number of request body bytes received so far.
         *
         * @return the byte count
         */
        int receivedBytes() {
            return receivedBytes.get();
        }

        /**
         * Returns the request body, which completes when the stream ends.
         *
         * @return the body as UTF-8 text
         */
        CompletableFuture<String> body() {
            return body;
        }

        /**
         * Sends a {@code 100 Continue} head. Can be called from any thread.
         */
        void sendContinue() {
            stream.writeAndFlush(new DefaultHttp2HeadersFrame(new DefaultHttp2Headers().status("100")));
        }

        /**
         * Answers with the status and no body. Can be called from any thread.
         *
         * @param status the status code
         */
        void respondWithStatus(final int status) {
            stream.writeAndFlush(new DefaultHttp2HeadersFrame(new DefaultHttp2Headers()
                    .status(Integer.toString(status))
                    .setInt("content-length", 0), true));
        }

        /**
         * Answers with {@code 200} and the body as plain text. Can be called from any thread.
         *
         * @param body the response body
         *
         * @return the future of the last write
         */
        ChannelFuture respond(final String body) {
            final byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            stream.write(new DefaultHttp2HeadersFrame(new DefaultHttp2Headers()
                    .status("200")
                    .set("content-type", "text/plain")
                    .setInt("content-length", bytes.length)));
            return stream.writeAndFlush(new DefaultHttp2DataFrame(Unpooled.wrappedBuffer(bytes), true));
        }

        /**
         * Answers with {@code 200} and the body as plain text, without a {@code content-length}. Can be called from
         * any thread.
         *
         * @param body the response body
         *
         * @return the future of the last write
         */
        ChannelFuture respondWithoutLength(final String body) {
            stream.write(new DefaultHttp2HeadersFrame(new DefaultHttp2Headers()
                    .status("200")
                    .set("content-type", "text/plain")));
            return stream.writeAndFlush(new DefaultHttp2DataFrame(
                    Unpooled.wrappedBuffer(body.getBytes(StandardCharsets.UTF_8)), true));
        }

        /**
         * Sends a {@code 200} head without ending the stream, so the client waits for the body. Can be called from
         * any thread.
         *
         * @return the future of the write
         */
        ChannelFuture sendHead() {
            return stream.writeAndFlush(new DefaultHttp2HeadersFrame(new DefaultHttp2Headers()
                    .status("200")
                    .set("content-type", "text/plain")));
        }

        /**
         * Closes this request's connection without {@code GOAWAY}.
         */
        void closeConnection() {
            stream.parent().close();
        }

        /**
         * Resets the stream.
         *
         * @param error the error code of the {@code RST_STREAM} frame
         *
         * @return the future of the write
         */
        ChannelFuture reset(final Http2Error error) {
            return stream.writeAndFlush(new DefaultHttp2ResetFrame(error));
        }

        /**
         * Sends {@code GOAWAY} on this request's connection. The server closes its streams above the last stream id
         * without answering them. Must be called on the event loop.
         *
         * @param lastStreamId the highest stream id the server processes
         */
        void goAway(final int lastStreamId) {
            final Channel parent = stream.parent();
            final ChannelHandlerContext ctx = parent.pipeline().context(codec);
            codec.goAway(ctx, lastStreamId, Http2Error.NO_ERROR.code(), Unpooled.EMPTY_BUFFER, ctx.newPromise());
            ctx.flush();
        }

        /**
         * Sends a {@code SETTINGS} frame on this request's connection. Can be called from any thread.
         *
         * @param settings the settings to send
         *
         * @return the future of the write
         */
        ChannelFuture settings(final Http2Settings settings) {
            return stream.parent().writeAndFlush(new DefaultHttp2SettingsFrame(settings));
        }
    }

    /**
     * Reads and drops everything, for a server that selects {@code h2} and never sends its settings.
     */
    private static final class DiscardHandler extends ChannelInboundHandlerAdapter {
        @Override
        public void channelRead(final ChannelHandlerContext ctx, final Object msg) {
            ReferenceCountUtil.release(msg);
        }
    }

    private final class StreamHandler extends SimpleChannelInboundHandler<Http2StreamFrame> {
        private final int connection;
        private final Http2FrameCodec codec;
        private final Consumer<Request> handler;
        private Request request;
        private boolean dispatched;

        private StreamHandler(final int connection, final Http2FrameCodec codec, final Consumer<Request> handler) {
            this.connection = connection;
            this.codec = codec;
            this.handler = handler;
        }

        @Override
        protected void channelRead0(final ChannelHandlerContext ctx, final Http2StreamFrame frame) {
            if (frame instanceof Http2HeadersFrame headers) {
                request = new Request(connection, headers.headers().path().toString(),
                        (Http2StreamChannel) ctx.channel(), codec);
                final CharSequence expect = headers.headers().get("expect");
                // A request that waits for 100 Continue is handled before its body arrives
                if (expect != null && "100-continue".contentEquals(expect.toString().toLowerCase(Locale.ROOT))) {
                    dispatch();
                }
                if (headers.isEndStream()) {
                    ended();
                }
            } else if (frame instanceof Http2DataFrame data) {
                request.receivedBytes.addAndGet(data.content().readableBytes());
                try {
                    data.content().readBytes(request.received, data.content().readableBytes());
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
                if (data.isEndStream()) {
                    ended();
                }
            }
        }

        private void ended() {
            request.body.complete(request.received.toString(StandardCharsets.UTF_8));
            dispatch();
        }

        private void dispatch() {
            if (!dispatched) {
                dispatched = true;
                requests.add(connection + ":" + request.path());
                handler.accept(request);
            }
        }
    }
}
