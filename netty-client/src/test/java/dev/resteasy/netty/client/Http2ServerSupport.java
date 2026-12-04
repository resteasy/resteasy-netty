/*
 * Copyright The RESTEasy Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.resteasy.netty.client;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerResponseContext;
import jakarta.ws.rs.container.ContainerResponseFilter;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.ext.Provider;

/**
 * Support for tests against an HTTP/2 server.
 * <p>
 * The Undertow server that {@link dev.resteasy.junit.extension.annotations.RestBootstrap} starts enables HTTP/2. With
 * {@link dev.resteasy.junit.extension.annotations.SelfSignedCert} it listens on TLS and offers {@code h2} through ALPN,
 * so a client that offers {@code h2} gets HTTP/2. Add {@link ProtocolFilter} to the bootstrapped classes to see the
 * protocol the server received each request with.
 * </p>
 *
 * @author <a href="mailto:jperkins@ibm.com">James R. Perkins</a>
 */
final class Http2ServerSupport {
    /**
     * The response header that {@link ProtocolFilter} sets to the protocol of the request, {@code HTTP/2.0} or
     * {@code HTTP/1.1}.
     */
    static final String PROTOCOL_HEADER = "Protocol";

    private Http2ServerSupport() {
    }

    /**
     * Sets {@value #PROTOCOL_HEADER} on each response to the protocol the server received the request with.
     */
    @Provider
    public static class ProtocolFilter implements ContainerResponseFilter {
        @Context
        private HttpServletRequest request;

        @Override
        public void filter(final ContainerRequestContext requestContext,
                final ContainerResponseContext responseContext) {
            responseContext.getHeaders().putSingle(PROTOCOL_HEADER, request.getProtocol());
        }
    }
}
