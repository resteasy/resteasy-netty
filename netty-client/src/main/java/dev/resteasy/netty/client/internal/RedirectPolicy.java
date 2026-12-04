/*
 * Copyright The RESTEasy Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.resteasy.netty.client.internal;

import java.io.IOException;
import java.net.URI;
import java.util.List;
import java.util.Locale;

import jakarta.ws.rs.ProcessingException;

import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponse;

import dev.resteasy.netty.client.i18n.Messages;

/**
 * Decides whether a response redirects the request, and builds the request to send next.
 * <p>
 * A {@code 301} or {@code 302} turns {@code POST} into {@code GET}. A {@code 303} turns every method except
 * {@code HEAD} into {@code GET}. A {@code 307} or {@code 308} keeps the method and resends the entity. The entity is
 * dropped only when the method changes.
 * </p>
 *
 * @author <a href="mailto:jperkins@ibm.com">James R. Perkins</a>
 */
public final class RedirectPolicy {
    // Removed when the next request goes to another origin
    private static final List<CharSequence> ORIGIN_HEADERS = List.of(HttpHeaderNames.AUTHORIZATION,
            HttpHeaderNames.COOKIE, HttpHeaderNames.ORIGIN, HttpHeaderNames.REFERER, HttpHeaderNames.HOST);
    // Removed when the method changes and the entity is dropped
    private static final List<CharSequence> ENTITY_HEADERS = List.of(HttpHeaderNames.CONTENT_LENGTH,
            HttpHeaderNames.TRANSFER_ENCODING, HttpHeaderNames.CONTENT_TYPE, HttpHeaderNames.CONTENT_ENCODING,
            HttpHeaderNames.CONTENT_LANGUAGE, HttpHeaderNames.CONTENT_LOCATION);

    private RedirectPolicy() {
    }

    /**
     * Returns the request to send for a redirect response.
     * <p>
     * The {@code Location} header is resolved against the URI of the request. The next request has its own handle to
     * the entity, which the caller closes. A cross-origin redirect, to a different scheme, host or port, removes the
     * {@code Authorization}, {@code Cookie}, {@code Origin}, {@code Referer} and {@code Host} headers, and
     * {@code Host} is set for the new origin. Without a proxy it also removes {@code Proxy-Authorization}, which would
     * otherwise reach the new origin. With a proxy the header is kept, because it is meant for the proxy, and every
     * request goes through the same proxy.
     * </p>
     *
     * @param uri          the URI the request was sent to
     * @param request      the request that was sent
     * @param head         the response head
     * @param redirects    the number of redirects already followed for this request
     * @param maxRedirects the most redirects to follow for one request
     * @param proxied      {@code true} if requests are sent through a proxy
     *
     * @return the next request, or {@code null} if the response is not a redirect to follow: its status is not
     *         {@code 301}, {@code 302}, {@code 303}, {@code 307} or {@code 308}, or it redirects from {@code https}
     *         to {@code http}
     *
     * @throws ProcessingException if the {@code Location} header is missing or is not a valid {@code http} or
     *                             {@code https} URI, if following it would exceed {@code maxRedirects}, or if the
     *                             entity to resend was already deleted
     */
    public static Redirect next(final URI uri, final RequestEncoder.EncodedRequest request, final HttpResponse head,
            final int redirects, final int maxRedirects, final boolean proxied) {
        final int status = head.status().code();
        if (status != 301 && status != 302 && status != 303 && status != 307 && status != 308) {
            return null;
        }
        final String location = head.headers().get(HttpHeaderNames.LOCATION);
        if (location == null) {
            throw Messages.MESSAGES.redirectWithoutLocation(status);
        }
        final URI target = resolve(uri, location);
        if ("https".equals(scheme(uri)) && "http".equals(scheme(target))) {
            return null;
        }
        if (redirects >= maxRedirects) {
            throw Messages.MESSAGES.tooManyRedirects(maxRedirects);
        }
        final HttpMethod method = method(status, request.method());
        final HttpHeaders headers = request.headers().copy();
        if (!Route.of(uri).equals(Route.of(target))) {
            ORIGIN_HEADERS.forEach(headers::remove);
            if (!proxied) {
                headers.remove(HttpHeaderNames.PROXY_AUTHORIZATION);
            }
            headers.set(HttpHeaderNames.HOST, RequestEncoder.host(target));
        }
        RequestEntity entity = null;
        if (method.equals(request.method())) {
            if (request.entity() != null) {
                try {
                    entity = request.entity().share();
                } catch (IOException e) {
                    throw new ProcessingException(e);
                }
            }
        } else {
            ENTITY_HEADERS.forEach(headers::remove);
        }
        return new Redirect(target,
                new RequestEncoder.EncodedRequest(method, RequestEncoder.requestTarget(target), headers, entity));
    }

    private static URI resolve(final URI uri, final String location) {
        final URI target;
        try {
            // URI.resolve follows RFC 2396, which drops the last path segment for these two forms. RFC 3986 keeps it.
            target = location.isEmpty() || location.charAt(0) == '?' ? withQuery(uri, location)
                    : withoutDotSegments(uri.resolve(location));
        } catch (IllegalArgumentException e) {
            throw Messages.MESSAGES.invalidRedirectLocation(location, e);
        }
        final String scheme = scheme(target);
        if (!"http".equals(scheme) && !"https".equals(scheme) || target.getHost() == null) {
            throw Messages.MESSAGES.invalidRedirectLocation(location, null);
        }
        return target;
    }

    // Resolves an empty reference or a query-only reference, as RFC 3986 section 5.2.2 does. The request URI is
    // always an http or https URI with an authority.
    private static URI withQuery(final URI uri, final String location) {
        final StringBuilder target = new StringBuilder()
                .append(uri.getScheme()).append("://").append(uri.getRawAuthority()).append(uri.getRawPath());
        if (location.isEmpty()) {
            if (uri.getRawQuery() != null) {
                target.append('?').append(uri.getRawQuery());
            }
        } else {
            target.append(location);
        }
        return URI.create(target.toString());
    }

    // Removes the dot segments as RFC 3986 section 5.2.4 does. URI.resolve leaves them in an absolute reference, and
    // keeps a ".." that climbs above the root, which RFC 3986 drops.
    private static URI withoutDotSegments(final URI resolved) {
        final URI target = resolved.normalize();
        final String rawPath = target.getRawPath();
        // Without an authority the URI is rejected later, for having no host
        if (rawPath == null || target.getRawAuthority() == null) {
            return target;
        }
        String path = rawPath;
        while (path.equals("/..") || path.startsWith("/../")) {
            path = path.length() == 3 ? "/" : path.substring(3);
        }
        if (path.equals(rawPath)) {
            return target;
        }
        final StringBuilder uri = new StringBuilder()
                .append(target.getScheme()).append("://").append(target.getRawAuthority()).append(path);
        if (target.getRawQuery() != null) {
            uri.append('?').append(target.getRawQuery());
        }
        if (target.getRawFragment() != null) {
            uri.append('#').append(target.getRawFragment());
        }
        return URI.create(uri.toString());
    }

    private static String scheme(final URI uri) {
        final String scheme = uri.getScheme();
        return scheme == null ? null : scheme.toLowerCase(Locale.ROOT);
    }

    private static HttpMethod method(final int status, final HttpMethod method) {
        if (status == 303) {
            return HttpMethod.HEAD.equals(method) ? method : HttpMethod.GET;
        }
        if ((status == 301 || status == 302) && HttpMethod.POST.equals(method)) {
            return HttpMethod.GET;
        }
        return method;
    }

    /**
     * A redirect to follow.
     *
     * @param uri     the URI to send the next request to
     * @param request the next request, which the caller closes
     */
    public record Redirect(URI uri, RequestEncoder.EncodedRequest request) {
    }
}
