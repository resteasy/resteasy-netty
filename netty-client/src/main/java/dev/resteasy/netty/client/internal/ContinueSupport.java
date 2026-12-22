/*
 * Copyright The RESTEasy Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.resteasy.netty.client.internal;

import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.util.concurrent.ScheduledFuture;

/**
 * Sends a request that carries {@code Expect: 100-continue}: the head first, and the entity once the server answers
 * {@code 100 Continue} or the wait expires. If a final response arrives first, the entity is not sent.
 * <p>
 * All methods except the static ones must be called on the event loop of the channel.
 * </p>
 *
 * @author <a href="mailto:jperkins@ibm.com">James R. Perkins</a>
 */
final class ContinueSupport {
    private final Channel channel;
    private final RequestEncoder.EncodedRequest request;
    private final long timeoutMillis;
    private final ChannelFutureListener listener;
    private ScheduledFuture<?> timer;
    private boolean decided;

    /**
     * Creates the sender. It does nothing until {@link #start()}.
     *
     * @param channel       the channel to write to
     * @param request       a request with an entity and {@code Expect: 100-continue}
     * @param timeoutMillis the wait for {@code 100 Continue} before the entity is sent, in milliseconds
     * @param listener      notified when the entity is written, or when writing the head or the entity fails. It is
     *                      not notified if the entity is not sent.
     */
    ContinueSupport(final Channel channel, final RequestEncoder.EncodedRequest request, final long timeoutMillis,
            final ChannelFutureListener listener) {
        this.channel = channel;
        this.request = request;
        this.timeoutMillis = timeoutMillis;
        this.listener = listener;
    }

    /**
     * Writes the request head and starts the wait for {@code 100 Continue}.
     */
    void start() {
        channel.writeAndFlush(request.head()).addListener((ChannelFuture future) -> {
            if (!future.isSuccess()) {
                listener.operationComplete(future);
            }
        });
        timer = channel.eventLoop().schedule(this::proceed, timeoutMillis, TimeUnit.MILLISECONDS);
    }

    /**
     * Sends the entity, unless it was already sent or skipped. Called on {@code 100 Continue}.
     */
    void proceed() {
        if (decide()) {
            request.writeBody(channel).addListener(listener);
        }
    }

    /**
     * Gives up sending the entity, for a final response that arrived first or an exchange that ended.
     *
     * @return {@code true} if the entity was not sent, so the connection is left in the middle of a request
     */
    boolean skip() {
        return decide();
    }

    /**
     * Returns whether the request asks the server for {@code 100 Continue} before its entity.
     *
     * @param headers the request headers
     *
     * @return {@code true} if an {@code Expect} header is {@code 100-continue}, ignoring case and surrounding spaces
     */
    static boolean expectsContinue(final HttpHeaders headers) {
        for (String value : headers.getAll(HttpHeaderNames.EXPECT)) {
            if (isContinue(value)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Returns a copy of the headers without the {@code Expect: 100-continue} values. Other {@code Expect} values are
     * kept.
     *
     * @param headers the request headers
     *
     * @return the copy
     */
    static HttpHeaders withoutContinue(final HttpHeaders headers) {
        final HttpHeaders copy = headers.copy();
        final List<String> others = headers.getAll(HttpHeaderNames.EXPECT).stream()
                .filter(value -> !isContinue(value))
                .collect(Collectors.toList());
        copy.remove(HttpHeaderNames.EXPECT);
        if (!others.isEmpty()) {
            copy.add(HttpHeaderNames.EXPECT, others);
        }
        return copy;
    }

    private boolean decide() {
        if (decided) {
            return false;
        }
        decided = true;
        if (timer != null) {
            timer.cancel(false);
        }
        return true;
    }

    private static boolean isContinue(final String value) {
        return HttpHeaderValues.CONTINUE.contentEqualsIgnoreCase(value.strip());
    }
}
