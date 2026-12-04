/*
 * Copyright The RESTEasy Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.resteasy.netty.client.internal;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.RejectedExecutionException;

import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.SSLSession;

import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.handler.ssl.SslHandler;
import io.netty.handler.ssl.SslHandshakeCompletionEvent;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.concurrent.Future;
import io.netty.util.concurrent.Promise;

import dev.resteasy.netty.client.i18n.Messages;

/**
 * Completes {@link #ready()} once the TLS handshake succeeded and the host name verifier, if any, accepted the host.
 * The connection is not used for requests before then, so no request byte reaches a host the verifier rejects.
 * <p>
 * A failed handshake or a rejected host fails {@link #ready()} and closes the connection.
 * </p>
 * <p>
 * Messages read before {@link #ready()} completes, such as the server's HTTP/2 settings, are held and passed on
 * after its listeners ran, so they reach the protocol handlers those listeners add.
 * </p>
 *
 * @author <a href="mailto:jperkins@ibm.com">James R. Perkins</a>
 */
final class TlsHandshakeHandler extends ChannelInboundHandlerAdapter {
    private final SslHandler sslHandler;
    private final String host;
    // Null when the JDK's HTTPS endpoint identification checks the host
    private final HostnameVerifier verifier;
    private Promise<Void> ready;
    // Null once the held messages were passed on
    private List<Object> held = new ArrayList<>();

    TlsHandshakeHandler(final SslHandler sslHandler, final String host, final HostnameVerifier verifier) {
        this.sslHandler = sslHandler;
        this.host = host;
        this.verifier = verifier;
    }

    @Override
    public void handlerAdded(final ChannelHandlerContext ctx) {
        ready = ctx.executor().newPromise();
        // A task, so it runs after all listeners of ready
        ready.addListener(ignored -> {
            try {
                ctx.executor().execute(() -> passOn(ctx));
            } catch (RejectedExecutionException e) {
                releaseHeld();
            }
        });
    }

    @Override
    public void handlerRemoved(final ChannelHandlerContext ctx) {
        releaseHeld();
    }

    @Override
    public void channelRead(final ChannelHandlerContext ctx, final Object msg) {
        if (held != null) {
            held.add(msg);
            return;
        }
        ctx.fireChannelRead(msg);
    }

    @Override
    public void channelReadComplete(final ChannelHandlerContext ctx) {
        if (held == null) {
            ctx.fireChannelReadComplete();
        }
    }

    @Override
    public void userEventTriggered(final ChannelHandlerContext ctx, final Object event) throws Exception {
        if (event instanceof SslHandshakeCompletionEvent completion) {
            if (!completion.isSuccess()) {
                ready.tryFailure(completion.cause());
            } else if (verifier == null) {
                ready.trySuccess(null);
            } else {
                verify(ctx);
            }
        }
        super.userEventTriggered(ctx, event);
    }

    @Override
    public void exceptionCaught(final ChannelHandlerContext ctx, final Throwable cause) {
        if (ready.isSuccess()) {
            ctx.fireExceptionCaught(cause);
            return;
        }
        // Until the connection is ready, a failure is reported through ready, and nothing after this handler expects it
        ready.tryFailure(cause);
        ctx.close();
    }

    @Override
    public void channelInactive(final ChannelHandlerContext ctx) throws Exception {
        // Closed before the handshake completed
        ready.tryFailure(Messages.MESSAGES.connectionClosedBeforeResponse());
        super.channelInactive(ctx);
    }

    /**
     * Returns the future that completes when the connection can be used for requests.
     *
     * @return a future that succeeds after the handshake and the host name verification, or fails with the cause of
     *         the failed handshake or an {@link javax.net.ssl.SSLPeerUnverifiedException} for a rejected host
     */
    Future<Void> ready() {
        return ready;
    }

    private void passOn(final ChannelHandlerContext ctx) {
        if (!ready.isSuccess()) {
            releaseHeld();
            return;
        }
        final List<Object> messages = held;
        held = null;
        if (messages != null && !messages.isEmpty()) {
            messages.forEach(ctx::fireChannelRead);
            ctx.fireChannelReadComplete();
        }
    }

    private void releaseHeld() {
        final List<Object> messages = held;
        held = null;
        if (messages != null) {
            messages.forEach(ReferenceCountUtil::release);
        }
    }

    private void verify(final ChannelHandlerContext ctx) {
        final SSLSession session = sslHandler.engine().getSession();
        final boolean accepted;
        try {
            accepted = verifier.verify(host, session);
        } catch (Throwable t) {
            ready.tryFailure(Messages.MESSAGES.hostnameVerifierFailed(t, host));
            ctx.close();
            return;
        }
        if (accepted) {
            ready.trySuccess(null);
        } else {
            ready.tryFailure(Messages.MESSAGES.hostnameRejected(host));
            ctx.close();
        }
    }
}
