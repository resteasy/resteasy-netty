/*
 * Copyright The RESTEasy Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.resteasy.netty.client;

import java.net.URI;
import java.util.function.Function;

import javax.net.ssl.SSLContext;

import org.jboss.resteasy.client.jaxrs.spi.ClientConfigProvider;

/**
 * A {@link ClientConfigProvider} registered for every test in this module. It has no SSL context and no credentials
 * unless a test sets {@link #sslContexts(Function)}, so other tests use the JDK default SSL context.
 *
 * @author <a href="mailto:jperkins@ibm.com">James R. Perkins</a>
 */
public class TestClientConfigProvider implements ClientConfigProvider {
    private static volatile Function<URI, SSLContext> sslContexts = uri -> null;

    @Override
    public String getUsername(final URI uri) {
        return null;
    }

    @Override
    public String getPassword(final URI uri) {
        return null;
    }

    @Override
    public String getBearerToken(final URI uri) {
        return null;
    }

    @Override
    public SSLContext getSSLContext(final URI uri) {
        return sslContexts.apply(uri);
    }

    /**
     * Sets the SSL context returned for each URI.
     *
     * @param function returns the SSL context for a URI, or {@code null} for none; {@code null} to reset
     */
    static void sslContexts(final Function<URI, SSLContext> function) {
        sslContexts = function == null ? uri -> null : function;
    }
}
