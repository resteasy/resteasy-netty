/*
 * Copyright The RESTEasy Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.resteasy.netty.client.internal;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.ref.Cleaner;
import java.util.Arrays;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.jboss.resteasy.client.jaxrs.internal.ClientInvocation;
import org.jboss.resteasy.client.jaxrs.internal.ClientResponse;
import org.jboss.resteasy.spi.ResourceCleaner;
import org.jboss.resteasy.util.CaseInsensitiveMap;

import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http2.HttpConversionUtil;

/**
 * A client response whose entity is read from an {@link Exchange}.
 *
 * @author <a href="mailto:jperkins@ibm.com">James R. Perkins</a>
 */
public final class NettyClientResponse extends ClientResponse {
    private static final Set<String> HTTP2_EXTENSION_HEADERS = Arrays.stream(
            HttpConversionUtil.ExtensionHeaderNames.values())
            .map(name -> name.text().toString())
            .collect(Collectors.toUnmodifiableSet());
    private final Exchange exchange;
    private final Cleaner.Cleanable cleanable;
    private InputStream stream;

    /**
     * Creates a response from the response head.
     * <p>
     * Header names keep the case the server sent. Each header value is a separate entry.
     * </p>
     *
     * @param invocation the invocation the response is for
     * @param exchange   the exchange that received the response
     * @param head       the final response head
     */
    public NettyClientResponse(final ClientInvocation invocation, final Exchange exchange, final HttpResponse head) {
        super(invocation.getClientConfiguration(), invocation.getTracingLogger());
        this.exchange = exchange;
        this.stream = exchange.hasEntity() ? exchange.body() : null;
        // A response dropped without being closed or read to the end would otherwise hold its connection and buffers.
        // The action captures only the body: a reference to this response would keep it reachable.
        final ResponseBodyInputStream body = exchange.body();
        this.cleanable = ResourceCleaner.register(this, body::close);
        setProperties(invocation.getMutableProperties());
        final boolean http2 = exchange.http2();
        setStatus(head.status().code());
        setReasonPhrase(http2 ? http2ReasonPhrase(head.status()) : head.status().reasonPhrase());
        final CaseInsensitiveMap<String> headers = new CaseInsensitiveMap<>();
        final Iterator<Map.Entry<CharSequence, CharSequence>> iterator = head.headers().iteratorCharSequence();
        while (iterator.hasNext()) {
            final Map.Entry<CharSequence, CharSequence> header = iterator.next();
            final String name = header.getKey().toString();
            // The conversion from HTTP/2 frames adds headers the server did not send: extension headers, such as the
            // stream id, and Transfer-Encoding: chunked for a body without a Content-Length. HTTP/2 does not use
            // Transfer-Encoding (RFC 9113 section 8.2.2).
            if (http2 && (HTTP2_EXTENSION_HEADERS.contains(name)
                    || HttpHeaderNames.TRANSFER_ENCODING.contentEqualsIgnoreCase(name))) {
                continue;
            }
            headers.add(name, header.getValue().toString());
        }
        setHeaders(headers);
    }

    @Override
    public void releaseConnection() throws IOException {
        releaseConnection(false);
    }

    /**
     * Finishes the exchange. If the whole body has arrived, read or not, the connection is returned to the pool.
     * Otherwise the rest of an HTTP/1.1 body is discarded on the event loop, and the connection is closed if more than
     * the read high-water mark of it arrives. The connection of an unfinished {@code text/event-stream} body is closed
     * without discarding the rest. An HTTP/2 stream is reset.
     *
     * @param consumeInputStream {@code true} to read the rest of the body first, so the connection can be reused
     *
     * @throws IOException if reading the rest of the body fails
     */
    @Override
    public void releaseConnection(final boolean consumeInputStream) throws IOException {
        try {
            if (consumeInputStream && stream != null) {
                stream.transferTo(OutputStream.nullOutputStream());
            }
        } finally {
            try {
                if (stream != null && stream != exchange.body()) {
                    stream.close();
                }
            } finally {
                // Closes the body once, and removes the registration
                cleanable.clean();
            }
        }
    }

    @Override
    protected InputStream getInputStream() {
        return stream;
    }

    @Override
    protected void setInputStream(final InputStream is) {
        stream = is;
        resetEntity();
    }

    // HTTP/2 has no reason phrase, and for a code it does not define Netty makes one up, such as "Success (299)"
    private static String http2ReasonPhrase(final HttpResponseStatus status) {
        final String phrase = status.reasonPhrase();
        return phrase.endsWith(" (" + status.code() + ")") ? "" : phrase;
    }
}
