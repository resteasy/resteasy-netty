/*
 * Copyright The RESTEasy Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.resteasy.netty.client;

import java.net.URI;
import java.security.GeneralSecurityException;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import javax.net.ssl.TrustManagerFactory;

import jakarta.ws.rs.ProcessingException;
import jakarta.ws.rs.client.Client;
import jakarta.ws.rs.client.ClientBuilder;

import org.jboss.resteasy.client.jaxrs.ResteasyClientBuilder;
import org.jboss.resteasy.client.jaxrs.spi.ClientConfigException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import dev.resteasy.junit.extension.annotations.SelfSignedCert;
import dev.resteasy.junit.extension.annotations.SslCert;
import dev.resteasy.junit.extension.api.SelfSignedCertificate;

/**
 * Tests the SSL contexts a {@link org.jboss.resteasy.client.jaxrs.spi.ClientConfigProvider} returns per target, when
 * the client has no SSL context. The server's certificate names {@code localhost} and {@code 127.0.0.1}.
 *
 * @author <a href="mailto:jperkins@ibm.com">James R. Perkins</a>
 */
@SelfSignedCert
@ExtendWith(LeakDetectionExtension.class)
public class ClientConfigProviderTest {
    private static final String OK = "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: 2\r\n\r\nok";

    @SslCert
    private SelfSignedCertificate certificate;

    @AfterEach
    public void resetProvider() {
        TestClientConfigProvider.sslContexts(null);
    }

    @Test
    public void eachHostUsesItsContext() throws Exception {
        final SSLContext trusting = trustingContext();
        final SSLContext untrusting = untrustingContext();
        final List<URI> asked = new CopyOnWriteArrayList<>();
        TestClientConfigProvider.sslContexts(uri -> {
            asked.add(uri);
            return "localhost".equals(uri.getHost()) ? trusting : untrusting;
        });
        try (RawHttpServer server = new RawHttpServer(certificate.serverSslContext(), requestLine -> OK);
                Client client = EngineTestSupport.newClient()) {
            final String localhost = server.uri("/a").replace("127.0.0.1", "localhost");
            Assertions.assertEquals("ok", client.target(localhost).request().get(String.class));
            final ProcessingException e = Assertions.assertThrows(ProcessingException.class,
                    () -> client.target(server.uri("/a")).request().get(String.class));
            Assertions.assertInstanceOf(SSLException.class, e.getCause());
            EngineTestSupport.assertNoActiveExchanges(client);
            // The provider is asked for the origin of each target
            Assertions.assertEquals(List.of(URI.create(localhost.replace("/a", "")),
                    URI.create(server.uri(""))), asked);
        }
    }

    @Test
    public void sameContextSharesAConnection() throws Exception {
        final SSLContext context = trustingContext();
        TestClientConfigProvider.sslContexts(uri -> context);
        try (RawHttpServer server = new RawHttpServer(certificate.serverSslContext(), requestLine -> OK);
                Client client = EngineTestSupport.newClient()) {
            for (int i = 0; i < 2; i++) {
                Assertions.assertEquals("ok", client.target(server.uri("/" + i)).request().get(String.class));
                EngineTestSupport.assertNoActiveExchanges(client);
            }
            Assertions.assertEquals(1, server.acceptedConnections());
        }
    }

    @Test
    public void differentContextsNeverShareAConnection() throws Exception {
        // A new context instance for every request to the same origin
        TestClientConfigProvider.sslContexts(uri -> {
            try {
                return trustingContext();
            } catch (GeneralSecurityException e) {
                throw new IllegalStateException(e);
            }
        });
        try (RawHttpServer server = new RawHttpServer(certificate.serverSslContext(), requestLine -> OK);
                Client client = EngineTestSupport.newClient()) {
            for (int i = 0; i < 2; i++) {
                Assertions.assertEquals("ok", client.target(server.uri("/" + i)).request().get(String.class));
                EngineTestSupport.assertNoActiveExchanges(client);
            }
            Assertions.assertEquals(2, server.acceptedConnections());
        }
    }

    @Test
    public void httpsRedirectToAnotherHostAsksTheProviderOffTheEventLoop() throws Exception {
        final SSLContext context = trustingContext();
        final List<URI> asked = new CopyOnWriteArrayList<>();
        final List<String> threads = new CopyOnWriteArrayList<>();
        TestClientConfigProvider.sslContexts(uri -> {
            asked.add(uri);
            threads.add(Thread.currentThread().getName());
            return context;
        });
        try (RawHttpServer target = new RawHttpServer(certificate.serverSslContext(), requestLine -> OK);
                RawHttpServer origin = new RawHttpServer(certificate.serverSslContext(),
                        requestLine -> "HTTP/1.1 302 Found\r\nLocation: " + target.uri("/b")
                                + "\r\nContent-Length: 0\r\n\r\n");
                Client client = EngineTestSupport.newClient(((ResteasyClientBuilder) ClientBuilder.newBuilder())
                        .setFollowRedirects(true))) {
            final String start = origin.uri("/a").replace("127.0.0.1", "localhost");
            Assertions.assertEquals("ok", client.target(start).request().get(String.class));
            EngineTestSupport.assertNoActiveExchanges(client);
            Assertions.assertEquals(List.of(URI.create(start.replace("/a", "")), URI.create(target.uri(""))), asked);
            Assertions.assertFalse(threads.get(1).startsWith("resteasy-netty-client"),
                    () -> "The provider was asked for the redirect on an event loop thread: " + threads.get(1));
        }
    }

    @Test
    public void syncHttpsRedirectOnTheClientExecutorDoesNotDeadlock() throws Exception {
        final SSLContext context = trustingContext();
        final List<String> threads = new CopyOnWriteArrayList<>();
        TestClientConfigProvider.sslContexts(uri -> {
            threads.add(Thread.currentThread().getName());
            return context;
        });
        final ExecutorService single = Executors.newSingleThreadExecutor(task -> new Thread(task, "single-client"));
        try (RawHttpServer target = new RawHttpServer(certificate.serverSslContext(), requestLine -> OK);
                RawHttpServer origin = new RawHttpServer(certificate.serverSslContext(),
                        requestLine -> "HTTP/1.1 302 Found\r\nLocation: " + target.uri("/b")
                                + "\r\nContent-Length: 0\r\n\r\n");
                Client client = EngineTestSupport.newClient(((ResteasyClientBuilder) ClientBuilder.newBuilder()
                        .executorService(single)).setFollowRedirects(true))) {
            final String start = origin.uri("/a").replace("127.0.0.1", "localhost");
            // The only thread of the client executor makes the sync call, so a lookup queued on that executor would
            // wait for the call to end
            final Future<String> result = single.submit(() -> client.target(start).request().get(String.class));
            Assertions.assertEquals("ok", result.get(10, TimeUnit.SECONDS));
            Assertions.assertEquals(List.of("single-client", "single-client"), threads);
            EngineTestSupport.assertNoActiveExchanges(client);
        } finally {
            single.shutdownNow();
        }
    }

    @Test
    public void providerExceptionFailsTheRequest() throws Exception {
        final ClientConfigException failure = new ClientConfigException("no configuration");
        TestClientConfigProvider.sslContexts(uri -> {
            throw failure;
        });
        try (RawHttpServer server = new RawHttpServer(certificate.serverSslContext(), requestLine -> OK);
                Client client = EngineTestSupport.newClient()) {
            final ProcessingException e = Assertions.assertThrows(ProcessingException.class,
                    () -> client.target(server.uri("/")).request().get(String.class));
            Assertions.assertSame(failure, e.getCause());
            Assertions.assertEquals(0, server.acceptedConnections());
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void configuredContextIsUsedWithoutTheProvider() throws Exception {
        TestClientConfigProvider.sslContexts(uri -> {
            throw new IllegalStateException("The provider must not be asked when the client has an SSL context");
        });
        try (RawHttpServer server = new RawHttpServer(certificate.serverSslContext(), requestLine -> OK);
                Client client = EngineTestSupport.newClient(ClientBuilder.newBuilder()
                        .sslContext(certificate.clientSslContext()))) {
            Assertions.assertEquals("ok", client.target(server.uri("/")).request().get(String.class));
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

    private static SSLContext untrustingContext() throws GeneralSecurityException {
        final SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, null, null);
        return context;
    }
}
