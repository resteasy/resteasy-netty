/*
 * Copyright The RESTEasy Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.resteasy.netty.client;

import java.util.concurrent.TimeUnit;

import jakarta.ws.rs.client.Client;
import jakarta.ws.rs.client.WebTarget;
import jakarta.ws.rs.core.Response;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Tests when a connection is returned to the pool, against a {@link RawHttpServer} that keeps every connection open.
 * Each test counts the connections the server accepted, so a connection that should have been closed but was reused
 * shows as too few connections.
 *
 * @author <a href="mailto:jperkins@ibm.com">James R. Perkins</a>
 */
@ExtendWith(LeakDetectionExtension.class)
public class ConnectionReuseTest {
    private static final int REQUESTS = 3;
    private static final String OK = "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: 2\r\n\r\nok";

    @Test
    public void keepAliveConnectionIsReused() throws Exception {
        try (RawHttpServer server = new RawHttpServer(requestLine -> OK);
                Client client = EngineTestSupport.newClient()) {
            final WebTarget target = client.target(server.uri("/"));
            for (int i = 0; i < REQUESTS; i++) {
                Assertions.assertEquals("ok", target.request().get(String.class), "Request " + i);
            }
            EngineTestSupport.assertNoActiveExchanges(client);
            Assertions.assertEquals(1, server.acceptedConnections());
            Assertions.assertEquals(1, EngineTestSupport.pool(client).openConnections());
        }
    }

    @Test
    public void responseConnectionCloseIsNotReused() throws Exception {
        final String response = "HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Type: text/plain\r\n"
                + "Content-Length: 2\r\n\r\nok";
        try (RawHttpServer server = new RawHttpServer(requestLine -> response);
                Client client = EngineTestSupport.newClient()) {
            assertNewConnectionPerRequest(server, client);
        }
    }

    @Test
    public void requestConnectionCloseIsNotReused() throws Exception {
        try (RawHttpServer server = new RawHttpServer(requestLine -> OK);
                Client client = EngineTestSupport.newClient()) {
            final WebTarget target = client.target(server.uri("/"));
            for (int i = 0; i < REQUESTS; i++) {
                Assertions.assertEquals("ok", target.request().header("Connection", "close").get(String.class),
                        "Request " + i);
            }
            assertClosed(server, client);
        }
    }

    @Test
    public void http10ResponseWithoutKeepAliveIsNotReused() throws Exception {
        final String response = "HTTP/1.0 200 OK\r\nContent-Type: text/plain\r\nContent-Length: 2\r\n\r\nok";
        try (RawHttpServer server = new RawHttpServer(requestLine -> response);
                Client client = EngineTestSupport.newClient()) {
            assertNewConnectionPerRequest(server, client);
        }
    }

    @Test
    public void switchedConnectionIsNotReused() throws Exception {
        final String switched = "HTTP/1.1 101 Switching Protocols\r\nUpgrade: test\r\nConnection: Upgrade\r\n\r\n";
        try (RawHttpServer server = new RawHttpServer(
                requestLine -> requestLine.contains(" /switch ") ? switched : OK);
                Client client = EngineTestSupport.newClient()) {
            try (Response response = client.target(server.uri("/switch")).request().get()) {
                Assertions.assertEquals(101, response.getStatus());
            }
            EngineTestSupport.assertEventually(() -> EngineTestSupport.pool(client).openConnections() == 0,
                    () -> "Expected the switched connection to be closed");
            // A switched connection returned to the pool would never complete this request
            Assertions.assertEquals("ok", client.target(server.uri("/text")).request().async().get(String.class)
                    .get(10, TimeUnit.SECONDS));
            EngineTestSupport.assertNoActiveExchanges(client);
            Assertions.assertEquals(2, server.acceptedConnections());
        }
    }

    private static void assertNewConnectionPerRequest(final RawHttpServer server, final Client client) {
        final WebTarget target = client.target(server.uri("/"));
        for (int i = 0; i < REQUESTS; i++) {
            Assertions.assertEquals("ok", target.request().get(String.class), "Request " + i);
        }
        assertClosed(server, client);
    }

    private static void assertClosed(final RawHttpServer server, final Client client) {
        Assertions.assertEquals(REQUESTS, server.acceptedConnections(), "Expected a new connection for each request");
        EngineTestSupport.assertEventually(() -> EngineTestSupport.pool(client).openConnections() == 0,
                () -> "Expected every connection to be closed");
        EngineTestSupport.assertNoActiveExchanges(client);
    }
}
