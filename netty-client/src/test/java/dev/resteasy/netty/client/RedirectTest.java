/*
 * Copyright The RESTEasy Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.resteasy.netty.client;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import jakarta.ws.rs.GET;
import jakarta.ws.rs.HEAD;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.ProcessingException;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.client.Client;
import jakarta.ws.rs.client.ClientBuilder;
import jakarta.ws.rs.client.Entity;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriBuilder;
import jakarta.ws.rs.core.UriInfo;

import org.jboss.resteasy.client.jaxrs.ResteasyClientBuilder;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.resteasy.junit.extension.annotations.RestBootstrap;

/**
 * Tests following redirects: the method and entity sent next, the headers removed for another origin, the redirect
 * limit, and the connections of the redirect responses.
 *
 * @author <a href="mailto:jperkins@ibm.com">James R. Perkins</a>
 */
@RestBootstrap(RedirectTest.RedirectResource.class)
@ExtendWith(LeakDetectionExtension.class)
public class RedirectTest {

    @ParameterizedTest
    @ValueSource(ints = { 301, 302, 303 })
    public void postBecomesGet(final int status, final UriBuilder uriBuilder) {
        try (Client client = followRedirectsClient();
                Response response = client.target(move(uriBuilder, status))
                        .request().post(Entity.text("data"))) {
            Assertions.assertEquals(200, response.getStatus());
            // The entity is dropped with the headers that describe it
            Assertions.assertEquals("GET:null:null", response.readEntity(String.class));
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
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void putKeepsItsMethodAndEntityOn301(final UriBuilder uriBuilder) {
        try (Client client = followRedirectsClient();
                Response response = client.target(move(uriBuilder, 301))
                        .request().put(Entity.text("data"))) {
            Assertions.assertEquals("PUT:data", response.readEntity(String.class));
        }
    }

    @Test
    public void putBecomesGetOn303(final UriBuilder uriBuilder) {
        try (Client client = followRedirectsClient();
                Response response = client.target(move(uriBuilder, 303))
                        .request().put(Entity.text("data"))) {
            Assertions.assertEquals("GET:null:null", response.readEntity(String.class));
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
    public void fiveRedirectsAreFollowed(final UriBuilder uriBuilder) {
        try (Client client = followRedirectsClient()) {
            Assertions.assertEquals("done", client.target(hop(uriBuilder, 5)).request().get(String.class));
            EngineTestSupport.assertNoActiveExchanges(client);
            // Each redirect response has an empty body, so every hop reuses the one connection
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
    public void connectionIsReusedAfterASmallRedirectBody() throws Exception {
        try (RawHttpServer server = new RawHttpServer(requestLine -> requestLine.startsWith("GET /from ")
                ? "HTTP/1.1 302 Found\r\nLocation: /to\r\nContent-Type: text/plain\r\nContent-Length: 5\r\n\r\nmoved"
                : "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: 4\r\n\r\ndone");
                Client client = followRedirectsClient()) {
            Assertions.assertEquals("done", client.target(server.uri("/from")).request().get(String.class));
            EngineTestSupport.assertNoActiveExchanges(client);
            // The short body is read to its end, so the next request reuses the connection. The server never closes
            // a connection, so a second one would mean the client closed the first.
            Assertions.assertEquals(1, server.acceptedConnections());
        }
    }

    @Test
    public void redirectLimitIsConfigurable(final UriBuilder uriBuilder) {
        try (Client client = EngineTestSupport.newClient(((ResteasyClientBuilder) ClientBuilder.newBuilder())
                .setFollowRedirects(true).property(NettyClientProperties.MAX_REDIRECTS, 1))) {
            Assertions.assertEquals("done", client.target(hop(uriBuilder.clone(), 1)).request().get(String.class));
            Assertions.assertThrows(ProcessingException.class,
                    () -> client.target(hop(uriBuilder.clone(), 2)).request().get(String.class));
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void asyncRequestFollowsRedirects(final UriBuilder uriBuilder) throws Exception {
        try (Client client = followRedirectsClient()) {
            Assertions.assertEquals("done", client.target(hop(uriBuilder.clone(), 3)).request().async()
                    .get(String.class).get(10, TimeUnit.SECONDS));
            final Response response = client.target(hop(uriBuilder.clone(), 3)).request().rx().get()
                    .toCompletableFuture().get(10, TimeUnit.SECONDS);
            try (response) {
                Assertions.assertEquals("done", response.readEntity(String.class));
            }
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void redirectIsReturnedWhenNotFollowed(final UriBuilder uriBuilder) {
        try (Client client = EngineTestSupport.newClient()) {
            Assertions.assertFalse(EngineTestSupport.engine(client).isFollowRedirects());
            try (Response response = client.target(hop(uriBuilder.clone(), 1)).request().get()) {
                Assertions.assertEquals(302, response.getStatus());
                Assertions.assertTrue(response.getLocation().getPath().endsWith("/hop/0"),
                        () -> String.valueOf(response.getLocation()));
            }
            // Turned on for the engine after the client was built
            EngineTestSupport.engine(client).setFollowRedirects(true);
            Assertions.assertEquals("done", client.target(hop(uriBuilder.clone(), 1)).request().get(String.class));
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void crossOriginRedirectRemovesCredentials(final UriBuilder uriBuilder) {
        final URI base = uriBuilder.build();
        final String otherHost = "localhost".equals(base.getHost()) ? "127.0.0.1" : "localhost";
        final URI sameOrigin = UriBuilder.fromUri(base).path("headers").build();
        final URI crossOrigin = UriBuilder.fromUri(base).host(otherHost).path("headers").build();
        try (Client client = followRedirectsClient()) {
            Assertions.assertEquals("secret|session=1|kept", client.target(base).path("to")
                    .queryParam("location", sameOrigin).request().header("Authorization", "secret")
                    .header("Cookie", "session=1").header("Custom", "kept").get(String.class));
            Assertions.assertEquals("null|null|kept", client.target(base).path("to")
                    .queryParam("location", crossOrigin).request().header("Authorization", "secret")
                    .header("Cookie", "session=1").header("Custom", "kept").get(String.class));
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
    public void relativeLocationIsResolvedAgainstTheRequestUri() throws Exception {
        try (RawHttpServer server = new RawHttpServer(requestLine -> requestLine.startsWith("GET /a/x ")
                ? "HTTP/1.1 302 Found\r\nLocation: y?q=1\r\nContent-Length: 0\r\n\r\n"
                : "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: " + requestLine.length() + "\r\n\r\n"
                        + requestLine);
                Client client = followRedirectsClient()) {
            Assertions.assertEquals("GET /a/y?q=1 HTTP/1.1", client.target(server.uri("/a/x")).request()
                    .get(String.class));
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void invalidLocationFails() throws Exception {
        try (RawHttpServer server = new RawHttpServer(requestLine -> "HTTP/1.1 302 Found\r\nLocation: ftp://host/file"
                + "\r\nContent-Length: 0\r\n\r\n");
                Client client = followRedirectsClient()) {
            final ProcessingException e = Assertions.assertThrows(ProcessingException.class,
                    () -> client.target(server.uri("/")).request().get(String.class));
            Assertions.assertTrue(e.getMessage().contains("ftp://host/file"), e::getMessage);
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void stalledRedirectBodyTimesOut() throws Exception {
        // The body stops after 2 of its 10 bytes, and the redirect is never sent
        try (RawHttpServer server = new RawHttpServer(requestLine -> "HTTP/1.1 302 Found\r\nLocation: /next"
                + "\r\nContent-Length: 10\r\n\r\nxx");
                Client client = EngineTestSupport.newClient(((ResteasyClientBuilder) ClientBuilder.newBuilder())
                        .setFollowRedirects(true).readTimeout(500, TimeUnit.MILLISECONDS))) {
            final ProcessingException e = Assertions.assertTimeoutPreemptively(Duration.ofSeconds(10),
                    () -> Assertions.assertThrows(ProcessingException.class,
                            () -> client.target(server.uri("/")).request().get(String.class)));
            Assertions.assertInstanceOf(TimeoutException.class, e.getCause());
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void largeRedirectBodyIsDiscarded(final UriBuilder uriBuilder) {
        try (Client client = followRedirectsClient()) {
            Assertions.assertEquals("done", client.target(uriBuilder.path("large")).request().get(String.class));
            EngineTestSupport.assertNoActiveExchanges(client);
            // Draining the large body would cost more than a new connection, so its connection is closed
            EngineTestSupport.assertEventually(() -> EngineTestSupport.pool(client).openConnections() == 1,
                    () -> "Expected only the connection of the final response to stay open");
        }
    }

    private static Client followRedirectsClient() {
        return EngineTestSupport.newClient(((ResteasyClientBuilder) ClientBuilder.newBuilder())
                .setFollowRedirects(true));
    }

    private static URI move(final UriBuilder uriBuilder, final int status) {
        return uriBuilder.path("move/{status}").build(status);
    }

    private static URI hop(final UriBuilder uriBuilder, final int remaining) {
        return uriBuilder.path("hop/{remaining}").build(remaining);
    }

    @Path("/")
    public static class RedirectResource {
        @Context
        UriInfo uriInfo;

        @POST
        @Path("move/{status}")
        public Response movePost(@PathParam("status") final int status) {
            return moveToEcho(status);
        }

        @PUT
        @Path("move/{status}")
        public Response movePut(@PathParam("status") final int status) {
            return moveToEcho(status);
        }

        @HEAD
        @Path("move/{status}")
        public Response moveHead(@PathParam("status") final int status) {
            return moveToEcho(status);
        }

        @GET
        @Path("echo")
        public Response echoGet(@Context final HttpHeaders headers) {
            return Response.ok("GET:" + headers.getHeaderString(HttpHeaders.CONTENT_LENGTH) + ':'
                    + headers.getHeaderString(HttpHeaders.CONTENT_TYPE), MediaType.TEXT_PLAIN).build();
        }

        @HEAD
        @Path("echo")
        public Response echoHead() {
            return Response.ok().header("Method", "HEAD").build();
        }

        @POST
        @Path("echo")
        public Response echoPost(final byte[] entity) {
            return Response.ok("POST:" + new String(entity, StandardCharsets.UTF_8), MediaType.TEXT_PLAIN).build();
        }

        @PUT
        @Path("echo")
        public Response echoPut(final byte[] entity) {
            return Response.ok("PUT:" + new String(entity, StandardCharsets.UTF_8), MediaType.TEXT_PLAIN).build();
        }

        @GET
        @Path("hop/{remaining}")
        public Response hop(@PathParam("remaining") final int remaining) {
            if (remaining == 0) {
                return Response.ok("done", MediaType.TEXT_PLAIN).build();
            }
            return Response.status(302).location(uriInfo.getBaseUriBuilder().path("hop/{remaining}")
                    .build(remaining - 1)).build();
        }

        @GET
        @Path("to")
        public Response to(@QueryParam("location") final URI location) {
            return Response.status(302).location(location).build();
        }

        @GET
        @Path("headers")
        public Response headers(@Context final HttpHeaders headers) {
            return Response.ok(headers.getHeaderString(HttpHeaders.AUTHORIZATION) + '|'
                    + headers.getHeaderString(HttpHeaders.COOKIE) + '|' + headers.getHeaderString("Custom"),
                    MediaType.TEXT_PLAIN).build();
        }

        @GET
        @Path("nowhere")
        public Response nowhere() {
            return Response.status(302).build();
        }

        @GET
        @Path("large")
        public Response large() {
            return Response.status(302).location(uriInfo.getBaseUriBuilder().path("hop/0").build())
                    .entity("x".repeat(1024 * 1024)).type(MediaType.TEXT_PLAIN).build();
        }

        private Response moveToEcho(final int status) {
            return Response.status(status).location(uriInfo.getBaseUriBuilder().path("echo").build()).build();
        }
    }
}
