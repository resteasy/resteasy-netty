/*
 * Copyright The RESTEasy Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.resteasy.netty.client;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import jakarta.ws.rs.ProcessingException;
import jakarta.ws.rs.client.Client;
import jakarta.ws.rs.client.ClientBuilder;
import jakarta.ws.rs.client.Entity;
import jakarta.ws.rs.core.Response;

import org.jboss.resteasy.client.jaxrs.ResteasyClientBuilder;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import io.netty.channel.ChannelFuture;
import io.netty.handler.codec.http2.Http2Error;
import io.netty.handler.codec.http2.Http2Settings;

import dev.resteasy.junit.extension.annotations.SelfSignedCert;
import dev.resteasy.junit.extension.annotations.SslCert;
import dev.resteasy.junit.extension.api.SelfSignedCertificate;

/**
 * Tests {@code GOAWAY}, {@code RST_STREAM} and other connection failures from an HTTP/2 server. These tests use
 * {@link Http2TestServer}, a Netty server, because the Undertow server cannot send those frames, close a connection, or
 * stop answering when a test chooses.
 *
 * @author <a href="mailto:jperkins@ibm.com">James R. Perkins</a>
 */
@SelfSignedCert
@ExtendWith(LeakDetectionExtension.class)
public class Http2GoAwayTest {
    @SslCert
    private SelfSignedCertificate certificate;

    @Test
    public void resetFailsOnlyThatRequest() throws Exception {
        try (Http2TestServer server = new Http2TestServer(certificate.serverSslContext(), request -> {
            if ("/reset".equals(request.path())) {
                request.reset(Http2Error.INTERNAL_ERROR);
            } else {
                request.respond("ok");
            }
        });
                Client client = newClient()) {
            final CompletableFuture<String> reset = client.target(server.uri("/reset")).request().rx()
                    .get(String.class).toCompletableFuture();
            final CompletableFuture<String> ok = client.target(server.uri("/ok")).request().rx()
                    .get(String.class).toCompletableFuture();
            Assertions.assertEquals("ok", ok.get(10, TimeUnit.SECONDS));
            final ExecutionException e = Assertions.assertThrows(ExecutionException.class,
                    () -> reset.get(10, TimeUnit.SECONDS));
            Assertions.assertInstanceOf(ProcessingException.class, e.getCause());
            Assertions.assertInstanceOf(IOException.class, e.getCause().getCause());
            // The reset stream did not close the connection, so a later request uses it
            Assertions.assertEquals("ok", client.target(server.uri("/ok")).request().get(String.class));
            Assertions.assertEquals(1, server.acceptedConnections());
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void noErrorResetAfterResponseKeepsTheResponse() throws Exception {
        // Above the read high-water mark, so the client pauses reading and the end of the body is still queued when
        // the reset arrives
        final String large = "a".repeat(512 * 1024);
        final CompletableFuture<Void> resetSent = new CompletableFuture<>();
        try (Http2TestServer server = new Http2TestServer(certificate.serverSslContext(), request -> {
            if ("/upload".equals(request.path())) {
                // Answers before the request body arrives, then asks the client to stop sending it, as RFC 9113
                // section 8.1 allows
                request.respond(large).addListener(written -> request.reset(Http2Error.NO_ERROR)
                        .addListener(reset -> {
                            if (reset.isSuccess()) {
                                resetSent.complete(null);
                            } else {
                                resetSent.completeExceptionally(reset.cause());
                            }
                        }));
            } else {
                // Written after the reset on the same connection, so the client reads the reset first
                resetSent.whenComplete((ignored, error) -> request.respond("ok"));
            }
        });
                // A stream window that holds the whole body, so the server sends all of it before the reset
                Client client = EngineTestSupport.newClient(ClientBuilder.newBuilder()
                        .sslContext(certificate.clientSslContext())
                        .property(NettyClientProperties.HTTP2_STREAM_WINDOW_SIZE, 1024 * 1024))) {
            try (Response response = client.target(server.uri("/upload")).request()
                    .header("Expect", "100-continue")
                    .post(Entity.text("request body"))) {
                Assertions.assertEquals(200, response.getStatus());
                Assertions.assertEquals("ok", client.target(server.uri("/ok")).request().get(String.class));
                resetSent.get(10, TimeUnit.SECONDS);
                Assertions.assertEquals(large, response.readEntity(String.class));
            }
            Assertions.assertEquals(1, server.acceptedConnections());
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void refusedStreamIsSentAgain() throws Exception {
        final AtomicInteger received = new AtomicInteger();
        try (Http2TestServer server = new Http2TestServer(certificate.serverSslContext(), request -> {
            if (received.incrementAndGet() == 1) {
                request.reset(Http2Error.REFUSED_STREAM);
            } else {
                request.respond(request.path());
            }
        });
                Client client = newClient()) {
            // POST, because a refused stream is sent again whatever its method
            Assertions.assertEquals("/refused",
                    client.target(server.uri("/refused")).request().post(Entity.text("a"), String.class));
            final List<String> requests = server.requests();
            Assertions.assertEquals(List.of("1:/refused", "1:/refused"), requests,
                    () -> "The server received " + requests);
            Assertions.assertEquals(1, server.acceptedConnections());
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void refusedStreamIsSentOnlyOnce() throws Exception {
        try (Http2TestServer server = new Http2TestServer(certificate.serverSslContext(),
                request -> request.reset(Http2Error.REFUSED_STREAM));
                Client client = newClient()) {
            final ProcessingException e = Assertions.assertThrows(ProcessingException.class,
                    () -> client.target(server.uri("/refused")).request().get(String.class));
            Assertions.assertInstanceOf(IOException.class, e.getCause());
            Assertions.assertEquals(2, server.requests().size(), () -> "The server received " + server.requests());
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void streamAboveTheLastStreamIdIsSentAgain() throws Exception {
        final List<Http2TestServer.Request> firstConnection = new CopyOnWriteArrayList<>();
        try (Http2TestServer server = new Http2TestServer(certificate.serverSslContext(), request -> {
            if (request.connection() > 1) {
                request.respond(request.path());
                return;
            }
            firstConnection.add(request);
            if (firstConnection.size() == 2) {
                // Processes the first stream only, so the second is above the last stream id
                final Http2TestServer.Request first = firstConnection.stream()
                        .min(Comparator.comparingInt(Http2TestServer.Request::streamId))
                        .orElseThrow();
                request.goAway(first.streamId());
                first.respond(first.path());
            }
        });
                Client client = newClient()) {
            // POST, because a request the server did not process is sent again whatever its method
            final CompletableFuture<String> a = client.target(server.uri("/a")).request().rx()
                    .post(Entity.text("a"), String.class).toCompletableFuture();
            final CompletableFuture<String> b = client.target(server.uri("/b")).request().rx()
                    .post(Entity.text("b"), String.class).toCompletableFuture();
            Assertions.assertEquals("/a", a.get(10, TimeUnit.SECONDS));
            Assertions.assertEquals("/b", b.get(10, TimeUnit.SECONDS));

            final List<String> requests = server.requests();
            Assertions.assertEquals(3, requests.size(), () -> "The server received " + requests);
            final List<String> resent = requests.stream().filter(request -> request.startsWith("2:")).toList();
            Assertions.assertEquals(1, resent.size(), () -> "The server received " + requests);
            Assertions.assertTrue(requests.contains("1:" + resent.get(0).substring(2)),
                    () -> "The request sent again was not sent on the first connection: " + requests);
            EngineTestSupport.assertNoActiveExchanges(client);
            EngineTestSupport.assertEventually(() -> EngineTestSupport.pool(client).openConnections() == 1,
                    () -> "The connection that received GOAWAY was not closed");
        }
    }

    @Test
    public void goAwayClosesTheConnectionAfterItsLastStream() throws Exception {
        final AtomicReference<Http2TestServer.Request> held = new AtomicReference<>();
        final CountDownLatch goAwaySent = new CountDownLatch(1);
        try (Http2TestServer server = new Http2TestServer(certificate.serverSslContext(), request -> {
            if ("/hold".equals(request.path())) {
                // Processes the held stream, and takes no new ones
                request.goAway(request.streamId());
                held.set(request);
                goAwaySent.countDown();
            } else {
                request.respond("next");
            }
        });
                Client client = newClient()) {
            final CompletableFuture<String> hold = client.target(server.uri("/hold")).request().rx()
                    .get(String.class).toCompletableFuture();
            Assertions.assertTrue(goAwaySent.await(10, TimeUnit.SECONDS));
            // Sent on a new connection, while the held stream keeps the first one open
            Assertions.assertEquals("next", client.target(server.uri("/next")).request().get(String.class));
            Assertions.assertEquals(2, server.acceptedConnections());
            Assertions.assertFalse(hold.isDone());

            held.get().respond("held");
            Assertions.assertEquals("held", hold.get(10, TimeUnit.SECONDS));
            EngineTestSupport.assertNoActiveExchanges(client);
            EngineTestSupport.assertEventually(() -> EngineTestSupport.pool(client).openConnections() == 1,
                    () -> "The connection that received GOAWAY was not closed after its last stream");
        }
    }

    @Test
    public void connectionAfterGoAwayDoesNotCountAgainstTheRouteLimit() throws Exception {
        final AtomicReference<Http2TestServer.Request> held = new AtomicReference<>();
        final CountDownLatch goAwaySent = new CountDownLatch(1);
        try (Http2TestServer server = new Http2TestServer(certificate.serverSslContext(), request -> {
            if ("/hold".equals(request.path())) {
                // Processes the held stream, and takes no new ones
                request.goAway(request.streamId());
                held.set(request);
                goAwaySent.countDown();
            } else {
                request.respond("next");
            }
        });
                // One connection for the route, so the next request needs the room of the connection after GOAWAY
                Client client = EngineTestSupport.newClient(((ResteasyClientBuilder) ClientBuilder.newBuilder())
                        .maxPooledPerRoute(1)
                        .connectionCheckoutTimeout(2, TimeUnit.SECONDS)
                        .sslContext(certificate.clientSslContext()))) {
            final CompletableFuture<String> hold = client.target(server.uri("/hold")).request().rx()
                    .get(String.class).toCompletableFuture();
            Assertions.assertTrue(goAwaySent.await(10, TimeUnit.SECONDS));
            Assertions.assertEquals("next", client.target(server.uri("/next")).request().get(String.class));
            Assertions.assertEquals(2, server.acceptedConnections());
            Assertions.assertFalse(hold.isDone());

            held.get().respond("held");
            Assertions.assertEquals("held", hold.get(10, TimeUnit.SECONDS));
            EngineTestSupport.assertNoActiveExchanges(client);
            EngineTestSupport.assertEventually(() -> EngineTestSupport.pool(client).openConnections() == 1,
                    () -> "The connection that received GOAWAY was not closed after its last stream");
        }
    }

    @Test
    public void settingsThatRaiseTheStreamLimitServeWaitingRequests() throws Exception {
        final AtomicReference<Http2TestServer.Request> held = new AtomicReference<>();
        final CompletableFuture<Void> raised = new CompletableFuture<>();
        try (Http2TestServer server = new Http2TestServer(certificate.serverSslContext(),
                Http2Settings.defaultSettings().maxConcurrentStreams(1), request -> {
                    if ("/hold".equals(request.path())) {
                        held.set(request);
                        // Raised only after the client has queued the next request
                        CompletableFuture.runAsync(() -> request.settings(Http2Settings.defaultSettings()
                                .maxConcurrentStreams(10)).addListener(written -> raised.complete(null)),
                                CompletableFuture.delayedExecutor(200, TimeUnit.MILLISECONDS));
                    } else {
                        request.respond("next");
                    }
                });
                // One connection for the route, carrying one stream until the server raises its limit
                Client client = EngineTestSupport.newClient(((ResteasyClientBuilder) ClientBuilder.newBuilder())
                        .maxPooledPerRoute(1)
                        .connectionCheckoutTimeout(2, TimeUnit.SECONDS)
                        .sslContext(certificate.clientSslContext()))) {
            final CompletableFuture<String> hold = client.target(server.uri("/hold")).request().rx()
                    .get(String.class).toCompletableFuture();
            EngineTestSupport.assertEventually(() -> held.get() != null,
                    () -> "Expected the first request to reach the server");
            Assertions.assertEquals("next", client.target(server.uri("/next")).request().get(String.class));
            raised.get(10, TimeUnit.SECONDS);
            Assertions.assertEquals(1, server.acceptedConnections());
            Assertions.assertFalse(hold.isDone());

            held.get().respond("held");
            Assertions.assertEquals("held", hold.get(10, TimeUnit.SECONDS));
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void goAwayUnderLoadThenCloseCompletesEveryRequest() throws Exception {
        final int count = 10;
        final List<Http2TestServer.Request> firstConnection = new CopyOnWriteArrayList<>();
        final List<String> processed = new CopyOnWriteArrayList<>();
        try (Http2TestServer server = new Http2TestServer(certificate.serverSslContext(), request -> {
            if (request.connection() > 1) {
                request.respond(request.path());
                return;
            }
            firstConnection.add(request);
            if (firstConnection.size() == count) {
                // Processes the lower half of the streams, then closes the connection, as servers do after GOAWAY
                final List<Http2TestServer.Request> sorted = firstConnection.stream()
                        .sorted(Comparator.comparingInt(Http2TestServer.Request::streamId))
                        .toList();
                final int lastStreamId = sorted.get(count / 2 - 1).streamId();
                request.goAway(lastStreamId);
                ChannelFuture last = null;
                for (Http2TestServer.Request answered : sorted.subList(0, count / 2)) {
                    processed.add(answered.path());
                    last = answered.respond(answered.path());
                }
                last.addListener(ignored -> request.closeConnection());
            }
        });
                Client client = newClient()) {
            final List<CompletableFuture<String>> responses = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                responses.add(client.target(server.uri("/load/" + i)).request().rx().get(String.class)
                        .toCompletableFuture());
            }
            for (int i = 0; i < count; i++) {
                Assertions.assertEquals("/load/" + i, responses.get(i).get(10, TimeUnit.SECONDS));
            }
            final List<String> requests = server.requests();
            final List<String> resent = requests.stream()
                    .filter(request -> !request.startsWith("1:"))
                    .map(request -> request.substring(request.indexOf(':') + 1))
                    .toList();
            Assertions.assertEquals(count / 2, resent.size(), () -> "The server received " + requests);
            Assertions.assertTrue(resent.stream().noneMatch(processed::contains),
                    () -> "A request the server processed was sent again: " + requests);
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void closedConnectionDoesNotResendItsStreams() throws Exception {
        final List<Http2TestServer.Request> firstConnection = new CopyOnWriteArrayList<>();
        try (Http2TestServer server = new Http2TestServer(certificate.serverSslContext(), request -> {
            if (request.connection() > 1) {
                request.respond(request.path());
                return;
            }
            firstConnection.add(request);
            if (firstConnection.size() == 2) {
                // Closes without GOAWAY, so the client cannot tell which requests were processed
                request.closeConnection();
            }
        });
                Client client = newClient()) {
            final CompletableFuture<String> a = client.target(server.uri("/a")).request().rx().get(String.class)
                    .toCompletableFuture();
            final CompletableFuture<String> b = client.target(server.uri("/b")).request().rx().get(String.class)
                    .toCompletableFuture();
            for (CompletableFuture<String> response : List.of(a, b)) {
                final ExecutionException e = Assertions.assertThrows(ExecutionException.class,
                        () -> response.get(10, TimeUnit.SECONDS));
                Assertions.assertInstanceOf(ProcessingException.class, e.getCause());
            }
            Assertions.assertEquals(List.of(), server.requests().stream()
                    .filter(request -> !request.startsWith("1:")).toList(),
                    "A GET on a closed HTTP/2 connection was sent again");
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void readTimeoutStopsNewStreamsOnTheConnection() throws Exception {
        try (Http2TestServer server = new Http2TestServer(certificate.serverSslContext(), request -> {
            // A stalled request gets no answer
            if (!"/stall".equals(request.path())) {
                request.respond("ok");
            }
        });
                Client client = EngineTestSupport.newClient(ClientBuilder.newBuilder()
                        .sslContext(certificate.clientSslContext())
                        .readTimeout(500, TimeUnit.MILLISECONDS))) {
            final ProcessingException e = Assertions.assertThrows(ProcessingException.class,
                    () -> client.target(server.uri("/stall")).request().get(String.class));
            Assertions.assertTrue(hasCause(e, TimeoutException.class), () -> "Expected a read timeout: " + e);
            Assertions.assertEquals("ok", client.target(server.uri("/ok")).request().get(String.class));
            Assertions.assertEquals(2, server.acceptedConnections(),
                    "The request after the read timeout did not use a new connection");
            EngineTestSupport.assertNoActiveExchanges(client);
            EngineTestSupport.assertEventually(() -> EngineTestSupport.pool(client).openConnections() == 1,
                    () -> "The connection with the read timeout was not closed");
        }
    }

    @Test
    public void connectionAfterReadTimeoutDoesNotCountAgainstTheRouteLimit() throws Exception {
        try (Http2TestServer server = new Http2TestServer(certificate.serverSslContext(), request -> {
            if ("/slow".equals(request.path())) {
                // The head only, so the stream stays open while the client waits for the body
                request.sendHead();
            } else if (!"/stall".equals(request.path())) {
                // A stalled request gets no answer
                request.respond("ok");
            }
        });
                // One connection for the route, so the next request needs the room of the connection with the read
                // timeout
                Client client = EngineTestSupport.newClient(((ResteasyClientBuilder) ClientBuilder.newBuilder())
                        .maxPooledPerRoute(1)
                        .connectionCheckoutTimeout(2, TimeUnit.SECONDS)
                        .readTimeout(500, TimeUnit.MILLISECONDS)
                        .sslContext(certificate.clientSslContext()))) {
            try (Response slow = client.target(server.uri("/slow")).request().get()) {
                Assertions.assertEquals(200, slow.getStatus());
                final ProcessingException e = Assertions.assertThrows(ProcessingException.class,
                        () -> client.target(server.uri("/stall")).request().get(String.class));
                Assertions.assertTrue(hasCause(e, TimeoutException.class), () -> "Expected a read timeout: " + e);
                // The open stream of /slow keeps the first connection open
                Assertions.assertEquals("ok", client.target(server.uri("/ok")).request().get(String.class));
                Assertions.assertEquals(2, server.acceptedConnections());
            }
            EngineTestSupport.assertNoActiveExchanges(client);
            EngineTestSupport.assertEventually(() -> EngineTestSupport.pool(client).openConnections() == 1,
                    () -> "The connection with the read timeout was not closed after its last stream");
        }
    }

    @Test
    public void serverWithoutSettingsFailsTheRequest() throws Exception {
        try (Http2TestServer server = new Http2TestServer(certificate.serverSslContext(), null, request -> {
        });
                Client client = timeoutClient()) {
            final ExecutionException e = Assertions.assertThrows(ExecutionException.class,
                    () -> client.target(server.uri("/")).request().rx().get(String.class).toCompletableFuture()
                            .get(10, TimeUnit.SECONDS));
            Assertions.assertTrue(hasCause(e, TimeoutException.class), () -> "Expected a settings timeout: " + e);
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void serverAllowingNoStreamsFailsTheRequest() throws Exception {
        try (Http2TestServer server = new Http2TestServer(certificate.serverSslContext(),
                Http2Settings.defaultSettings().maxConcurrentStreams(0), request -> request.respond("ok"));
                Client client = timeoutClient()) {
            final ExecutionException e = Assertions.assertThrows(ExecutionException.class,
                    () -> client.target(server.uri("/")).request().rx().get(String.class).toCompletableFuture()
                            .get(10, TimeUnit.SECONDS));
            Assertions.assertTrue(hasCause(e, TimeoutException.class), () -> "Expected a settings timeout: " + e);
            Assertions.assertEquals(List.of(), server.requests());
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    // The connect timeout also limits the wait for the server's HTTP/2 settings
    private Client timeoutClient() {
        return EngineTestSupport.newClient(ClientBuilder.newBuilder()
                .sslContext(certificate.clientSslContext())
                .connectTimeout(500, TimeUnit.MILLISECONDS));
    }

    private Client newClient() {
        return EngineTestSupport.newClient(ClientBuilder.newBuilder().sslContext(certificate.clientSslContext()));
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

}
