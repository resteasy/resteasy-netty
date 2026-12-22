/*
 * Copyright The RESTEasy Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.resteasy.netty.client;

import java.net.URI;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import jakarta.ws.rs.ProcessingException;
import jakarta.ws.rs.client.Client;
import jakarta.ws.rs.client.Entity;
import jakarta.ws.rs.core.Response;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import dev.resteasy.netty.client.internal.ConnectionPool;
import dev.resteasy.netty.client.internal.ExchangeHandler;
import dev.resteasy.netty.client.internal.PooledConnection;
import dev.resteasy.netty.client.internal.Route;

/**
 * Tests the request sent again after a stale connection. The server answers the first request, then closes the
 * connection when the second request arrives on it, as a server does when it closes an idle connection while the
 * client sends on it.
 *
 * @author <a href="mailto:jperkins@ibm.com">James R. Perkins</a>
 */
@ExtendWith(LeakDetectionExtension.class)
public class StaleConnectionTest {
    private static final String OK = "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: 2\r\n\r\nok";

    @Test
    public void idempotentRequestIsSentAgainOnANewConnection() throws Exception {
        try (RawHttpServer server = new RawHttpServer(closeOnSecondRequest());
                Client client = EngineTestSupport.newClient()) {
            Assertions.assertEquals("ok", client.target(server.uri("/first")).request().get(String.class));
            // The first connection is back in the pool, so the next request reuses it
            EngineTestSupport.assertNoActiveExchanges(client);
            Assertions.assertEquals("ok", client.target(server.uri("/second")).request().get(String.class));
            Assertions.assertEquals(2, server.acceptedConnections());
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void nonIdempotentRequestFails() throws Exception {
        try (RawHttpServer server = new RawHttpServer(closeOnSecondRequest());
                Client client = EngineTestSupport.newClient()) {
            Assertions.assertEquals("ok", client.target(server.uri("/first")).request().get(String.class));
            EngineTestSupport.assertNoActiveExchanges(client);
            Assertions.assertThrows(ProcessingException.class, () -> {
                try (Response response = client.target(server.uri("/second")).request().post(Entity.text("x"))) {
                    response.getStatus();
                }
            });
            // Not sent again
            Assertions.assertEquals(1, server.acceptedConnections());
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void requestOnANewConnectionIsNotSentAgain() throws Exception {
        // Every connection closes without a response, and a new connection is not stale
        try (RawHttpServer server = new RawHttpServer(requestLine -> null);
                Client client = EngineTestSupport.newClient()) {
            Assertions.assertThrows(ProcessingException.class,
                    () -> client.target(server.uri("/")).request().get(String.class));
            Assertions.assertEquals(1, server.acceptedConnections());
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    // The requests are sent one at a time, so the second request is the one on the reused connection
    @Test
    public void closeInTheMiddleOfTheHeadersIsStale() throws Exception {
        final AtomicInteger requests = new AtomicInteger();
        try (RawHttpServer server = new RawHttpServer(
                requestLine -> requests.incrementAndGet() == 2 ? "HTTP/1.1 200 OK\r\nX-A: b" + RawHttpServer.THEN_CLOSE : OK);
                Client client = EngineTestSupport.newClient()) {
            Assertions.assertEquals("ok", client.target(server.uri("/first")).request().get(String.class));
            EngineTestSupport.assertNoActiveExchanges(client);
            Assertions.assertEquals("ok", client.target(server.uri("/second")).request().get(String.class));
            Assertions.assertEquals(2, server.acceptedConnections());
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void retryDoesNotUseAnotherIdleConnection() throws Exception {
        final CountDownLatch bothArrived = new CountDownLatch(2);
        final AtomicBoolean stale = new AtomicBoolean();
        try (RawHttpServer server = new RawHttpServer((connection, requestLine) -> {
            if (connection > 2) {
                return OK;
            }
            if (stale.get()) {
                // As if the server closed both idle connections while the client sent on one of them
                return null;
            }
            // Answers only once both requests arrived, so the client opens two connections
            bothArrived.countDown();
            try {
                bothArrived.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return OK;
        }); Client client = EngineTestSupport.newClient()) {
            final Future<String> first = client.target(server.uri("/a")).request().async().get(String.class);
            final Future<String> second = client.target(server.uri("/b")).request().async().get(String.class);
            Assertions.assertEquals("ok", first.get(10, TimeUnit.SECONDS));
            Assertions.assertEquals("ok", second.get(10, TimeUnit.SECONDS));
            EngineTestSupport.assertNoActiveExchanges(client);
            Assertions.assertEquals(2, server.acceptedConnections());
            stale.set(true);
            Assertions.assertEquals("ok", client.target(server.uri("/c")).request().get(String.class));
            Assertions.assertEquals(3, server.acceptedConnections());
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void connectionTornDownAfterItIsHandedOutIsReplaced() throws Exception {
        try (RawHttpServer server = new RawHttpServer(requestLine -> OK);
                Client client = EngineTestSupport.newClient()) {
            final ConnectionPool pool = EngineTestSupport.pool(client);
            final PooledConnection connection = pool.acquire(Route.of(URI.create(server.uri("/")))).get(10, TimeUnit.SECONDS);
            // What a close between the hand-out and the exchange leaves: the pipeline no longer has the exchange handler
            connection.channel().eventLoop()
                    .submit(() -> connection.channel().pipeline().remove(ExchangeHandler.class))
                    .get(10, TimeUnit.SECONDS);
            pool.release(connection);
            Assertions.assertEquals("ok", client.target(server.uri("/second")).request().async().get(String.class)
                    .get(10, TimeUnit.SECONDS));
            Assertions.assertEquals(2, server.acceptedConnections());
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    private static Function<String, String> closeOnSecondRequest() {
        final AtomicInteger requests = new AtomicInteger();
        return requestLine -> requests.incrementAndGet() == 2 ? null : OK;
    }
}
