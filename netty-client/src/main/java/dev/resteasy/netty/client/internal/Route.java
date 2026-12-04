/*
 * Copyright The RESTEasy Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.resteasy.netty.client.internal;

import java.net.URI;
import java.util.Locale;

import javax.net.ssl.SSLContext;

import dev.resteasy.netty.client.i18n.Messages;

/**
 * Identifies the connections that can serve a request. Requests with equal routes share connections.
 * <p>
 * The SSL context is compared by identity, because {@link SSLContext} does not override {@code equals}. Routes with
 * different {@code Proxy-Authorization} values do not share tunnels. {@link #toString()} leaves that value out.
 * </p>
 *
 * @param scheme             the lower case scheme, {@code http} or {@code https}
 * @param host               the lower case host name or address, without the brackets of an IPv6 literal
 * @param port               the port to connect to
 * @param proxy              the proxy to connect through, as {@code scheme://host:port}, or {@code null} to connect
 *                           directly
 * @param proxyAuthorization the {@code Proxy-Authorization} value a {@code CONNECT} to the proxy sends, or
 *                           {@code null} for none. Only an {@code https} route through a proxy has one.
 * @param sslContext         the SSL context for {@code https} connections, or {@code null} for the JDK default
 * @author <a href="mailto:jperkins@ibm.com">James R. Perkins</a>
 */
public record Route(String scheme, String host, int port, URI proxy, String proxyAuthorization,
        SSLContext sslContext) {

    @Override
    public String toString() {
        return "Route[scheme=" + scheme + ", host=" + host + ", port=" + port + ", proxy=" + proxy
                + ", proxyAuthorization=" + (proxyAuthorization == null ? "none" : "<hidden>") + ", sslContext="
                + sslContext + ']';
    }

    /**
     * Creates a direct route, without an SSL context, to the origin of the URI.
     * <p>
     * If the URI has no port, the route uses 443 for {@code https} and 80 for {@code http}.
     * </p>
     *
     * @param uri the request URI
     *
     * @return the route for the URI
     *
     * @throws IllegalArgumentException if the URI has no scheme or no host, or its scheme is not {@code http} or
     *                                  {@code https}
     */
    public static Route of(final URI uri) {
        return of(uri, null);
    }

    /**
     * Creates a direct route to the origin of the URI. An {@code https} route keeps the SSL context, and other routes
     * ignore it.
     * <p>
     * If the URI has no port, the route uses 443 for {@code https} and 80 for {@code http}.
     * </p>
     *
     * @param uri        the request URI
     * @param sslContext the SSL context for an {@code https} URI, or {@code null} for the JDK default
     *
     * @return the route for the URI
     *
     * @throws IllegalArgumentException if the URI has no scheme or no host, or its scheme is not {@code http} or
     *                                  {@code https}
     */
    public static Route of(final URI uri, final SSLContext sslContext) {
        final String scheme = uri.getScheme();
        String host = uri.getHost();
        if (scheme == null || host == null) {
            throw Messages.MESSAGES.uriWithoutSchemeOrHost(uri);
        }
        if (host.startsWith("[") && host.endsWith("]")) {
            host = host.substring(1, host.length() - 1);
        }
        final String lowerScheme = scheme.toLowerCase(Locale.ROOT);
        // Any other scheme would be sent as cleartext HTTP
        if (!"http".equals(lowerScheme) && !"https".equals(lowerScheme)) {
            throw Messages.MESSAGES.unsupportedScheme(scheme, uri);
        }
        int port = uri.getPort();
        if (port == -1) {
            port = "https".equals(lowerScheme) ? 443 : 80;
        }
        return new Route(lowerScheme, host.toLowerCase(Locale.ROOT), port, null, null,
                "https".equals(lowerScheme) ? sslContext : null);
    }

    /**
     * Returns this route through a proxy.
     *
     * @param proxy              the proxy as {@code scheme://host:port}, or {@code null} to connect directly
     * @param proxyAuthorization the {@code Proxy-Authorization} value a {@code CONNECT} sends, or {@code null}
     *
     * @return a route to the same target through the proxy
     */
    Route withProxy(final URI proxy, final String proxyAuthorization) {
        return new Route(scheme, host, port, proxy, proxyAuthorization, sslContext);
    }
}
