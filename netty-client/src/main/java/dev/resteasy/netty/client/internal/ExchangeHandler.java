/*
 * Copyright The RESTEasy Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.resteasy.netty.client.internal;

import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.handler.codec.http.HttpContent;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http2.Http2Error;
import io.netty.handler.codec.http2.Http2GoAwayFrame;
import io.netty.handler.codec.http2.Http2ResetFrame;
import io.netty.util.ReferenceCountUtil;

import dev.resteasy.netty.client.i18n.Messages;

/**
 * Passes the decoded response of a connection to the exchange that is using the connection.
 * <p>
 * One handler is added to each connection's pipeline, after the HTTP codec. All methods run on the channel's event
 * loop.
 * </p>
 *
 * @author <a href="mailto:jperkins@ibm.com">James R. Perkins</a>
 */
public final class ExchangeHandler extends ChannelInboundHandlerAdapter {
    private Exchange exchange;

    /**
     * Passes each response part to the current exchange, then releases the message. A message that arrives while no
     * exchange uses the connection closes the connection.
     */
    @Override
    public void channelRead(final ChannelHandlerContext ctx, final Object msg) {
        try {
            final Exchange current = exchange;
            if (current == null) {
                ctx.close();
                return;
            }
            if (msg instanceof HttpResponse response) {
                current.onResponse(response);
            }
            if (msg instanceof HttpContent content) {
                current.onContent(content);
            }
        } finally {
            ReferenceCountUtil.release(msg);
        }
    }

    /**
     * Fails the current exchange when the server resets its HTTP/2 stream, or sends {@code GOAWAY} without
     * processing it. A {@code GOAWAY} or a {@code REFUSED_STREAM} reset marks the exchange as not processed, so it can
     * be sent again. A {@code NO_ERROR} reset after the response head stops the request but keeps the response. Other
     * events are passed on.
     */
    @Override
    public void userEventTriggered(final ChannelHandlerContext ctx, final Object evt) {
        if (evt instanceof Http2ResetFrame reset) {
            final Exchange current = exchange;
            if (current != null) {
                if (reset.errorCode() == Http2Error.REFUSED_STREAM.code()) {
                    // RFC 9113 section 8.7: the server did not process a refused stream, so it can be sent again
                    current.notProcessed(Messages.MESSAGES.streamReset(reset.errorCode()));
                } else if (reset.errorCode() == Http2Error.NO_ERROR.code()) {
                    // RFC 9113 section 8.1: after a response, asks the client to stop sending the request
                    current.resetWithoutError(Messages.MESSAGES.streamReset(reset.errorCode()));
                } else {
                    current.fail(Messages.MESSAGES.streamReset(reset.errorCode()));
                }
            }
            return;
        }
        if (evt instanceof Http2GoAwayFrame goAway) {
            try {
                final Exchange current = exchange;
                if (current != null) {
                    current.notProcessed(Messages.MESSAGES.streamNotProcessed());
                }
            } finally {
                goAway.release();
            }
            return;
        }
        ctx.fireUserEventTriggered(evt);
    }

    @Override
    public void channelInactive(final ChannelHandlerContext ctx) {
        final Exchange current = exchange;
        if (current != null) {
            current.connectionLost(Messages.MESSAGES.connectionClosedBeforeResponse());
        }
        ctx.fireChannelInactive();
    }

    @Override
    public void exceptionCaught(final ChannelHandlerContext ctx, final Throwable cause) {
        final Exchange current = exchange;
        if (current != null) {
            current.connectionLost(cause);
        }
        ctx.close();
    }

    void begin(final Exchange exchange) {
        this.exchange = exchange;
    }

    void end(final Exchange exchange) {
        if (this.exchange == exchange) {
            this.exchange = null;
        }
    }
}
