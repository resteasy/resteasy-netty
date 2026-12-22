/*
 * Copyright The RESTEasy Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.resteasy.netty.client;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.PATCH;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.ProcessingException;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.client.Client;
import jakarta.ws.rs.client.ClientRequestFilter;
import jakarta.ws.rs.client.Entity;
import jakarta.ws.rs.client.WebTarget;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriBuilder;
import jakarta.ws.rs.sse.SseEventSource;

import org.jboss.resteasy.plugins.interceptors.GZIPDecodingInterceptor;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import dev.resteasy.junit.extension.annotations.RestBootstrap;

/**
 * Tests HTTP/1.1 round trips, request framing, raw {@code Content-Encoding}, and connection reuse.
 *
 * @author <a href="mailto:jperkins@ibm.com">James R. Perkins</a>
 */
@RestBootstrap(Http11BasicTest.EchoResource.class)
@ExtendWith(LeakDetectionExtension.class)
public class Http11BasicTest {
    private static final String GZIP_TEXT = "Hello from a gzip encoded response";
    private static final String NONE = "none";
    // One event, then the body stays open without an end
    private static final String ENDLESS_EVENTS = "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream;charset=UTF-8\r\n"
            + "Transfer-Encoding: chunked\r\n\r\nb\r\ndata: one\n\n\r\n";
    private static final String PORT_HEADER = "Client-Port";

    @Test
    public void requestWithoutEntityHasNoFramingHeaders(final UriBuilder uriBuilder) {
        try (Client client = EngineTestSupport.newClient()) {
            final WebTarget target = client.target(uriBuilder.path("framing"));
            for (String method : List.of("GET", "HEAD", "DELETE")) {
                try (Response response = target.request().method(method)) {
                    Assertions.assertEquals(200, response.getStatus(), method);
                    Assertions.assertEquals(NONE, response.getHeaderString("Request-Content-Length"), method);
                    Assertions.assertEquals(NONE, response.getHeaderString("Request-Transfer-Encoding"), method);
                }
            }
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void entityIsSentWithContentLength(final UriBuilder uriBuilder) {
        final byte[] body = new byte[64 * 1024];
        for (int i = 0; i < body.length; i++) {
            body[i] = (byte) (i % 251);
        }
        try (Client client = EngineTestSupport.newClient()) {
            final WebTarget target = client.target(uriBuilder.path("echo"));
            for (String method : List.of("POST", "PUT")) {
                try (Response response = target.request()
                        .method(method, Entity.entity(body, MediaType.APPLICATION_OCTET_STREAM_TYPE))) {
                    Assertions.assertEquals(200, response.getStatus(), method);
                    Assertions.assertEquals(String.valueOf(body.length),
                            response.getHeaderString("Request-Content-Length"), method);
                    Assertions.assertEquals(NONE, response.getHeaderString("Request-Transfer-Encoding"), method);
                    Assertions.assertArrayEquals(body, response.readEntity(byte[].class), method);
                }
            }
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void requestWithoutEntityHasZeroLengthForContentMethods(final UriBuilder uriBuilder) {
        try (Client client = EngineTestSupport.newClient()) {
            final WebTarget target = client.target(uriBuilder.path("framing"));
            for (String method : List.of("POST", "PUT", "PATCH")) {
                try (Response response = target.request().method(method)) {
                    Assertions.assertEquals(200, response.getStatus(), method);
                    Assertions.assertEquals("0", response.getHeaderString("Request-Content-Length"), method);
                    Assertions.assertEquals(NONE, response.getHeaderString("Request-Transfer-Encoding"), method);
                }
            }
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void deleteRoundTrip(final UriBuilder uriBuilder) {
        try (Client client = EngineTestSupport.newClient()) {
            Assertions.assertEquals("deleted", client.target(uriBuilder.path("framing")).request()
                    .delete(String.class));
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void gzipBodyIsNotDecoded(final UriBuilder uriBuilder) throws IOException {
        try (Client client = EngineTestSupport.newClient()) {
            try (Response response = client.target(uriBuilder.path("gzip")).request().get()) {
                Assertions.assertEquals(200, response.getStatus());
                Assertions.assertEquals("gzip", response.getHeaderString(HttpHeaders.CONTENT_ENCODING));
                Assertions.assertEquals(GZIP_TEXT, gunzip(response.readEntity(byte[].class)));
            }
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void gzipBodyIsDecodedByInterceptor(final UriBuilder uriBuilder) {
        try (Client client = EngineTestSupport.newClient()) {
            client.register(GZIPDecodingInterceptor.class);
            Assertions.assertEquals(GZIP_TEXT, client.target(uriBuilder.path("gzip")).request().get(String.class));
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void connectionIsReusedAfterFullRead(final UriBuilder uriBuilder) {
        try (Client client = EngineTestSupport.newClient()) {
            // The server reports the client's port, which is the same on every request only if the connection is reused
            final WebTarget target = client.target(uriBuilder.path("port"));
            final String port = target.request().get(String.class);
            for (int i = 0; i < 3; i++) {
                Assertions.assertEquals(port, target.request().get(String.class), "Request " + i);
            }
            EngineTestSupport.assertNoActiveExchanges(client);
            Assertions.assertEquals(1, EngineTestSupport.pool(client).openConnections());
        }
    }

    @Test
    public void nullHeaderValueIsSentEmpty(final UriBuilder uriBuilder) {
        try (Client client = EngineTestSupport.newClient()) {
            // request().header(name, null) removes the header, so only a filter can add a null value
            client.register((ClientRequestFilter) context -> {
                context.getHeaders().add("X-Null", null);
                context.getHeaders().add(HttpHeaders.HOST, null);
            });
            Assertions.assertEquals("[]", client.target(uriBuilder.clone().path("null-header")).request()
                    .get(String.class));
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void userAgentIsSentUnlessTheCallerSetsOne(final UriBuilder uriBuilder) {
        try (Client client = EngineTestSupport.newClient()) {
            final WebTarget target = client.target(uriBuilder.clone().path("user-agent"));
            Assertions.assertEquals("[RESTEasy-Netty-Client]", target.request().get(String.class));
            Assertions.assertEquals("[custom/1.0]", target.request().header(HttpHeaders.USER_AGENT, "custom/1.0")
                    .get(String.class));
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void connectionIsReusedAfterUnreadClose(final UriBuilder uriBuilder) {
        try (Client client = EngineTestSupport.newClient()) {
            final String port;
            // Closed without reading the body, which is below the high-water mark
            try (Response response = client.target(uriBuilder.clone().path("port-header")).request().get()) {
                Assertions.assertEquals(200, response.getStatus());
                port = response.getHeaderString(PORT_HEADER);
            }
            // Once the connection is back in the pool, whether the body had arrived or was drained
            EngineTestSupport.assertNoActiveExchanges(client);
            Assertions.assertEquals(port, client.target(uriBuilder.clone().path("port")).request().get(String.class),
                    "Expected the connection of the unread response to be reused");
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void connectionIsClosedAfterPartialRead(final UriBuilder uriBuilder) throws IOException {
        try (Client client = EngineTestSupport.newClient()) {
            try (Response response = client.target(uriBuilder.clone().path("large")).request().get()) {
                final InputStream in = response.readEntity(InputStream.class);
                Assertions.assertTrue(in.read(new byte[16]) > 0);
            }
            EngineTestSupport.assertEventually(() -> EngineTestSupport.pool(client).openConnections() == 0,
                    () -> "Expected the partially read connection to be closed");
            Assertions.assertEquals("ok", client.target(uriBuilder.clone().path("text")).request().get(String.class));
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void stalledUnreadBodyIsNotDrainedForever() throws IOException {
        // Sends 4 of the 100 bytes the response declares, then sends nothing more with the connection open
        try (RawHttpServer server = new RawHttpServer(requestLine -> requestLine.startsWith("GET /stall ")
                ? "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: 100\r\n\r\npart"
                : "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: 4\r\n\r\ndone");
                Client client = EngineTestSupport.newClient()) {
            final long start;
            try (Response response = client.target(server.uri("/stall")).request().get()) {
                Assertions.assertEquals(200, response.getStatus());
                start = System.nanoTime();
            }
            // No read timeout is set, so only the drain deadline ends the drain
            EngineTestSupport.assertNoActiveExchanges(client);
            Assertions.assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(5),
                    "Expected the drain to end at its deadline");
            Assertions.assertEquals("done", client.target(server.uri("/done")).request().get(String.class));
            Assertions.assertEquals(2, server.acceptedConnections(),
                    "Expected the stalled connection to be closed, not reused");
        }
    }

    @Test
    public void unreadBodyOfConnectionCloseResponseIsNotDrained() throws IOException {
        try (RawHttpServer server = new RawHttpServer(requestLine -> requestLine.startsWith("GET /stall ")
                ? "HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Type: text/plain\r\nContent-Length: 100\r\n\r\npart"
                : "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: 4\r\n\r\ndone");
                Client client = EngineTestSupport.newClient()) {
            final long start;
            try (Response response = client.target(server.uri("/stall")).request().get()) {
                Assertions.assertEquals(200, response.getStatus());
                start = System.nanoTime();
            }
            EngineTestSupport.assertNoActiveExchanges(client);
            // Well below the drain deadline, because the connection cannot be reused
            Assertions.assertTrue(System.nanoTime() - start < TimeUnit.MILLISECONDS.toNanos(500),
                    "Expected the connection to be closed without a drain");
            Assertions.assertEquals("done", client.target(server.uri("/done")).request().get(String.class));
        }
    }

    @Test
    public void closingAnEventSourceClosesTheConnection() throws Exception {
        try (RawHttpServer server = new RawHttpServer(requestLine -> ENDLESS_EVENTS);
                Client client = EngineTestSupport.newClient()) {
            final CountDownLatch received = new CountDownLatch(1);
            final long start;
            try (SseEventSource source = SseEventSource.target(client.target(server.uri("/events"))).build()) {
                source.register(event -> received.countDown());
                source.open();
                Assertions.assertTrue(received.await(10, TimeUnit.SECONDS), "Expected the first event");
                Assertions.assertEquals(1, server.openConnections());
                start = System.nanoTime();
            }
            assertClosedWithoutDrain(server, start);
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void closingAnEventStreamResponseClosesTheConnection() throws IOException {
        try (RawHttpServer server = new RawHttpServer(requestLine -> ENDLESS_EVENTS);
                Client client = EngineTestSupport.newClient()) {
            final long start;
            try (Response response = client.target(server.uri("/events")).request().get()) {
                Assertions.assertEquals(200, response.getStatus());
                Assertions.assertEquals(1, server.openConnections());
                start = System.nanoTime();
            }
            assertClosedWithoutDrain(server, start);
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void unsolicitedResponseClosesConnection() throws IOException {
        // A 408 with a body follows the complete response on the same connection, with the connection left open
        try (RawHttpServer server = new RawHttpServer(requestLine -> requestLine.startsWith("GET /first ")
                ? "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: 4\r\n\r\nbody"
                        + "HTTP/1.1 408 Request Timeout\r\nContent-Type: text/plain\r\nContent-Length: 7\r\n\r\ntimeout"
                : "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: 4\r\n\r\ndone");
                Client client = EngineTestSupport.newClient()) {
            try (Response response = client.target(server.uri("/first")).request().get()) {
                Assertions.assertEquals(200, response.getStatus());
                Assertions.assertEquals("body", response.readEntity(String.class));
            }
            EngineTestSupport.assertNoActiveExchanges(client);
            Assertions.assertEquals("done", client.target(server.uri("/done")).request().get(String.class));
            Assertions.assertEquals(2, server.acceptedConnections(),
                    "Expected the connection to be closed after the unexpected response, not reused");
        }
    }

    @Test
    public void unparsableDataAfterCompleteResponseIsNotPooled() throws IOException {
        // Data that is not an HTTP response follows the complete response, with the connection left open
        try (RawHttpServer server = new RawHttpServer(requestLine -> requestLine.startsWith("GET /first ")
                ? "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: 4\r\n\r\nbodygarbage\r\n\r\n"
                : "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: 4\r\n\r\ndone");
                Client client = EngineTestSupport.newClient()) {
            try (Response response = client.target(server.uri("/first")).request().get()) {
                Assertions.assertEquals(200, response.getStatus());
                Assertions.assertEquals("body", response.readEntity(String.class));
            }
            EngineTestSupport.assertNoActiveExchanges(client);
            // A pooled connection whose decoder has failed drops every later response, so this would wait forever
            final String done = Assertions.assertTimeoutPreemptively(Duration.ofSeconds(5),
                    () -> client.target(server.uri("/done")).request().get(String.class));
            Assertions.assertEquals("done", done);
            Assertions.assertEquals(2, server.acceptedConnections(),
                    "Expected the connection to be closed after the unparsable data, not reused");
        }
    }

    @Test
    public void unsupportedSchemeIsNotSentAsHttp() {
        try (Client client = EngineTestSupport.newClient()) {
            // A misspelled https, which would otherwise be sent in cleartext to port 1
            final ProcessingException e = Assertions.assertThrows(ProcessingException.class,
                    () -> client.target("htps://127.0.0.1:1/").request().get());
            Assertions.assertInstanceOf(IllegalArgumentException.class, e.getCause());
            Assertions.assertTrue(e.getCause().getMessage().contains("htps"), e.getCause()::getMessage);
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void invalidHeaderValueIsProcessingException(final UriBuilder uriBuilder) {
        try (Client client = EngineTestSupport.newClient()) {
            final WebTarget target = client.target(uriBuilder.path("text"));
            Assertions.assertThrows(ProcessingException.class,
                    () -> target.request().header("Invalid", "a\r\nb").get());
            final ExecutionException e = Assertions.assertThrows(ExecutionException.class,
                    () -> target.request().header("Invalid", "a\r\nb").async().get().get(10, TimeUnit.SECONDS));
            Assertions.assertInstanceOf(ProcessingException.class, e.getCause());
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void interruptedInvokeReleasesTheExchange(final UriBuilder uriBuilder) {
        try (Client client = EngineTestSupport.newClient()) {
            final WebTarget target = client.target(uriBuilder.path("text"));
            Thread.currentThread().interrupt();
            try {
                Assertions.assertThrows(ProcessingException.class, () -> target.request().get());
                Assertions.assertTrue(Thread.currentThread().isInterrupted(), "Expected the interrupt flag to be kept");
            } finally {
                Thread.interrupted();
            }
            EngineTestSupport.assertNoActiveExchanges(client);
            Assertions.assertEquals("ok", target.request().get(String.class));
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    private static byte[] gzip(final String text) {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(out)) {
            gzip.write(text.getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        return out.toByteArray();
    }

    private static String gunzip(final byte[] bytes) throws IOException {
        try (GZIPInputStream in = new GZIPInputStream(new ByteArrayInputStream(bytes))) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    // The limit is below the drain deadline of one second, with room for the close of an event source and the server
    // thread noticing the close on a slow machine
    private static void assertClosedWithoutDrain(final RawHttpServer server, final long start) {
        EngineTestSupport.assertEventually(() -> server.openConnections() == 0,
                () -> "Expected the server to see the connection close");
        Assertions.assertTrue(System.nanoTime() - start < TimeUnit.MILLISECONDS.toNanos(900),
                "Expected the connection to be closed without a drain");
    }

    @Path("/")
    public static class EchoResource {

        @GET
        @Path("null-header")
        @Produces(MediaType.TEXT_PLAIN)
        public String nullHeader(@Context final HttpServletRequest request) {
            final String value = request.getHeader("X-Null");
            return value == null ? NONE : '[' + value + ']';
        }

        @GET
        @Path("user-agent")
        @Produces(MediaType.TEXT_PLAIN)
        public String userAgent(@Context final HttpHeaders headers) {
            // The list shows a header that was sent twice
            return headers.getRequestHeader(HttpHeaders.USER_AGENT).toString();
        }

        @GET
        @Path("framing")
        @Produces(MediaType.TEXT_PLAIN)
        public Response framing(@Context final HttpHeaders headers) {
            return framingResponse("ok", headers);
        }

        @DELETE
        @Path("framing")
        @Produces(MediaType.TEXT_PLAIN)
        public Response delete(@Context final HttpHeaders headers) {
            return framingResponse("deleted", headers);
        }

        @POST
        @Path("framing")
        @Produces(MediaType.TEXT_PLAIN)
        public Response postFraming(@Context final HttpHeaders headers) {
            return framingResponse("ok", headers);
        }

        @PUT
        @Path("framing")
        @Produces(MediaType.TEXT_PLAIN)
        public Response putFraming(@Context final HttpHeaders headers) {
            return framingResponse("ok", headers);
        }

        @PATCH
        @Path("framing")
        @Produces(MediaType.TEXT_PLAIN)
        public Response patchFraming(@Context final HttpHeaders headers) {
            return framingResponse("ok", headers);
        }

        @POST
        @Path("echo")
        @Consumes(MediaType.WILDCARD)
        @Produces(MediaType.APPLICATION_OCTET_STREAM)
        public Response post(final byte[] body, @Context final HttpHeaders headers) {
            return framingResponse(body, headers);
        }

        @PUT
        @Path("echo")
        @Consumes(MediaType.WILDCARD)
        @Produces(MediaType.APPLICATION_OCTET_STREAM)
        public Response put(final byte[] body, @Context final HttpHeaders headers) {
            return framingResponse(body, headers);
        }

        @GET
        @Path("gzip")
        @Produces(MediaType.TEXT_PLAIN)
        public Response gzipped() {
            return Response.ok(gzip(GZIP_TEXT)).header(HttpHeaders.CONTENT_ENCODING, "gzip").build();
        }

        @GET
        @Path("text")
        @Produces(MediaType.TEXT_PLAIN)
        public String text() {
            return "ok";
        }

        @GET
        @Path("port")
        @Produces(MediaType.TEXT_PLAIN)
        public String port(@Context final HttpServletRequest request) {
            return String.valueOf(request.getRemotePort());
        }

        @GET
        @Path("port-header")
        @Produces(MediaType.APPLICATION_OCTET_STREAM)
        public Response portHeader(@Context final HttpServletRequest request) {
            return Response.ok(new byte[8 * 1024]).header(PORT_HEADER, request.getRemotePort()).build();
        }

        @GET
        @Path("large")
        @Produces(MediaType.APPLICATION_OCTET_STREAM)
        public byte[] large() {
            return new byte[1024 * 1024];
        }

        private static Response framingResponse(final Object entity, final HttpHeaders headers) {
            return Response.ok(entity)
                    .header("Request-Content-Length", valueOrNone(headers.getHeaderString(HttpHeaders.CONTENT_LENGTH)))
                    .header("Request-Transfer-Encoding", valueOrNone(headers.getHeaderString("Transfer-Encoding")))
                    .build();
        }

        private static String valueOrNone(final String value) {
            return value == null ? NONE : value;
        }
    }
}
