/*
 * Copyright The RESTEasy Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.resteasy.netty.client;

import java.net.URI;

import jakarta.ws.rs.ProcessingException;
import jakarta.ws.rs.client.Client;
import jakarta.ws.rs.client.ClientBuilder;
import jakarta.ws.rs.client.Entity;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriBuilder;

import org.jboss.resteasy.client.jaxrs.ResteasyClientBuilder;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.resteasy.junit.extension.annotations.RestBootstrap;
import dev.resteasy.junit.extension.annotations.SelfSignedCert;
import dev.resteasy.junit.extension.annotations.SslCert;
import dev.resteasy.junit.extension.api.SelfSignedCertificate;

/**
 * Tests the redirect cases of {@link RedirectTest} on HTTP/2.
 *
 * @author <a href="mailto:jperkins@ibm.com">James R. Perkins</a>
 */
@SelfSignedCert
@RestBootstrap({ RedirectTest.RedirectResource.class, Http2ServerSupport.ProtocolFilter.class })
@ExtendWith(LeakDetectionExtension.class)
public class Http2RedirectTest {

    @SslCert
    private SelfSignedCertificate certificate;

    @ParameterizedTest
    @ValueSource(ints = { 301, 302, 303 })
    public void postBecomesGet(final int status, final UriBuilder uriBuilder) {
        try (Client client = followRedirectsClient();
                Response response = client.target(move(uriBuilder, status))
                        .request().post(Entity.text("data"))) {
            Assertions.assertEquals(200, response.getStatus());
            Assertions.assertEquals("GET:null:null", response.readEntity(String.class));
            Assertions.assertEquals("HTTP/2.0", response.getHeaderString(Http2ServerSupport.PROTOCOL_HEADER));
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = { 307, 308 })
    public void postIsResentWithItsEntity(final int status, final UriBuilder uriBuilder) {
        try (Client client = followRedirectsClient();
                Response response = client.target(move(uriBuilder, status))
                        .request().post(Entity.text("data"))) {
            Assertions.assertEquals(200, response.getStatus());
            Assertions.assertEquals("POST:data", response.readEntity(String.class));
            Assertions.assertEquals("HTTP/2.0", response.getHeaderString(Http2ServerSupport.PROTOCOL_HEADER));
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void headStaysHeadOn303(final UriBuilder uriBuilder) {
        try (Client client = followRedirectsClient();
                Response response = client.target(move(uriBuilder, 303))
                        .request().head()) {
            Assertions.assertEquals(200, response.getStatus());
            Assertions.assertEquals("HEAD", response.getHeaderString("Method"));
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void fiveRedirectsAreFollowedOnOneConnection(final UriBuilder uriBuilder) {
        try (Client client = followRedirectsClient()) {
            Assertions.assertEquals("done", client.target(hop(uriBuilder, 5)).request().get(String.class));
            EngineTestSupport.assertNoActiveExchanges(client);
            Assertions.assertEquals(1, EngineTestSupport.pool(client).openConnections());
        }
    }

    @Test
    public void sixthRedirectFails(final UriBuilder uriBuilder) {
        try (Client client = followRedirectsClient()) {
            final ProcessingException e = Assertions.assertThrows(ProcessingException.class,
                    () -> client.target(hop(uriBuilder, 6)).request().get(String.class));
            Assertions.assertTrue(e.getMessage().contains("redirect limit of 5"), e::getMessage);
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void missingLocationFails(final UriBuilder uriBuilder) {
        try (Client client = followRedirectsClient()) {
            final ProcessingException e = Assertions.assertThrows(ProcessingException.class,
                    () -> client.target(uriBuilder.path("nowhere")).request().get(String.class));
            Assertions.assertTrue(e.getMessage().contains("no Location header"), e::getMessage);
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void redirectsOffReturns3xx(final UriBuilder uriBuilder) {
        try (Client client = EngineTestSupport.newClient(ClientBuilder.newBuilder()
                .sslContext(certificate.clientSslContext()))) {
            try (Response response = client.target(hop(uriBuilder, 1)).request().get()) {
                Assertions.assertEquals(302, response.getStatus());
                Assertions.assertTrue(response.getLocation().getPath().endsWith("/hop/0"),
                        () -> String.valueOf(response.getLocation()));
                Assertions.assertEquals("HTTP/2.0", response.getHeaderString(Http2ServerSupport.PROTOCOL_HEADER));
            }
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    private Client followRedirectsClient() {
        return EngineTestSupport.newClient(((ResteasyClientBuilder) ClientBuilder.newBuilder()
                .sslContext(certificate.clientSslContext()))
                        .setFollowRedirects(true));
    }

    private static URI move(final UriBuilder uriBuilder, final int status) {
        return uriBuilder.path("move/{status}").build(status);
    }

    private static URI hop(final UriBuilder uriBuilder, final int remaining) {
        return uriBuilder.path("hop/{remaining}").build(remaining);
    }
}
