/*
 * Copyright The RESTEasy Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.resteasy.netty.client.internal;

import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelPipeline;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpClientCodec;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpObject;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.concurrent.Future;
import io.netty.util.concurrent.Promise;
import io.netty.util.concurrent.PromiseNotifier;
import io.netty.util.concurrent.ScheduledFuture;

import dev.resteasy.netty.client.i18n.Messages;

/**
 * Opens a {@code CONNECT} tunnel through a proxy once the connection is active. It follows an
 * {@link HttpClientCodec}. When the proxy answers with 2xx, it removes the codec and itself, and adds the handlers
 * that use the tunnel.
 *
 * @author <a href="mailto:jperkins@ibm.com">James R. Perkins</a>
 */
final class TunnelHandler extends ChannelInboundHandlerAdapter {
    private final Route route;
    private final long timeoutMillis;
    private final Consumer<ChannelPipeline> afterTunnel;
    private Promise<Void> ready;
    private ScheduledFuture<?> timer;
    private boolean connectSent;
    private boolean accepted;

    /**
     * Creates the handler.
     *
     * @param route         the route of the connection, with the proxy and the target
     * @param timeoutMillis how long to wait for the proxy's answer
     * @param afterTunnel   adds the handlers that use the tunnel, such as TLS with the target. A
     *                      {@link TlsHandshakeHandler} it adds is part of {@link #ready()}.
     */
    TunnelHandler(final Route route, final long timeoutMillis, final Consumer<ChannelPipeline> afterTunnel) {
        this.route = route;
        this.timeoutMillis = timeoutMillis;
        this.afterTunnel = afterTunnel;
    }

    @Override
    public void handlerAdded(final ChannelHandlerContext ctx) {
        ready = ctx.executor().newPromise();
        if (ctx.channel().isActive()) {
            sendConnect(ctx);
        }
    }

    @Override
    public void channelActive(final ChannelHandlerContext ctx) throws Exception {
        sendConnect(ctx);
        super.channelActive(ctx);
    }

    @Override
    public void channelRead(final ChannelHandlerContext ctx, final Object msg) {
        try {
            // After the tunnel opened, only the codec's last messages arrive here, before this handler leaves
            if (accepted) {
                return;
            }
            if (msg instanceof HttpObject object && object.decoderResult().isFailure()) {
                fail(ctx, object.decoderResult().cause());
                return;
            }
            if (msg instanceof HttpResponse response) {
                final int status = response.status().code();
                if (status < 200 || status > 299) {
                    fail(ctx, Messages.MESSAGES.proxyRejectedTunnel(route.proxy().toString(), status,
                            response.status().reasonPhrase()));
                    return;
                }
                // The tunnel opens right after a 2xx head, whatever the head says about content
                accepted = true;
                tunnelOpened(ctx);
            }
        } finally {
            ReferenceCountUtil.release(msg);
        }
    }

    @Override
    public void channelInactive(final ChannelHandlerContext ctx) throws Exception {
        cancelTimer();
        ready.tryFailure(Messages.MESSAGES.connectionClosedBeforeResponse());
        super.channelInactive(ctx);
    }

    @Override
    public void exceptionCaught(final ChannelHandlerContext ctx, final Throwable cause) {
        fail(ctx, cause);
    }

    /**
     * Returns the future that completes when the tunnel can be used for requests.
     *
     * @return a future that succeeds after the proxy accepts the tunnel and any TLS handshake with the target
     *         completes, or fails with the cause
     */
    Future<Void> ready() {
        return ready;
    }

    private void sendConnect(final ChannelHandlerContext ctx) {
        if (connectSent) {
            return;
        }
        connectSent = true;
        final String authority = ProxySupport.authority(route);
        final FullHttpRequest connect = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.CONNECT,
                authority);
        connect.headers().set(HttpHeaderNames.HOST, authority);
        if (route.proxyAuthorization() != null) {
            connect.headers().set(HttpHeaderNames.PROXY_AUTHORIZATION, route.proxyAuthorization());
        }
        ctx.writeAndFlush(connect).addListener((ChannelFuture written) -> {
            if (!written.isSuccess()) {
                fail(ctx, written.cause());
            } else if (!ready.isDone()) {
                // Started once CONNECT is written, so TLS with an https proxy is limited by its handshake timeout
                timer = ctx.executor().schedule(() -> fail(ctx,
                        Messages.MESSAGES.proxyTunnelTimeout(route.proxy().toString(), timeoutMillis)),
                        timeoutMillis, TimeUnit.MILLISECONDS);
            }
        });
    }

    private void tunnelOpened(final ChannelHandlerContext ctx) {
        cancelTimer();
        // From here on the bytes belong to the target, so the codec stops decoding now
        ctx.pipeline().remove(HttpClientCodec.class);
        // A task, so the messages the codec decoded with the head reach this handler before it leaves
        try {
            ctx.executor().execute(() -> useTunnel(ctx));
        } catch (RejectedExecutionException e) {
            fail(ctx, e);
        }
    }

    private void useTunnel(final ChannelHandlerContext ctx) {
        if (ready.isDone()) {
            // The connection closed or timed out before this task ran
            return;
        }
        final ChannelPipeline pipeline = ctx.pipeline();
        pipeline.remove(this);
        try {
            afterTunnel.accept(pipeline);
        } catch (Throwable t) {
            ready.tryFailure(t);
            ctx.channel().close();
            return;
        }
        final TlsHandshakeHandler tls = pipeline.get(TlsHandshakeHandler.class);
        if (tls == null) {
            ready.trySuccess(null);
        } else {
            PromiseNotifier.cascade(tls.ready(), ready);
        }
    }

    private void fail(final ChannelHandlerContext ctx, final Throwable cause) {
        cancelTimer();
        if (ready.tryFailure(cause)) {
            ctx.channel().close();
        }
    }

    private void cancelTimer() {
        if (timer != null) {
            timer.cancel(false);
        }
    }
}
