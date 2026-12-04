/*
 * Copyright The RESTEasy Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.resteasy.netty.client;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;

import jakarta.ws.rs.ProcessingException;
import jakarta.ws.rs.client.Client;
import jakarta.ws.rs.client.ClientBuilder;

import org.jboss.resteasy.client.jaxrs.ResteasyClientBuilder;
import org.jboss.resteasy.client.jaxrs.internal.ClientInvocation;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.resteasy.junit.extension.annotations.SelfSignedCert;
import dev.resteasy.junit.extension.annotations.SslCert;
import dev.resteasy.junit.extension.api.SelfSignedCertificate;
import dev.resteasy.netty.client.internal.ConnectionPool;

/**
 * Tests the total and per-route connection limits. The servers never close a connection and answer slowly, so the
 * number of connections they accept is the number the client opened.
 *
 * @author <a href="mailto:jperkins@ibm.com">James R. Perkins</a>
 */
@SelfSignedCert
@ExtendWith(LeakDetectionExtension.class)
public class PoolLimitsTest {
    private static final long RESPONSE_DELAY_MILLIS = 300;
    private static final String OK = "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: 2\r\n\r\nok";

    @SslCert
    private SelfSignedCertificate certificate;

    @ParameterizedTest
    @ValueSource(ints = { 1, 2 })
    public void totalLimitCapsOpenConnections(final int eventLoopThreads) throws Exception {
        try (RawHttpServer server = new RawHttpServer(slowOk(RESPONSE_DELAY_MILLIS));
                // The route limit is higher, so only the total limit applies
                Client client = EngineTestSupport.newClient(builder(eventLoopThreads).connectionPoolSize(2)
                        .maxPooledPerRoute(10))) {
            final List<CompletableFuture<String>> responses = List.of(get(client, server.uri("/1")),
                    get(client, server.uri("/2")), get(client, server.uri("/3")));
            for (CompletableFuture<String> response : responses) {
                Assertions.assertEquals("ok", response.get(10, TimeUnit.SECONDS));
            }
            // The third request waited for one of the two connections
            Assertions.assertEquals(2, server.acceptedConnections());
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = { 1, 2 })
    public void perRouteLimitQueuesOneRouteWhileAnotherProceeds(final int eventLoopThreads) throws Exception {
        // Route A is much slower, so its queued request is still waiting long after route B's request is done
        try (RawHttpServer routeA = new RawHttpServer(slowOk(1000));
                RawHttpServer routeB = new RawHttpServer(slowOk(RESPONSE_DELAY_MILLIS));
                Client client = EngineTestSupport.newClient(builder(eventLoopThreads).maxPooledPerRoute(1))) {
            final CompletableFuture<String> firstA = get(client, routeA.uri("/1"));
            final CompletableFuture<String> secondA = get(client, routeA.uri("/2"));
            final CompletableFuture<String> onlyB = get(client, routeB.uri("/1"));
            Assertions.assertEquals("ok", onlyB.get(10, TimeUnit.SECONDS));
            // Route B did not wait behind route A's queue
            Assertions.assertFalse(secondA.isDone(), "The queued request on route A finished before route B's");
            Assertions.assertEquals("ok", firstA.get(10, TimeUnit.SECONDS));
            Assertions.assertEquals("ok", secondA.get(10, TimeUnit.SECONDS));
            Assertions.assertEquals(1, routeA.acceptedConnections());
            Assertions.assertEquals(1, routeB.acceptedConnections());
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = { 1, 2 })
    public void totalLimitClosesAnIdleConnectionOfAnotherRoute(final int eventLoopThreads) throws Exception {
        try (RawHttpServer routeA = new RawHttpServer(slowOk(RESPONSE_DELAY_MILLIS));
                RawHttpServer routeB = new RawHttpServer(slowOk(RESPONSE_DELAY_MILLIS));
                Client client = EngineTestSupport.newClient(builder(eventLoopThreads).connectionPoolSize(1))) {
            Assertions.assertEquals("ok", get(client, routeA.uri("/")).get(10, TimeUnit.SECONDS));
            // Route A's idle connection holds the only room, so it is closed for route B
            Assertions.assertEquals("ok", get(client, routeB.uri("/")).get(10, TimeUnit.SECONDS));
            EngineTestSupport.assertEventually(() -> EngineTestSupport.pool(client).openConnections() == 1,
                    () -> "Expected only route B's connection to stay open");
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = { 1, 2 })
    public void releasedConnectionMakesRoomForAWaitingRoute(final int eventLoopThreads) throws Exception {
        try (RawHttpServer routeA = new RawHttpServer(slowOk(RESPONSE_DELAY_MILLIS));
                RawHttpServer routeB = new RawHttpServer(slowOk(RESPONSE_DELAY_MILLIS));
                Client client = EngineTestSupport.newClient(builder(eventLoopThreads).connectionPoolSize(1))) {
            final CompletableFuture<Long> onlyA = timed(get(client, routeA.uri("/")));
            EngineTestSupport.assertEventually(() -> EngineTestSupport.pool(client).activeExchanges() == 1,
                    () -> "Expected route A's request to hold the only connection");
            // Route B waits for room under the total limit while route A's request is in flight
            final CompletableFuture<Long> onlyB = timed(get(client, routeB.uri("/")));
            final long aFinished = onlyA.get(10, TimeUnit.SECONDS);
            final long bFinished = onlyB.get(10, TimeUnit.SECONDS);
            // Route A's connection was closed when it was released, instead of after the 30 second idle time
            final long bAfterAMillis = TimeUnit.NANOSECONDS.toMillis(bFinished - aFinished);
            Assertions.assertTrue(bAfterAMillis < 5_000, () -> "Route B finished " + bAfterAMillis + " ms after A");
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void connectionsAreNotPooledWithoutALimit() throws Exception {
        try (RawHttpServer server = new RawHttpServer(requestLine -> OK);
                Client client = EngineTestSupport.newClient(builder().connectionPoolSize(0))) {
            Assertions.assertEquals("ok", get(client, server.uri("/1")).get(10, TimeUnit.SECONDS));
            Assertions.assertEquals("ok", get(client, server.uri("/2")).get(10, TimeUnit.SECONDS));
            // Each request opened its own connection, which was closed after it
            Assertions.assertEquals(2, server.acceptedConnections());
            EngineTestSupport.assertEventually(() -> EngineTestSupport.pool(client).openConnections() == 0,
                    () -> "Expected the connections to be closed");
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void checkoutTimeoutFailsTheWaitingRequest() throws Exception {
        try (RawHttpServer server = new RawHttpServer(slowOk(RESPONSE_DELAY_MILLIS));
                Client client = EngineTestSupport.newClient(builder().connectionPoolSize(1)
                        .connectionCheckoutTimeout(100, TimeUnit.MILLISECONDS))) {
            final CompletableFuture<String> first = get(client, server.uri("/1"));
            EngineTestSupport.assertEventually(() -> EngineTestSupport.pool(client).activeExchanges() == 1,
                    () -> "Expected the first request to hold the only connection");
            final long start = System.nanoTime();
            final ProcessingException e = Assertions.assertThrows(ProcessingException.class,
                    () -> client.target(server.uri("/2")).request().get(String.class));
            final long waitedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            Assertions.assertInstanceOf(TimeoutException.class, e.getCause());
            // The wait ended at the checkout timeout, before the first request released the connection
            Assertions.assertTrue(waitedMillis >= 80 && waitedMillis < RESPONSE_DELAY_MILLIS,
                    () -> "The request failed after " + waitedMillis + " ms");
            Assertions.assertEquals("ok", first.get(10, TimeUnit.SECONDS));
            Assertions.assertEquals(0, EngineTestSupport.pool(client).waitingAcquires());
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void cancelledRequestStopsWaiting() throws Exception {
        try (RawHttpServer server = new RawHttpServer(slowOk(2000));
                Client client = EngineTestSupport.newClient(builder().connectionPoolSize(1))) {
            final CompletableFuture<String> first = get(client, server.uri("/1"));
            final CompletableFuture<String> second = EngineTestSupport.engine(client).submit(
                    (ClientInvocation) client.target(server.uri("/2")).request().buildGet(), false,
                    response -> response.readEntity(String.class), null);
            EngineTestSupport.assertEventually(() -> EngineTestSupport.pool(client).waitingAcquires() == 1,
                    () -> "Expected the second request to wait for the connection");
            Assertions.assertTrue(second.cancel(true));
            EngineTestSupport.assertEventually(() -> EngineTestSupport.pool(client).waitingAcquires() == 0,
                    () -> "Expected the cancelled request to stop waiting");
            Assertions.assertFalse(first.isDone(), "The wait must end before the connection is released");
            Assertions.assertEquals("ok", first.get(10, TimeUnit.SECONDS));
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void closingTheClientFailsTheWaitingRequest() throws Exception {
        try (RawHttpServer server = new RawHttpServer(slowOk(2000));
                Client client = EngineTestSupport.newClient(builder().connectionPoolSize(1))) {
            final CompletableFuture<String> first = get(client, server.uri("/1"));
            final CompletableFuture<String> second = get(client, server.uri("/2"));
            final ConnectionPool pool = EngineTestSupport.pool(client);
            EngineTestSupport.assertEventually(() -> pool.waitingAcquires() == 1,
                    () -> "Expected the second request to wait for the connection");
            client.close();
            final ExecutionException e = Assertions.assertThrows(ExecutionException.class,
                    () -> second.get(10, TimeUnit.SECONDS));
            Assertions.assertInstanceOf(ProcessingException.class, e.getCause());
            Assertions.assertThrows(ExecutionException.class, () -> first.get(10, TimeUnit.SECONDS));
            // The wait is removed on the event loop, after the request fails
            EngineTestSupport.assertEventually(() -> pool.waitingAcquires() == 0,
                    () -> "Expected the waiting request to leave the queue");
        }
    }

    @Test
    public void waitForPendingTlsConnectIsNotLimitedByTheCheckoutTimeout() throws Exception {
        // The first connection's TLS handshake waits for the server, so its connect stays pending
        try (RawHttpServer server = new RawHttpServer(certificate.serverSslContext(), requestLine -> OK)
                .delayFirstConnection(2000);
                Client client = EngineTestSupport.newClient(builder()
                        .connectionCheckoutTimeout(100, TimeUnit.MILLISECONDS)
                        .sslContext(certificate.clientSslContext()))) {
            final CompletableFuture<String> first = get(client, server.uri("/1"));
            EngineTestSupport.assertEventually(() -> server.acceptedConnections() == 1,
                    () -> "Expected the first connect to reach the server");
            // Waits for the pending connect, which may select HTTP/2. The route has room for another connection, so
            // the checkout timeout opens one instead of failing the request.
            Assertions.assertEquals("ok", get(client, server.uri("/2")).get(10, TimeUnit.SECONDS));
            Assertions.assertFalse(first.isDone(), "Expected the second request to finish before the delayed first");
            Assertions.assertEquals("ok", first.get(10, TimeUnit.SECONDS));
            Assertions.assertEquals(2, server.acceptedConnections());
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void idleConnectionIsClosedAfterTheIdleTime() throws Exception {
        try (RawHttpServer server = new RawHttpServer(requestLine -> OK);
                Client client = EngineTestSupport.newClient(builder().connectionTTL(200, TimeUnit.MILLISECONDS))) {
            final ConnectionPool pool = EngineTestSupport.pool(client);
            Assertions.assertEquals("ok", get(client, server.uri("/")).get(10, TimeUnit.SECONDS));
            final long idleSince = System.nanoTime();
            Assertions.assertEquals(1, pool.openConnections());
            EngineTestSupport.assertEventually(() -> pool.openConnections() == 0,
                    () -> "Expected the idle connection to be closed");
            final long closedAfterMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - idleSince);
            Assertions.assertTrue(closedAfterMillis >= 150, () -> "Closed after " + closedAfterMillis + " ms");
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    private static ResteasyClientBuilder builder() {
        return (ResteasyClientBuilder) ClientBuilder.newBuilder();
    }

    // With more than one thread, two routes are bound to different event loops
    private static ResteasyClientBuilder builder(final int eventLoopThreads) {
        return (ResteasyClientBuilder) builder().property(NettyClientProperties.EVENT_LOOP_THREADS, eventLoopThreads);
    }

    private static Function<String, String> slowOk(final long delayMillis) {
        return requestLine -> {
            try {
                Thread.sleep(delayMillis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return OK;
        };
    }

    private static CompletableFuture<String> get(final Client client, final String uri) {
        return client.target(uri).request().rx().get(String.class).toCompletableFuture();
    }

    private static CompletableFuture<Long> timed(final CompletableFuture<String> response) {
        return response.thenApply(ignored -> System.nanoTime());
    }
}
