/*
 * Copyright The RESTEasy Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.resteasy.netty.client.internal;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;

import org.jboss.resteasy.client.jaxrs.api.ClientBuilderConfiguration;

import io.netty.channel.ChannelPipeline;
import io.netty.handler.codec.http.HttpClientCodec;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaders;

import dev.resteasy.netty.client.i18n.Messages;

/**
 * Adds the configured HTTP proxy to routes and to the pipelines of their connections.
 * <p>
 * A request to an {@code http} target is sent to the proxy in absolute-form. A connection to an {@code https} target
 * first opens a {@code CONNECT} tunnel through the proxy, then runs TLS with the target inside it.
 * </p>
 *
 * @author <a href="mailto:jperkins@ibm.com">James R. Perkins</a>
 */
public final class ProxySupport {
    private final URI proxy;
    private final TlsSupport tls;
    private final long tunnelTimeout;

    /**
     * Creates the proxy support for a client.
     *
     * @param proxy         the proxy, as {@link #proxy(ClientBuilderConfiguration)} returns it, or {@code null} to
     *                      connect directly
     * @param tls           the TLS support of the client
     * @param tunnelTimeout how long to wait, in milliseconds, for the proxy to answer a {@code CONNECT}
     */
    public ProxySupport(final URI proxy, final TlsSupport tls, final long tunnelTimeout) {
        this.proxy = proxy;
        this.tls = tls;
        this.tunnelTimeout = tunnelTimeout;
    }

    /**
     * Returns the proxy of the configuration. Without a scheme the proxy uses {@code http}. A port of {@code -1}
     * means 80 for {@code http} and 443 for {@code https}.
     *
     * @param configuration the client configuration
     *
     * @return the proxy as {@code scheme://host:port}, or {@code null} if no proxy host is configured
     *
     * @throws IllegalArgumentException if the proxy scheme is not {@code http} or {@code https}, or the host is not
     *                                  valid
     */
    public static URI proxy(final ClientBuilderConfiguration configuration) {
        final String host = configuration.defaultProxyHostname();
        if (host == null || host.isBlank()) {
            return null;
        }
        final String configuredScheme = configuration.defaultProxyScheme();
        final String scheme = configuredScheme == null ? "http" : configuredScheme.toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            throw Messages.MESSAGES.unsupportedProxyScheme(configuredScheme);
        }
        final int configuredPort = configuration.defaultProxyPort();
        final int port = configuredPort == -1 ? ("https".equals(scheme) ? 443 : 80) : configuredPort;
        try {
            return new URI(scheme, null, host, port, null, null, null);
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException(e);
        }
    }

    /**
     * Returns whether requests are sent through a proxy.
     *
     * @return {@code true} if a proxy host is configured
     */
    public boolean proxied() {
        return proxy != null;
    }

    /**
     * Returns the route of a request, through the proxy if the client has one. An {@code https} route carries the SSL
     * context {@link TlsSupport#route(URI)} chooses. Through a proxy, an {@code https} route also carries the
     * request's {@code Proxy-Authorization} value, which the {@code CONNECT} for its tunnel sends.
     *
     * @param uri     the request URI
     * @param headers the request headers
     *
     * @return the route for the request
     *
     * @throws IllegalArgumentException          if the URI has no scheme or no host
     * @throws jakarta.ws.rs.ProcessingException if {@link TlsSupport#route(URI)} fails
     */
    public Route route(final URI uri, final HttpHeaders headers) {
        final Route route = tls.route(uri);
        if (proxy == null) {
            return route;
        }
        return route.withProxy(proxy,
                "https".equals(route.scheme()) ? headers.get(HttpHeaderNames.PROXY_AUTHORIZATION) : null);
    }

    /**
     * Adds the proxy and TLS handlers to the pipeline of a new connection on the route.
     * <p>
     * Without a proxy, the connection runs TLS with an {@code https} target. With one, an {@code https} target gets a
     * {@code CONNECT} tunnel first, and TLS with the target starts after the proxy accepts it. A proxy with the
     * {@code https} scheme gets TLS before anything else, as {@link TlsSupport#initializeProxy} describes.
     * </p>
     *
     * @param pipeline the pipeline of the new connection
     * @param route    the route the connection serves
     *
     * @throws jakarta.ws.rs.ProcessingException if the route has no SSL context and the JDK default cannot be created
     */
    public void initialize(final ChannelPipeline pipeline, final Route route) {
        if (route.proxy() == null) {
            tls.initialize(pipeline, route);
            return;
        }
        final boolean tunnel = "https".equals(route.scheme());
        if ("https".equals(route.proxy().getScheme())) {
            // A tunnel waits for this handshake by writing CONNECT through it, so only a request needs to wait
            tls.initializeProxy(pipeline, host(route.proxy()), route.proxy().getPort(), !tunnel);
        }
        if (tunnel) {
            pipeline.addLast(new HttpClientCodec(),
                    new TunnelHandler(route, tunnelTimeout, tunnelled -> tls.initialize(tunnelled, route)));
        }
    }

    /**
     * Returns the host of the proxy without the brackets of an IPv6 literal.
     *
     * @param proxy the proxy of a route
     *
     * @return the host to connect to
     */
    static String host(final URI proxy) {
        final String host = proxy.getHost();
        return host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
    }

    /**
     * Returns the {@code host:port} authority of the target of a route, as a {@code CONNECT} request names it.
     *
     * @param route a route
     *
     * @return the authority, with an IPv6 literal in brackets
     */
    static String authority(final Route route) {
        final String host = route.host().indexOf(':') >= 0 ? '[' + route.host() + ']' : route.host();
        return host + ':' + route.port();
    }
}
