/*
 * Copyright The RESTEasy Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.resteasy.netty.client;

import java.util.concurrent.atomic.AtomicInteger;

import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;

import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.ProcessingException;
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
 * Tests requests over TLS. The server's certificate names {@code localhost} and {@code 127.0.0.1}.
 *
 * @author <a href="mailto:jperkins@ibm.com">James R. Perkins</a>
 */
@SelfSignedCert
@RestBootstrap(TlsTest.HelloResource.class)
@ExtendWith(LeakDetectionExtension.class)
public class TlsTest {
    @SslCert
    private SelfSignedCertificate certificate;

    @Test
    public void trustedContextSucceeds(final UriBuilder uriBuilder) {
        try (Client client = EngineTestSupport.newClient(ClientBuilder.newBuilder()
                .sslContext(certificate.clientSslContext()))) {
            Assertions.assertEquals("https", uriBuilder.build().getScheme());
            Assertions.assertEquals("hello",
                    client.target(uriBuilder.path("hello").build()).request().get(String.class));
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void untrustedCertificateFails(final UriBuilder uriBuilder) {
        // The JDK default trust store does not trust the self-signed certificate
        try (Client client = EngineTestSupport.newClient()) {
            final ProcessingException e = Assertions.assertThrows(ProcessingException.class,
                    () -> client.target(uriBuilder.path("hello").build()).request().get(String.class));
            Assertions.assertInstanceOf(SSLException.class, e.getCause());
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void nameMismatchFails() throws Exception {
        // Trusted, but issued for wrong.example
        final AtomicInteger requests = new AtomicInteger();
        try (RawHttpServer server = new RawHttpServer(WrongHostnameCertificate.serverContext(), requestLine -> {
            requests.incrementAndGet();
            return "HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n";
        });
                Client client = EngineTestSupport.newClient(ClientBuilder.newBuilder()
                        .sslContext(WrongHostnameCertificate.trustingContext()))) {
            final ProcessingException e = Assertions.assertThrows(ProcessingException.class,
                    () -> client.target(server.uri("/")).request().get(String.class));
            Assertions.assertInstanceOf(SSLException.class, e.getCause());
            Assertions.assertEquals(0, requests.get(), "The request must not reach the server");
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void redirectFromHttpsToHttpIsNotFollowed() throws Exception {
        try (RawHttpServer cleartext = new RawHttpServer(
                requestLine -> "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok");
                RawHttpServer secure = new RawHttpServer(certificate.serverSslContext(),
                        requestLine -> "HTTP/1.1 302 Found\r\nLocation: " + cleartext.uri("/")
                                + "\r\nContent-Length: 0\r\n\r\n");
                Client client = EngineTestSupport.newClient(((ResteasyClientBuilder) ClientBuilder.newBuilder())
                        .setFollowRedirects(true)
                        .sslContext(certificate.clientSslContext()))) {
            try (Response response = client.target(secure.uri("/")).request().get()) {
                Assertions.assertEquals(302, response.getStatus());
                Assertions.assertEquals(cleartext.uri("/"), response.getHeaderString("Location"));
            }
            Assertions.assertEquals(0, cleartext.acceptedConnections());
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void uninitializedSslContextFailsWithItsCause(final UriBuilder uriBuilder) throws Exception {
        try (Client client = EngineTestSupport.newClient(ClientBuilder.newBuilder()
                .sslContext(SSLContext.getInstance("TLS")))) {
            final ProcessingException e = Assertions.assertThrows(ProcessingException.class,
                    () -> client.target(uriBuilder.path("hello").build()).request().get(String.class));
            Assertions.assertInstanceOf(IllegalStateException.class, e.getCause());
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void engineReturnsTheConfiguredSslContextAndVerifier() {
        final SSLContext context = certificate.clientSslContext();
        final HostnameVerifier verifier = (hostname, session) -> true;
        try (Client client = EngineTestSupport.newClient(ClientBuilder.newBuilder()
                .sslContext(context)
                .hostnameVerifier(verifier))) {
            final NettyClientHttpEngine engine = EngineTestSupport.engine(client);
            Assertions.assertSame(context, engine.getSslContext());
            Assertions.assertSame(verifier, engine.getHostnameVerifier());
        }
    }

    @Test
    public void engineReturnsTheTrustStoreContext() throws Exception {
        try (Client client = EngineTestSupport.newClient(ClientBuilder.newBuilder()
                .trustStore(certificate.clientTrustStore()))) {
            final SSLContext context = EngineTestSupport.engine(client).getSslContext();
            Assertions.assertNotNull(context);
            Assertions.assertNotSame(SSLContext.getDefault(), context);
        }
    }

    @Test
    public void engineReturnsTheDefaultsWhenNothingIsConfigured() throws Exception {
        // The provider has SSL contexts only for targets, so the engine does not ask it
        TestClientConfigProvider.sslContexts(uri -> {
            throw new IllegalStateException("The provider must not be asked for the engine's SSL context");
        });
        try (Client client = EngineTestSupport.newClient()) {
            final NettyClientHttpEngine engine = EngineTestSupport.engine(client);
            Assertions.assertSame(SSLContext.getDefault(), engine.getSslContext());
            Assertions.assertNull(engine.getHostnameVerifier());
        } finally {
            TestClientConfigProvider.sslContexts(null);
        }
    }

    @Path("/hello")
    public static class HelloResource {
        @GET
        public String hello() {
            return "hello";
        }
    }
}
