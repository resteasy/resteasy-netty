/*
 * Copyright The RESTEasy Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.resteasy.netty.client;

import java.net.URI;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.concurrent.atomic.AtomicInteger;

import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSession;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.ProcessingException;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.SeBootstrap;
import jakarta.ws.rs.client.Client;
import jakarta.ws.rs.client.ClientBuilder;
import jakarta.ws.rs.core.MediaType;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.ExtensionContext;

import dev.resteasy.junit.extension.annotations.RequestPath;
import dev.resteasy.junit.extension.annotations.RestBootstrap;
import dev.resteasy.junit.extension.annotations.RestResource;
import dev.resteasy.junit.extension.api.ConfigurationProvider;

/**
 * Tests {@link HostnameVerifier} support against an HTTPS server whose certificate is issued for {@code wrong.example},
 * so the standard {@code HTTPS} host name verification always fails.
 *
 * @author <a href="mailto:jperkins@ibm.com">James R. Perkins</a>
 */
@RestBootstrap(value = HostnameVerifierTest.HelloResource.class, configFactory = HostnameVerifierTest.WrongHostnameConfiguration.class)
@ExtendWith(LeakDetectionExtension.class)
public class HostnameVerifierTest {

    /**
     * Checks that a verifier which accepts the host name overrides the host name mismatch when the trust store is
     * configured on the builder.
     */
    @Test
    public void trustStoreWithAcceptingVerifier(@RestResource @RequestPath("hello") final URI uri) {
        try (Client client = EngineTestSupport.newClient(ClientBuilder.newBuilder()
                .trustStore(WrongHostnameCertificate.keyStore())
                .hostnameVerifier((hostname, session) -> true))) {
            Assertions.assertEquals("ok", client.target(uri).request().get(String.class));
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    /**
     * Checks that a verifier which accepts the host name overrides the host name mismatch when the user supplies an
     * {@link SSLContext} whose trust manager is not an {@link javax.net.ssl.X509ExtendedTrustManager}.
     */
    @Test
    public void sslContextWithAcceptingVerifier(@RestResource @RequestPath("hello") final URI uri) throws Exception {
        final SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, new TrustManager[] { new TrustAllManager() }, null);
        try (Client client = EngineTestSupport.newClient(ClientBuilder.newBuilder()
                .sslContext(context)
                .hostnameVerifier((hostname, session) -> true))) {
            Assertions.assertEquals("ok", client.target(uri).request().get(String.class));
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    /**
     * Checks that the verifier receives the host of the request URI and a session with the peer certificates.
     */
    @Test
    public void verifierReceivesHostAndPeerCertificates(@RestResource @RequestPath("hello") final URI uri) {
        final RecordingVerifier verifier = new RecordingVerifier(true);
        try (Client client = EngineTestSupport.newClient(ClientBuilder.newBuilder()
                .trustStore(WrongHostnameCertificate.keyStore())
                .hostnameVerifier(verifier))) {
            client.target(uri).request().get(String.class);
        }
        Assertions.assertEquals(uri.getHost(), verifier.host);
        Assertions.assertNotNull(verifier.peerCertificates, "The session did not contain the peer certificates");
        Assertions.assertEquals(1, verifier.peerCertificates.length);
    }

    /**
     * Checks that a verifier which rejects the host name fails the request before the request is sent to the server.
     */
    @Test
    public void rejectingVerifierFailsBeforeRequestIsSent(@RestResource @RequestPath("hello") final URI uri) {
        final int invocations = HelloResource.INVOCATIONS.get();
        final RecordingVerifier verifier = new RecordingVerifier(false);
        try (Client client = EngineTestSupport.newClient(ClientBuilder.newBuilder()
                .trustStore(WrongHostnameCertificate.keyStore())
                .hostnameVerifier(verifier))) {
            final ProcessingException e = Assertions.assertThrows(ProcessingException.class,
                    () -> client.target(uri).request().get(String.class));
            Assertions.assertTrue(hasCause(e, SSLPeerUnverifiedException.class),
                    () -> "Expected an SSLPeerUnverifiedException as a cause of " + e);
            EngineTestSupport.assertNoActiveExchanges(client);
        }
        Assertions.assertEquals(uri.getHost(), verifier.host, "The verifier was not invoked");
        Assertions.assertEquals(invocations, HelloResource.INVOCATIONS.get(),
                "The request was sent to a host the verifier rejected");
    }

    /**
     * Checks at the socket that no request byte reaches a rejected host, and that the rejected connection is not
     * pooled, so the next request verifies a new connection.
     */
    @Test
    public void rejectedConnectionReceivesNoRequestAndIsNotPooled() throws Exception {
        final AtomicInteger requests = new AtomicInteger();
        final AtomicInteger verifications = new AtomicInteger();
        try (RawHttpServer server = new RawHttpServer(WrongHostnameCertificate.serverContext(), requestLine -> {
            requests.incrementAndGet();
            return "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: 2\r\n\r\nok";
        });
                Client client = EngineTestSupport.newClient(ClientBuilder.newBuilder()
                        .sslContext(WrongHostnameCertificate.trustingContext())
                        .hostnameVerifier((hostname, session) -> {
                            verifications.incrementAndGet();
                            return false;
                        }))) {
            for (int i = 0; i < 2; i++) {
                Assertions.assertThrows(ProcessingException.class,
                        () -> client.target(server.uri("/")).request().get(String.class));
            }
            Assertions.assertEquals(0, requests.get(), "A request reached a host the verifier rejected");
            Assertions.assertEquals(2, verifications.get());
            Assertions.assertEquals(2, server.acceptedConnections());
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    /**
     * Checks that a verifier which throws fails the request like one which rejects the host.
     */
    @Test
    public void throwingVerifierFailsBeforeRequestIsSent(@RestResource @RequestPath("hello") final URI uri) {
        final int invocations = HelloResource.INVOCATIONS.get();
        final IllegalStateException failure = new IllegalStateException("verifier failed");
        try (Client client = EngineTestSupport.newClient(ClientBuilder.newBuilder()
                .trustStore(WrongHostnameCertificate.keyStore())
                .hostnameVerifier((hostname, session) -> {
                    throw failure;
                }))) {
            final ProcessingException e = Assertions.assertThrows(ProcessingException.class,
                    () -> client.target(uri).request().get(String.class));
            Assertions.assertTrue(hasCause(e, SSLPeerUnverifiedException.class),
                    () -> "Expected an SSLPeerUnverifiedException as a cause of " + e);
            Assertions.assertTrue(hasCause(e, IllegalStateException.class),
                    () -> "Expected the verifier's exception as a cause of " + e);
            EngineTestSupport.assertNoActiveExchanges(client);
        }
        Assertions.assertEquals(invocations, HelloResource.INVOCATIONS.get(),
                "The request was sent to a host the verifier rejected");
    }

    /**
     * Checks that the standard {@code HTTPS} host name verification still applies when no verifier is set.
     */
    @Test
    public void noVerifierAppliesHttpsHostnameVerification(@RestResource @RequestPath("hello") final URI uri) {
        try (Client client = EngineTestSupport.newClient(ClientBuilder.newBuilder()
                .trustStore(WrongHostnameCertificate.keyStore()))) {
            final ProcessingException e = Assertions.assertThrows(ProcessingException.class,
                    () -> client.target(uri).request().get(String.class));
            Assertions.assertTrue(hasCause(e, CertificateException.class),
                    () -> "Expected a CertificateException as a cause of " + e);
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    private static boolean hasCause(final Throwable error, final Class<? extends Throwable> type) {
        Throwable current = error;
        while (current != null) {
            if (type.isInstance(current)) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    /**
     * Starts the server on HTTPS with the certificate issued for {@code wrong.example}.
     */
    public static class WrongHostnameConfiguration implements ConfigurationProvider {
        @Override
        public SeBootstrap.Configuration getConfiguration(final ExtensionContext context) {
            final SeBootstrap.Configuration.Builder builder = SeBootstrap.Configuration.builder()
                    .protocol("https")
                    .sslContext(WrongHostnameCertificate.serverContext());
            context.getConfigurationParameter("dev.resteasy.junit.extension.port", Integer::parseInt)
                    .ifPresent(builder::port);
            return builder.build();
        }
    }

    @Path("/hello")
    public static class HelloResource {
        static final AtomicInteger INVOCATIONS = new AtomicInteger();

        @GET
        @Produces(MediaType.TEXT_PLAIN)
        public String hello() {
            INVOCATIONS.incrementAndGet();
            return "ok";
        }
    }

    private static class RecordingVerifier implements HostnameVerifier {
        private final boolean accept;
        private volatile String host;
        private volatile Certificate[] peerCertificates;

        private RecordingVerifier(final boolean accept) {
            this.accept = accept;
        }

        @Override
        public boolean verify(final String hostname, final SSLSession session) {
            host = hostname;
            try {
                peerCertificates = session.getPeerCertificates();
            } catch (SSLPeerUnverifiedException e) {
                peerCertificates = null;
            }
            return accept;
        }
    }

    private static class TrustAllManager implements X509TrustManager {
        @Override
        public void checkClientTrusted(final X509Certificate[] chain, final String authType) {
        }

        @Override
        public void checkServerTrusted(final X509Certificate[] chain, final String authType) {
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return new X509Certificate[0];
        }
    }
}
