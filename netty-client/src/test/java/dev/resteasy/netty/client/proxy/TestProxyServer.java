/*
 * Copyright The RESTEasy Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.resteasy.netty.client.proxy;

import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;

import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpClientCodec;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.ssl.SslHandler;

/**
 * An HTTP proxy for tests. It forwards absolute-form requests to their target, one target connection per request, and
 * tunnels {@code CONNECT}. It can listen with TLS, and its {@link ConnectMode} sets how it answers {@code CONNECT}. It
 * records the request line and headers of each request it receives from a client.
 *
 * @author <a href="mailto:jperkins@ibm.com">James R. Perkins</a>
 */
public final class TestProxyServer implements AutoCloseable {
    private final EventLoopGroup group = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
    private final List<Received> received = new CopyOnWriteArrayList<>();
    private final ConnectMode connectMode;
    private final Channel serverChannel;

    /**
     * Starts the proxy on a free port of {@code 127.0.0.1}.
     *
     * @param sslContext  the context to listen with TLS, or {@code null} to listen in cleartext
     * @param connectMode how the proxy answers {@code CONNECT}
     */
    public TestProxyServer(final SSLContext sslContext, final ConnectMode connectMode) throws InterruptedException {
        this.connectMode = connectMode;
        this.serverChannel = new ServerBootstrap().group(group).channel(NioServerSocketChannel.class)
                .childHandler(new ChannelInitializer<>() {
                    @Override
                    protected void initChannel(final Channel channel) {
                        if (sslContext != null) {
                            final SSLEngine engine = sslContext.createSSLEngine();
                            engine.setUseClientMode(false);
                            channel.pipeline().addLast(new SslHandler(engine));
                        }
                        channel.pipeline().addLast(new HttpServerCodec(), new HttpObjectAggregator(1 << 20),
                                new ProxyHandler());
                    }
                })
                .bind("127.0.0.1", 0).sync().channel();
    }

    @Override
    public void close() {
        serverChannel.close().awaitUninterruptibly();
        group.shutdownGracefully(0, 2, TimeUnit.SECONDS).awaitUninterruptibly();
    }

    /**
     * Returns the port the proxy listens on.
     *
     * @return the port
     */
    public int port() {
        return ((InetSocketAddress) serverChannel.localAddress()).getPort();
    }

    /**
     * Returns the requests received from clients, in the order they arrived.
     *
     * @return the requests
     */
    public List<Received> received() {
        return List.copyOf(received);
    }

    /**
     * How the proxy answers {@code CONNECT}.
     */
    public enum ConnectMode {
        /**
         * Opens the tunnel and answers {@code 200}.
         */
        TUNNEL,
        /**
         * Opens the tunnel and answers {@code 202} without {@code Content-Length}.
         */
        TUNNEL_WITH_202,
        /**
         * Answers {@code 407}.
         */
        REJECT,
        /**
         * Does not answer.
         */
        IGNORE,
        /**
         * Closes the connection without an answer.
         */
        CLOSE,
        /**
         * Answers with a status line that is not valid.
         */
        MALFORMED
    }

    /**
     * A request the proxy received from a client.
     *
     * @param requestLine the request line, such as {@code CONNECT localhost:8443 HTTP/1.1}
     * @param headers     the request headers
     */
    public record Received(String requestLine, HttpHeaders headers) {
    }

    private final class ProxyHandler extends SimpleChannelInboundHandler<FullHttpRequest> {
        @Override
        protected void channelRead0(final ChannelHandlerContext ctx, final FullHttpRequest request) {
            received.add(new Received(request.method() + " " + request.uri() + " " + request.protocolVersion(),
                    request.headers().copy()));
            if (HttpMethod.CONNECT.equals(request.method())) {
                connect(ctx, request.uri());
            } else {
                forward(ctx, request.retain());
            }
        }

        private void connect(final ChannelHandlerContext ctx, final String authority) {
            switch (connectMode) {
                case REJECT -> {
                    final FullHttpResponse response = response(HttpResponseStatus.PROXY_AUTHENTICATION_REQUIRED);
                    response.headers().set(HttpHeaderNames.PROXY_AUTHENTICATE, "Basic realm=\"test\"");
                    ctx.writeAndFlush(response);
                    return;
                }
                case IGNORE -> {
                    return;
                }
                case CLOSE -> {
                    ctx.close();
                    return;
                }
                case MALFORMED -> {
                    // Written below the codec, which encodes only HTTP messages
                    ctx.pipeline().context(HttpServerCodec.class)
                            .writeAndFlush(Unpooled.copiedBuffer("HTTP/1.1 2x0 Odd\r\n\r\n", StandardCharsets.US_ASCII));
                    return;
                }
                default -> {
                }
            }
            final URI target = URI.create("tcp://" + authority);
            final Channel client = ctx.channel();
            new Bootstrap().group(client.eventLoop()).channel(NioSocketChannel.class)
                    .handler(new Relay(client))
                    .connect(target.getHost(), target.getPort())
                    .addListener((ChannelFutureListener) connected -> {
                        if (!connected.isSuccess()) {
                            ctx.writeAndFlush(response(HttpResponseStatus.BAD_GATEWAY))
                                    .addListener(ChannelFutureListener.CLOSE);
                            return;
                        }
                        final FullHttpResponse accepted = response(connectMode == ConnectMode.TUNNEL_WITH_202
                                ? HttpResponseStatus.ACCEPTED
                                : HttpResponseStatus.OK);
                        if (connectMode == ConnectMode.TUNNEL_WITH_202) {
                            // Without a length, a client that waits for the end of the content waits forever
                            accepted.headers().remove(HttpHeaderNames.CONTENT_LENGTH);
                        }
                        ctx.writeAndFlush(accepted).addListener(written -> {
                            // From here on the bytes are passed through unchanged
                            ctx.pipeline().remove(HttpObjectAggregator.class);
                            ctx.pipeline().replace(this, "relay", new Relay(connected.channel()));
                            ctx.pipeline().remove(HttpServerCodec.class);
                        });
                    });
        }

        private void forward(final ChannelHandlerContext ctx, final FullHttpRequest request) {
            final URI target = URI.create(request.uri());
            if (target.getHost() == null) {
                // A request to a proxy must name its target in absolute-form
                request.release();
                ctx.writeAndFlush(response(HttpResponseStatus.BAD_REQUEST));
                return;
            }
            final int port = target.getPort() < 0 ? 80 : target.getPort();
            request.setUri(target.getRawQuery() == null ? target.getRawPath()
                    : target.getRawPath() + "?" + target.getRawQuery());
            request.headers().remove(HttpHeaderNames.PROXY_AUTHORIZATION).remove("Proxy-Connection");
            new Bootstrap().group(ctx.channel().eventLoop()).channel(NioSocketChannel.class)
                    .handler(new ChannelInitializer<>() {
                        @Override
                        protected void initChannel(final Channel channel) {
                            channel.pipeline().addLast(new HttpClientCodec(), new HttpObjectAggregator(1 << 20),
                                    new SimpleChannelInboundHandler<FullHttpResponse>() {
                                        @Override
                                        protected void channelRead0(final ChannelHandlerContext targetContext,
                                                final FullHttpResponse response) {
                                            ctx.writeAndFlush(response.retain());
                                            targetContext.close();
                                        }
                                    });
                        }
                    })
                    .connect(target.getHost(), port)
                    .addListener((ChannelFutureListener) connected -> {
                        if (connected.isSuccess()) {
                            connected.channel().writeAndFlush(request);
                        } else {
                            request.release();
                            ctx.writeAndFlush(response(HttpResponseStatus.BAD_GATEWAY));
                        }
                    });
        }

        private static FullHttpResponse response(final HttpResponseStatus status) {
            final FullHttpResponse response = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, status);
            response.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, 0);
            return response;
        }
    }

    /**
     * Writes everything it reads to the other channel, and closes the other channel when its own closes.
     */
    private static final class Relay extends ChannelInboundHandlerAdapter {
        private final Channel other;

        private Relay(final Channel other) {
            this.other = other;
        }

        @Override
        public void channelRead(final ChannelHandlerContext ctx, final Object msg) {
            other.writeAndFlush(msg);
        }

        @Override
        public void channelInactive(final ChannelHandlerContext ctx) {
            other.close();
        }
    }
}
