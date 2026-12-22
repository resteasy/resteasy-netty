/*
 * Copyright The RESTEasy Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.resteasy.netty.client;

import java.security.GeneralSecurityException;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

import jakarta.ws.rs.client.Client;
import jakarta.ws.rs.client.ClientBuilder;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriBuilder;

import org.jboss.resteasy.client.jaxrs.ResteasyClientBuilder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import dev.resteasy.junit.extension.annotations.RestBootstrap;
import dev.resteasy.junit.extension.annotations.SelfSignedCert;
import dev.resteasy.junit.extension.annotations.SslCert;
import dev.resteasy.junit.extension.api.SelfSignedCertificate;

/**
 * Tests which cookies are sent when a {@link org.jboss.resteasy.client.jaxrs.spi.ClientConfigProvider} returns the SSL
 * context. An SSL context can hold a client certificate, so each one can be a different identity.
 *
 * @author <a href="mailto:jperkins@ibm.com">James R. Perkins</a>
 */
@SelfSignedCert
@RestBootstrap(CookieTest.CookieResource.class)
@ExtendWith(LeakDetectionExtension.class)
public class ClientConfigProviderCookieTest {

    @SslCert
    private SelfSignedCertificate certificate;

    @AfterEach
    public void resetProvider() {
        TestClientConfigProvider.sslContexts(null);
    }

    @Test
    public void cookieIsNotSentWithAnotherContext(final UriBuilder uriBuilder) throws Exception {
        final SSLContext first = trustingContext();
        final SSLContext second = trustingContext();
        try (Client client = cookieClient()) {
            TestClientConfigProvider.sslContexts(uri -> first);
            setSessionCookie(client, uriBuilder);
            TestClientConfigProvider.sslContexts(uri -> second);
            Assertions.assertEquals("none", cookieHeader(client, uriBuilder));
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void cookieIsSentWithTheSameContext(final UriBuilder uriBuilder) throws Exception {
        final SSLContext context = trustingContext();
        TestClientConfigProvider.sslContexts(uri -> context);
        try (Client client = cookieClient()) {
            setSessionCookie(client, uriBuilder);
            Assertions.assertEquals("session=abc", cookieHeader(client, uriBuilder));
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    private SSLContext trustingContext() throws GeneralSecurityException {
        final TrustManagerFactory trustManagers = TrustManagerFactory
                .getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trustManagers.init(certificate.clientTrustStore());
        final SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, trustManagers.getTrustManagers(), null);
        return context;
    }

    private static Client cookieClient() {
        return EngineTestSupport.newClient(((ResteasyClientBuilder) ClientBuilder.newBuilder())
                .enableCookieManagement());
    }

    private static void setSessionCookie(final Client client, final UriBuilder uriBuilder) {
        try (Response response = client.target(uriBuilder.clone().path("set/session/abc")).request().get()) {
            Assertions.assertEquals(204, response.getStatus());
        }
    }

    private static String cookieHeader(final Client client, final UriBuilder uriBuilder) {
        return client.target(uriBuilder.clone().path("cookies")).request().get(String.class);
    }
}
