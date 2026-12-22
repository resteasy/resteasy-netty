/*
 * Copyright The RESTEasy Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.resteasy.netty.client;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import jakarta.ws.rs.client.Client;
import jakarta.ws.rs.client.ClientBuilder;
import jakarta.ws.rs.client.Entity;
import jakarta.ws.rs.core.Response;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import dev.resteasy.junit.extension.annotations.SelfSignedCert;
import dev.resteasy.junit.extension.annotations.SslCert;
import dev.resteasy.junit.extension.api.SelfSignedCertificate;

/**
 * Tests the {@code Expect: 100-continue} cases of {@link ExpectContinueTest} on HTTP/2. These tests use
 * {@link Http2TestServer}, because Undertow sends {@code 100 Continue} itself.
 *
 * @author <a href="mailto:jperkins@ibm.com">James R. Perkins</a>
 */
@SelfSignedCert
@ExtendWith(LeakDetectionExtension.class)
public class Http2ExpectContinueTest {
    @SslCert
    private SelfSignedCertificate certificate;

    @Test
    public void entityIsSentAfter100Continue() throws Exception {
        final CompletableFuture<Integer> early = new CompletableFuture<>();
        try (Http2TestServer server = new Http2TestServer(certificate.serverSslContext(), request -> {
            // Shorter than the wait for 100 Continue, so the client must still be waiting
            CompletableFuture.runAsync(() -> {
                early.complete(request.receivedBytes());
                request.sendContinue();
                request.body().thenAccept(request::respond);
            }, CompletableFuture.delayedExecutor(300, TimeUnit.MILLISECONDS));
        });
                Client client = newClient(ClientBuilder.newBuilder())) {
            Assertions.assertEquals("hello", client.target(server.uri("/")).request().header("Expect", "100-Continue")
                    .post(Entity.text("hello"), String.class));
            Assertions.assertEquals(0, early.get(10, TimeUnit.SECONDS),
                    "The server received entity bytes before it sent 100 Continue");
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void entityIsNotSentAfterAnEarlyFinalResponse() throws Exception {
        final CompletableFuture<Http2TestServer.Request> received = new CompletableFuture<>();
        try (Http2TestServer server = new Http2TestServer(certificate.serverSslContext(), request -> {
            request.respondWithStatus(417);
            received.complete(request);
        });
                Client client = newClient(ClientBuilder.newBuilder())) {
            try (Response response = client.target(server.uri("/")).request().header("Expect", "100-continue")
                    .post(Entity.text("hello"))) {
                Assertions.assertEquals(417, response.getStatus());
            }
            // Longer than the wait for 100 Continue, so a timer that still fires would send the entity
            TimeUnit.MILLISECONDS.sleep(2000);
            Assertions.assertEquals(0, received.get(10, TimeUnit.SECONDS).receivedBytes());
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void entityIsSentAfterTheWaitWhenTheServerIgnoresExpect() throws Exception {
        final CompletableFuture<Long> waited = new CompletableFuture<>();
        try (Http2TestServer server = new Http2TestServer(certificate.serverSslContext(), request -> {
            final long start = System.nanoTime();
            request.body().thenAccept(body -> {
                waited.complete(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
                request.respond(body);
            });
        });
                Client client = newClient(ClientBuilder.newBuilder()
                        .property(NettyClientProperties.EXPECT_CONTINUE_TIMEOUT, 200))) {
            Assertions.assertEquals("hello", client.target(server.uri("/")).request().header("Expect", "100-continue")
                    .post(Entity.text("hello"), String.class));
            final long waitedMillis = waited.get(10, TimeUnit.SECONDS);
            Assertions.assertTrue(waitedMillis >= 100 && waitedMillis < 800,
                    () -> "The entity arrived after " + waitedMillis + " ms");
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    private Client newClient(final ClientBuilder builder) {
        return EngineTestSupport.newClient(builder.sslContext(certificate.clientSslContext()));
    }
}
