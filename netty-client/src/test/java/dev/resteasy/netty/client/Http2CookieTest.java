/*
 * Copyright The RESTEasy Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.resteasy.netty.client;

import java.net.URI;

import jakarta.ws.rs.client.Client;
import jakarta.ws.rs.client.ClientBuilder;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriBuilder;

import org.jboss.resteasy.client.jaxrs.ResteasyClientBuilder;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import dev.resteasy.junit.extension.annotations.RestBootstrap;
import dev.resteasy.junit.extension.annotations.SelfSignedCert;
import dev.resteasy.junit.extension.annotations.SslCert;
import dev.resteasy.junit.extension.api.SelfSignedCertificate;

/**
 * Tests the cookie cases of {@link CookieTest} on HTTP/2.
 *
 * @author <a href="mailto:jperkins@ibm.com">James R. Perkins</a>
 */
@SelfSignedCert
@RestBootstrap({ CookieTest.CookieResource.class, Http2ServerSupport.ProtocolFilter.class })
@ExtendWith(LeakDetectionExtension.class)
public class Http2CookieTest {

    @SslCert
    private SelfSignedCertificate certificate;

    @Test
    public void cookieIsSentOnTheNextRequest(final UriBuilder uriBuilder) {
        try (Client client = newClient(true, false)) {
            setCookie(client, uriBuilder, "session", "abc");
            try (Response response = client.target(uriBuilder.clone().path("cookies")).request().get()) {
                Assertions.assertEquals("session=abc", response.readEntity(String.class));
                Assertions.assertEquals("HTTP/2.0", response.getHeaderString(Http2ServerSupport.PROTOCOL_HEADER));
            }
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void cookieSetOnARedirectIsSentOnTheRedirectedRequest(final UriBuilder uriBuilder) {
        try (Client client = newClient(true, true)) {
            Assertions.assertEquals("redirected=yes", client.target(uriBuilder.clone().path("redirect")).request()
                    .get(String.class));
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void nothingIsStoredWhenCookieManagementIsOff(final UriBuilder uriBuilder) {
        try (Client client = newClient(false, false)) {
            try (Response response = client.target(uriBuilder.clone().path("set/session/abc")).request().get()) {
                Assertions.assertEquals("abc", response.getCookies().get("session").getValue());
            }
            Assertions.assertEquals("none", cookieHeader(client, uriBuilder));
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void clientsDoNotShareCookies(final UriBuilder uriBuilder) {
        try (Client first = newClient(true, false); Client second = newClient(true, false)) {
            setCookie(first, uriBuilder, "session", "first");
            Assertions.assertEquals("session=first", cookieHeader(first, uriBuilder));
            Assertions.assertEquals("none", cookieHeader(second, uriBuilder));
            EngineTestSupport.assertNoActiveExchanges(first);
            EngineTestSupport.assertNoActiveExchanges(second);
        }
    }

    private Client newClient(final boolean cookies, final boolean followRedirects) {
        final ResteasyClientBuilder builder = ((ResteasyClientBuilder) ClientBuilder.newBuilder()
                .sslContext(certificate.clientSslContext()))
                        .setFollowRedirects(followRedirects);
        return EngineTestSupport.newClient(cookies ? builder.enableCookieManagement() : builder);
    }

    private static void setCookie(final Client client, final UriBuilder uriBuilder, final String name,
            final String value) {
        final URI uri = uriBuilder.clone().path("set/{name}/{value}").build(name, value);
        try (Response response = client.target(uri).request().get()) {
            Assertions.assertEquals(204, response.getStatus());
        }
    }

    private static String cookieHeader(final Client client, final UriBuilder uriBuilder) {
        return client.target(uriBuilder.clone().path("cookies")).request().get(String.class);
    }
}
