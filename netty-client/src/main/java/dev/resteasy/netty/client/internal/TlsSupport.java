/*
 * Copyright The RESTEasy Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.resteasy.netty.client.internal;

import java.net.URI;
import java.security.NoSuchAlgorithmException;
import java.util.List;

import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SNIServerName;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLParameters;

import jakarta.ws.rs.ProcessingException;

import org.jboss.resteasy.client.jaxrs.spi.ClientConfigProvider;
import org.jboss.resteasy.spi.PriorityServiceLoader;

import io.netty.channel.Channel;
import io.netty.channel.ChannelPipeline;
import io.netty.handler.ssl.SslHandler;
import io.netty.util.NetUtil;

/**
 * Resolves the SSL context of {@code https} routes and adds TLS to their connections.
 * <p>
 * Instances are immutable and safe to share between threads.
 * </p>
 *
 * @author <a href="mailto:jperkins@ibm.com">James R. Perkins</a>
 */
public final class TlsSupport {
    private static final String[] HTTP2_AND_HTTP1 = { "h2", "http/1.1" };
    private static final String[] HTTP1 = { "http/1.1" };
    private static final String TLS_HANDLER = "tls";
    private static final String PROXY_TLS_HANDLER = "proxy-tls";

    private final SSLContext sslContext;
    // Null when an SSL context is configured or no provider is found
    private final ClientConfigProvider configProvider;
    private final List<SNIServerName> sniHostNames;
    // Null when the JDK's HTTPS endpoint identification checks the host
    private final HostnameVerifier hostnameVerifier;
    private final boolean http1Only;

    /**
     * Creates the TLS support for a client.
     *
     * @param sslContext       the SSL context configured on the client, or {@code null} to ask the
     *                         {@link ClientConfigProvider} found through the thread context class loader, and to use
     *                         the JDK default for targets it has no SSL context for
     * @param sniHostNames     the SNI host names sent to every {@code https} target, or an empty list to send the target
     *                         host name
     * @param hostnameVerifier the verifier that checks the host after each handshake, or {@code null} for HTTPS
     *                         endpoint identification
     * @param http1Only        {@code true} to offer only {@code http/1.1} through ALPN, or {@code false} to offer
     *                         {@code h2} first
     *
     * @throws IllegalArgumentException if an SNI host name is not a valid host name
     */
    public TlsSupport(final SSLContext sslContext, final List<String> sniHostNames,
            final HostnameVerifier hostnameVerifier, final boolean http1Only) {
        this.sslContext = sslContext;
        this.configProvider = sslContext == null ? findClientConfigProvider() : null;
        this.sniHostNames = sniHostNames.stream().<SNIServerName> map(SNIHostName::new).toList();
        this.hostnameVerifier = hostnameVerifier;
        this.http1Only = http1Only;
    }

    /**
     * Returns the SSL context of {@code https} targets the {@link ClientConfigProvider} has no SSL context for.
     *
     * @return the configured SSL context, the JDK default, or {@code null} if the JDK default cannot be created
     */
    public SSLContext sslContext() {
        if (sslContext != null) {
            return sslContext;
        }
        try {
            return defaultContext();
        } catch (ProcessingException e) {
            return null;
        }
    }

    /**
     * Returns whether {@link #route(URI)} asks a {@link ClientConfigProvider} for the SSL context of {@code https}
     * URIs.
     *
     * @return {@code true} if no SSL context is configured and a provider was found
     */
    public boolean hasProvider() {
        return configProvider != null;
    }

    /**
     * Returns whether the TLS handshake of a channel selected HTTP/2 through ALPN.
     *
     * @param channel a channel after its TLS handshake, or a channel without TLS
     *
     * @return {@code true} if the server selected {@code h2}, or {@code false} if it selected {@code http/1.1},
     *         selected nothing, or the channel does not use TLS
     */
    public static boolean selectedHttp2(final Channel channel) {
        // By name, because a connection through an https proxy also has the proxy's SslHandler
        final SslHandler sslHandler = (SslHandler) channel.pipeline().get(TLS_HANDLER);
        // Read from the engine, because SslHandler reports the protocol only for engines Netty created
        return sslHandler != null && "h2".equals(sslHandler.engine().getApplicationProtocol());
    }

    /**
     * Returns the route for the URI. An {@code https} route carries the SSL context its connections use: the
     * configured one, else the one the {@link ClientConfigProvider} returns for the origin of the URI, else the JDK
     * default.
     *
     * @param uri the request URI
     *
     * @return the route for the URI
     *
     * @throws IllegalArgumentException if the URI has no scheme or no host
     * @throws ProcessingException      if the URI is {@code https} and the provider fails, or the JDK default is
     *                                  needed and cannot be created
     */
    Route route(final URI uri) {
        final Route route = Route.of(uri);
        if (!"https".equals(route.scheme())) {
            return route;
        }
        if (sslContext != null) {
            return Route.of(uri, sslContext);
        }
        final SSLContext provided = configProvider == null ? null : providedContext(uri);
        return Route.of(uri, provided == null ? defaultContext() : provided);
    }

    /**
     * Adds TLS to the pipeline of a new connection on an {@code https} route, and does not change connections on
     * other routes.
     * <p>
     * Without a host name verifier, the handshake fails unless the server certificate matches the route's host. With
     * one, the verifier checks the host after the handshake, and the connection is not used for requests unless it
     * accepts the host. The connection sends the configured
     * SNI host names. Without them it sends the route's host name without a trailing dot, and no SNI for an IP address.
     * ALPN offers {@code h2} and {@code http/1.1}, or only {@code http/1.1} if the client uses only HTTP/1.1.
     * </p>
     *
     * @param pipeline the pipeline of the new connection
     * @param route    the route the connection serves
     *
     * @throws ProcessingException if the route has no SSL context and the JDK default cannot be created
     */
    void initialize(final ChannelPipeline pipeline, final Route route) {
        if (!"https".equals(route.scheme())) {
            return;
        }
        final SSLContext context = route.sslContext() == null ? defaultContext() : route.sslContext();
        final SSLEngine engine = context.createSSLEngine(route.host(), route.port());
        engine.setUseClientMode(true);
        final SSLParameters parameters = engine.getSSLParameters();
        if (hostnameVerifier == null) {
            parameters.setEndpointIdentificationAlgorithm("HTTPS");
        }
        parameters.setServerNames(sniHostNames.isEmpty() ? serverNames(route.host()) : sniHostNames);
        parameters.setApplicationProtocols(http1Only ? HTTP1 : HTTP2_AND_HTTP1);
        engine.setSSLParameters(parameters);
        final SslHandler sslHandler = new SslHandler(engine);
        // Added last, so TLS with the target follows a proxy's handlers
        pipeline.addLast(TLS_HANDLER, sslHandler);
        pipeline.addLast(new TlsHandshakeHandler(sslHandler, route.host(), hostnameVerifier));
    }

    /**
     * Adds TLS with an {@code https} proxy to the pipeline of a new connection, before any other handler of the
     * connection.
     * <p>
     * The connection uses the configured SSL context, or the JDK default. The handshake fails unless the proxy
     * certificate matches the proxy host. A configured host name verifier does not apply to the proxy. ALPN offers
     * only {@code http/1.1}, because requests and tunnels to the proxy use HTTP/1.1.
     * </p>
     *
     * @param pipeline         the pipeline of the new connection
     * @param host             the proxy host, without the brackets of an IPv6 literal
     * @param port             the proxy port
     * @param waitForHandshake {@code true} if the connection is not ready for requests until the handshake with the
     *                         proxy completes, or {@code false} if a later handler waits for it
     *
     * @throws ProcessingException if no SSL context is configured and the JDK default cannot be created
     */
    void initializeProxy(final ChannelPipeline pipeline, final String host, final int port,
            final boolean waitForHandshake) {
        final SSLContext context = sslContext == null ? defaultContext() : sslContext;
        final SSLEngine engine = context.createSSLEngine(host, port);
        engine.setUseClientMode(true);
        final SSLParameters parameters = engine.getSSLParameters();
        parameters.setEndpointIdentificationAlgorithm("HTTPS");
        parameters.setServerNames(serverNames(host));
        parameters.setApplicationProtocols(HTTP1);
        engine.setSSLParameters(parameters);
        final SslHandler sslHandler = new SslHandler(engine);
        pipeline.addLast(PROXY_TLS_HANDLER, sslHandler);
        if (waitForHandshake) {
            pipeline.addLast(new TlsHandshakeHandler(sslHandler, host, null));
        }
    }

    // The SNI names sent to a host when none are configured
    static List<SNIServerName> serverNames(final String host) {
        if (NetUtil.isValidIpV4Address(host) || NetUtil.isValidIpV6Address(host)) {
            return List.of();
        }
        final String name = host.endsWith(".") ? host.substring(0, host.length() - 1) : host;
        try {
            return List.of(new SNIHostName(name));
        } catch (IllegalArgumentException e) {
            // Not a valid SNI host name, so none is sent, as the JDK does
            return List.of();
        }
    }

    private SSLContext providedContext(final URI uri) {
        // The provider is asked for the origin, as core's engines do
        final URI origin = URI.create(uri.getPort() < 0 ? uri.getScheme() + "://" + uri.getHost()
                : uri.getScheme() + "://" + uri.getHost() + ":" + uri.getPort());
        try {
            return configProvider.getSSLContext(origin);
        } catch (RuntimeException e) {
            throw new ProcessingException(e);
        }
    }

    private static ClientConfigProvider findClientConfigProvider() {
        ClassLoader classLoader = Thread.currentThread().getContextClassLoader();
        if (classLoader == null) {
            classLoader = ClientConfigProvider.class.getClassLoader();
        }
        return PriorityServiceLoader.load(ClientConfigProvider.class, classLoader).first().orElse(null);
    }

    private static SSLContext defaultContext() {
        try {
            return SSLContext.getDefault();
        } catch (NoSuchAlgorithmException e) {
            throw new ProcessingException(e);
        }
    }
}
