/*
 * Copyright The RESTEasy Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.resteasy.netty.client.internal;

import io.netty.channel.Channel;
import io.netty.handler.codec.http.HttpClientCodec;
import io.netty.handler.codec.http.HttpObjectDecoder;
import io.netty.handler.stream.ChunkedWriteHandler;
import io.netty.util.concurrent.Future;

/**
 * An HTTP/1.1 connection, which carries one exchange at a time on its own channel.
 *
 * @author <a href="mailto:jperkins@ibm.com">James R. Perkins</a>
 */
public final class Http1Connection extends PooledConnection {

    Http1Connection(final Route route, final Channel channel) {
        super(route, channel);
    }

    /**
     * Returns 1.
     *
     * @return 1
     */
    @Override
    int capacity() {
        return 1;
    }

    @Override
    Future<Channel> newStream() {
        return channel().eventLoop().newSucceededFuture(channel());
    }

    @Override
    void endStream(final Channel stream, final boolean complete) {
        // The next exchange would read the rest of this one
        if (!complete) {
            markNotReusable();
        }
    }

    /**
     * Adds the HTTP/1.1 handlers to the pipeline of a connected channel and returns its connection. A response whose
     * status line or header block is larger than the settings allow fails its exchange, and the connection is closed.
     *
     * @param route    the route the connection serves
     * @param channel  the connected channel, after its TLS handshake if it uses TLS
     * @param settings the engine settings, which set the line and header size limits
     *
     * @return the connection
     */
    public static Http1Connection initialize(final Route route, final Channel channel, final EngineSettings settings) {
        channel.pipeline().addLast(
                new HttpClientCodec(settings.maxInitialLineLength(), settings.maxHeaderSize(),
                        HttpObjectDecoder.DEFAULT_MAX_CHUNK_SIZE),
                new ChunkedWriteHandler(), new ExchangeHandler());
        return new Http1Connection(route, channel);
    }
}
