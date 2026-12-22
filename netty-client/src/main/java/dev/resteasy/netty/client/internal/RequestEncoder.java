/*
 * Copyright The RESTEasy Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.resteasy.netty.client.internal;

import java.io.IOException;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Set;

import jakarta.ws.rs.ProcessingException;

import org.jboss.resteasy.client.jaxrs.internal.ClientConfiguration;
import org.jboss.resteasy.client.jaxrs.internal.ClientInvocation;

import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelPromise;
import io.netty.handler.codec.http.DefaultHttpHeaders;
import io.netty.handler.codec.http.DefaultHttpRequest;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.LastHttpContent;

import dev.resteasy.netty.client.i18n.Messages;

/**
 * Converts a {@link ClientInvocation} into an HTTP/1.1 request.
 *
 * @author <a href="mailto:jperkins@ibm.com">James R. Perkins</a>
 */
public final class RequestEncoder {
    private static final Set<String> BODY_NOT_ALLOWED = Set.of("GET", "HEAD", "CONNECT");
    // Methods that define a meaning for content, so a request without one says its length is 0 (RFC 9110, 8.6)
    private static final Set<String> CONTENT_METHODS = Set.of("POST", "PUT", "PATCH");
    // Without a version, so servers are not told which release sends the request (RFC 9110, 10.1.5)
    private static final String DEFAULT_USER_AGENT = "RESTEasy-Netty-Client";

    private RequestEncoder() {
    }

    /**
     * Encodes the invocation, writing its entity into a {@link RequestEntity} buffer on the calling thread.
     * <p>
     * The request target is in origin-form. The headers are the invocation's headers in string form, with
     * {@code null} values skipped and leading and trailing spaces and tabs removed from each value, and {@code Host} is
     * added if the invocation does not set it. A caller-supplied {@code Content-Length} or {@code Transfer-Encoding} is
     * replaced. A request without an entity has neither, except that {@code POST}, {@code PUT} and {@code PATCH} have
     * {@code Content-Length: 0}. A request with an entity has {@code Transfer-Encoding: chunked} if the invocation is chunked,
     * and otherwise the
     * {@code Content-Length} of the written entity.
     * </p>
     * <p>
     * The caller must close the returned request to delete the entity's temp file.
     * </p>
     *
     * @param invocation the invocation to encode
     *
     * @return the encoded request
     *
     * @throws ProcessingException if the method is {@code GET}, {@code HEAD} or {@code CONNECT} and the invocation
     *                             has an entity, or if writing the entity fails
     */
    public static EncodedRequest encode(final ClientInvocation invocation) {
        final String method = invocation.getMethod();
        final URI uri = invocation.getUri();
        RequestEntity entity = null;
        if (invocation.getEntity() != null) {
            if (BODY_NOT_ALLOWED.contains(method)) {
                throw Messages.MESSAGES.entityNotAllowed(method);
            }
            entity = writeEntity(invocation);
        }
        try {
            return new EncodedRequest(HttpMethod.valueOf(method), requestTarget(uri), headers(invocation, method, entity),
                    entity);
        } catch (RuntimeException | Error e) {
            if (entity != null) {
                entity.close();
            }
            throw e;
        }
    }

    /**
     * Returns the {@code Host} header value for the URI: its host, and its port if the URI has one.
     */
    static String host(final URI uri) {
        return uri.getPort() == -1 ? uri.getHost() : uri.getHost() + ':' + uri.getPort();
    }

    /**
     * Returns the origin-form request target of the URI: its raw path, or {@code /}, and its raw query.
     */
    static String requestTarget(final URI uri) {
        final String path = uri.getRawPath();
        final String query = uri.getRawQuery();
        final String target = path == null || path.isEmpty() ? "/" : path;
        return query == null ? target : target + '?' + query;
    }

    private static HttpHeaders headers(final ClientInvocation invocation, final String method,
            final RequestEntity entity) {
        final URI uri = invocation.getUri();
        // Writer interceptors can change the headers while the entity is written, so read them afterwards
        final HttpHeaders headers = new DefaultHttpHeaders();
        final ClientConfiguration configuration = invocation.getClientConfiguration();
        for (Map.Entry<String, List<Object>> entry : invocation.getHeaders().getHeaders().entrySet()) {
            final String name = entry.getKey();
            if (HttpHeaderNames.CONTENT_LENGTH.contentEqualsIgnoreCase(name)
                    || HttpHeaderNames.TRANSFER_ENCODING.contentEqualsIgnoreCase(name)) {
                continue;
            }
            for (Object value : entry.getValue()) {
                // A null value is sent as an empty header, as core's engines do. A null Host gets the host of the URI.
                if (value != null || !HttpHeaderNames.HOST.contentEqualsIgnoreCase(name)) {
                    headers.add(name, fieldValue(configuration.toHeaderString(value)));
                }
            }
        }
        if (!headers.contains(HttpHeaderNames.HOST)) {
            headers.set(HttpHeaderNames.HOST, host(uri));
        }
        if (!headers.contains(HttpHeaderNames.USER_AGENT)) {
            headers.set(HttpHeaderNames.USER_AGENT, DEFAULT_USER_AGENT);
        }
        if (entity != null) {
            if (invocation.isChunked()) {
                headers.set(HttpHeaderNames.TRANSFER_ENCODING, HttpHeaderValues.CHUNKED);
            } else {
                headers.set(HttpHeaderNames.CONTENT_LENGTH, entity.length());
            }
        } else if (CONTENT_METHODS.contains(method)) {
            headers.set(HttpHeaderNames.CONTENT_LENGTH, 0);
        }
        return headers;
    }

    private static RequestEntity writeEntity(final ClientInvocation invocation) {
        try {
            return RequestEntity.write(invocation);
        } catch (IOException e) {
            throw Messages.MESSAGES.failedToWriteEntity(e);
        }
    }

    // Leading and trailing spaces and tabs are not part of a field value (RFC 9110, section 5.5), and Netty rejects them
    private static String fieldValue(final String value) {
        int start = 0;
        int end = value.length();
        while (start < end && isWhitespace(value.charAt(start))) {
            start++;
        }
        while (end > start && isWhitespace(value.charAt(end - 1))) {
            end--;
        }
        return value.substring(start, end);
    }

    private static boolean isWhitespace(final char c) {
        return c == ' ' || c == '\t';
    }

    /**
     * An encoded request, ready to be written to a connection.
     *
     * @param method  the request method
     * @param target  the request target, in origin-form
     * @param headers the request headers
     * @param entity  the buffered entity, or {@code null} if the request has no entity
     */
    public record EncodedRequest(HttpMethod method, String target, HttpHeaders headers,
            RequestEntity entity) implements AutoCloseable {

        /**
         * Deletes the entity's temp file, once no write is reading it.
         */
        @Override
        public void close() {
            if (entity != null) {
                entity.close();
            }
        }

        /**
         * Returns a copy of this request that shares the entity, so the request can be sent again after this one is
         * closed. Each copy must be closed.
         *
         * @return the copy
         *
         * @throws IOException if this request's entity was already deleted
         */
        public EncodedRequest share() throws IOException {
            return new EncodedRequest(method, target, headers, entity == null ? null : entity.share());
        }

        /**
         * Writes the request head and body to the channel. The request can be written more than once until it is
         * closed. The channel must have a {@link io.netty.handler.stream.ChunkedWriteHandler}.
         *
         * @param channel the channel to write to
         *
         * @return the future that completes when the head and body writes are done. If the head write failed, it
         *         fails with that cause.
         */
        ChannelFuture writeTo(final Channel channel) {
            final ChannelFuture head = channel.write(head());
            final ChannelFuture body = writeBody(channel);
            final ChannelPromise written = channel.newPromise();
            // Only the head write carries the reason an HTTP/2 stream was refused. The body write then fails with a
            // ClosedChannelException that has no cause.
            final ChannelFutureListener done = future -> {
                if (!head.isDone() || !body.isDone()) {
                    return;
                }
                if (!head.isSuccess()) {
                    written.tryFailure(head.cause());
                } else if (!body.isSuccess()) {
                    written.tryFailure(body.cause());
                } else {
                    written.trySuccess();
                }
            };
            head.addListener(done);
            body.addListener(done);
            return written;
        }

        /**
         * Returns this request as it is written on a connection of the route. Through a proxy, a request to an
         * {@code http} target uses the absolute-form of its target, built from the scheme and authority of the URI,
         * so a {@code Host} header the caller set does not change the server the proxy connects to. A request to an
         * {@code https} target goes through a tunnel to the target, so it does
         * not carry a {@code Proxy-Authorization} header. The {@code CONNECT} that opened the tunnel sent it.
         *
         * @param uri   the request URI
         * @param route the route of the connection
         *
         * @return this request, or a request that shares its entity
         */
        EncodedRequest forRoute(final URI uri, final Route route) {
            if (route.proxy() == null) {
                return this;
            }
            if (!"https".equals(route.scheme())) {
                return new EncodedRequest(method, route.scheme() + "://" + host(uri) + target, headers, entity);
            }
            if (!headers.contains(HttpHeaderNames.PROXY_AUTHORIZATION)) {
                return this;
            }
            final HttpHeaders tunnelled = headers.copy();
            tunnelled.remove(HttpHeaderNames.PROXY_AUTHORIZATION);
            return new EncodedRequest(method, target, tunnelled, entity);
        }

        /**
         * Returns the request head. Without an entity, {@code Expect: 100-continue} is left out, because there is no
         * entity for the server to accept. The head has its own copy of the headers, so a codec that changes them,
         * as the HTTP/2 codec adds {@code x-http2-scheme}, does not change this request.
         *
         * @return a new request head
         */
        HttpRequest head() {
            final HttpHeaders sent = entity == null && ContinueSupport.expectsContinue(headers)
                    ? ContinueSupport.withoutContinue(headers)
                    : headers.copy();
            return new DefaultHttpRequest(HttpVersion.HTTP_1_1, method, target, sent);
        }

        /**
         * Writes and flushes the request body: the entity, or an empty last content if there is none. The head must
         * already be written.
         *
         * @param channel the channel to write to
         *
         * @return the future of the last write
         */
        ChannelFuture writeBody(final Channel channel) {
            return entity == null ? channel.writeAndFlush(LastHttpContent.EMPTY_LAST_CONTENT)
                    : entity.writeTo(channel);
        }
    }
}
