/*
 * Copyright The RESTEasy Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.resteasy.netty.client;

import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.ProcessingException;
import jakarta.ws.rs.client.Client;
import jakarta.ws.rs.client.ClientBuilder;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriBuilder;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import io.netty.handler.codec.TooLongFrameException;

import dev.resteasy.junit.extension.annotations.RestBootstrap;

/**
 * Tests that the response status line and header size limits are set per client.
 *
 * @author <a href="mailto:jperkins@ibm.com">James R. Perkins</a>
 */
@RestBootstrap(HeaderLimitTest.BigHeaderResource.class)
@ExtendWith(LeakDetectionExtension.class)
public class HeaderLimitTest {
    private static final int HEADER_LENGTH = 4096;

    @Test
    public void headerLimitIsPerClient(final UriBuilder uriBuilder) {
        try (Client limited = EngineTestSupport.newClient(ClientBuilder.newBuilder()
                .property(NettyClientProperties.MAX_HEADER_SIZE, 1024));
                Client unlimited = EngineTestSupport.newClient()) {
            final ProcessingException e = Assertions.assertThrows(ProcessingException.class,
                    () -> limited.target(uriBuilder.clone().path("big")).request().get(String.class));
            Assertions.assertInstanceOf(TooLongFrameException.class, e.getCause());
            assertConnectionClosed(limited);

            Assertions.assertEquals("ok", unlimited.target(uriBuilder.clone().path("big")).request()
                    .get(String.class));
            EngineTestSupport.assertNoActiveExchanges(unlimited);
        }
    }

    @Test
    public void statusLineLimitIsPerClient() throws Exception {
        final String response = "HTTP/1.1 200 " + "x".repeat(2048)
                + "\r\nContent-Type: text/plain\r\nContent-Length: 2\r\n\r\nok";
        try (RawHttpServer server = new RawHttpServer(requestLine -> response);
                Client limited = EngineTestSupport.newClient(ClientBuilder.newBuilder()
                        .property(NettyClientProperties.MAX_INITIAL_LINE_LENGTH, 1024));
                Client unlimited = EngineTestSupport.newClient(ClientBuilder.newBuilder()
                        .property(NettyClientProperties.MAX_INITIAL_LINE_LENGTH, 4096))) {
            final ProcessingException e = Assertions.assertThrows(ProcessingException.class,
                    () -> limited.target(server.uri("/")).request().get(String.class));
            Assertions.assertInstanceOf(TooLongFrameException.class, e.getCause());
            assertConnectionClosed(limited);

            Assertions.assertEquals("ok", unlimited.target(server.uri("/")).request().get(String.class));
            EngineTestSupport.assertNoActiveExchanges(unlimited);
        }
    }

    private static void assertConnectionClosed(final Client client) {
        EngineTestSupport.assertNoActiveExchanges(client);
        EngineTestSupport.assertEventually(() -> EngineTestSupport.pool(client).openConnections() == 0,
                () -> "Expected the connection to be closed after the response head was too large");
    }

    @Path("/")
    public static class BigHeaderResource {

        @GET
        @Path("big")
        public Response big() {
            return Response.ok("ok", "text/plain").header("Big", "x".repeat(HEADER_LENGTH)).build();
        }
    }
}
