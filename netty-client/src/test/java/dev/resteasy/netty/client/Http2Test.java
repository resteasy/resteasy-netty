/*
 * Copyright The RESTEasy Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.resteasy.netty.client;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.client.Client;
import jakarta.ws.rs.client.ClientBuilder;
import jakarta.ws.rs.client.Entity;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriBuilder;

import org.jboss.resteasy.client.jaxrs.ResteasyClientBuilder;
import org.jboss.resteasy.client.jaxrs.internal.ClientInvocationBuilder;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import dev.resteasy.junit.extension.annotations.RestBootstrap;
import dev.resteasy.junit.extension.annotations.SelfSignedCert;
import dev.resteasy.junit.extension.annotations.SslCert;
import dev.resteasy.junit.extension.api.SelfSignedCertificate;

/**
 * Tests the protocol selected through ALPN, and the basic request cases on HTTP/2. The server offers {@code h2}, and
 * reports the protocol of each request in {@value Http2ServerSupport#PROTOCOL_HEADER}.
 *
 * @author <a href="mailto:jperkins@ibm.com">James R. Perkins</a>
 */
@SelfSignedCert
@RestBootstrap({ Http2Test.Http2Resource.class, Http2ServerSupport.ProtocolFilter.class })
@ExtendWith(LeakDetectionExtension.class)
public class Http2Test {
    private static final int LARGE_SIZE = 1024 * 1024;

    @SslCert
    private SelfSignedCertificate certificate;

    @Test
    public void serverSeesHttp2(final UriBuilder uriBuilder) {
        try (Client client = newClient()) {
            try (Response response = client.target(uriBuilder.path("text").build()).request().get()) {
                Assertions.assertEquals(200, response.getStatus());
                Assertions.assertEquals("hello", response.readEntity(String.class));
                Assertions.assertEquals("HTTP/2.0", response.getHeaderString(Http2ServerSupport.PROTOCOL_HEADER));
                Assertions.assertEquals("OK", response.getStatusInfo().getReasonPhrase());
            }
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void http1OnlyClientIsSeenAsHttp11(final UriBuilder uriBuilder) {
        try (Client client = EngineTestSupport.newClient(ClientBuilder.newBuilder()
                .sslContext(certificate.clientSslContext())
                .property(NettyClientProperties.HTTP1_ONLY, true))) {
            try (Response response = client.target(uriBuilder.path("text").build()).request().get()) {
                Assertions.assertEquals("hello", response.readEntity(String.class));
                Assertions.assertEquals("HTTP/1.1", response.getHeaderString(Http2ServerSupport.PROTOCOL_HEADER));
            }
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void tlsServerWithoutH2GetsHttp11() throws Exception {
        final AtomicReference<String> requestLine = new AtomicReference<>();
        // The JDK server socket selects no application protocol
        try (RawHttpServer server = new RawHttpServer(certificate.serverSslContext(), line -> {
            requestLine.set(line);
            return "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: 2\r\n\r\nok";
        });
                Client client = newClient()) {
            Assertions.assertEquals("ok", client.target(server.uri("/raw")).request().get(String.class));
            Assertions.assertEquals("GET /raw HTTP/1.1", requestLine.get());
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void postEchoesTheEntity(final UriBuilder uriBuilder) {
        try (Client client = newClient()) {
            final byte[] entity = "a request entity".getBytes(StandardCharsets.UTF_8);
            try (Response response = client.target(uriBuilder.path("echo").build()).request()
                    .post(Entity.entity(entity, MediaType.APPLICATION_OCTET_STREAM))) {
                Assertions.assertEquals(200, response.getStatus());
                Assertions.assertArrayEquals(entity, response.readEntity(byte[].class));
                Assertions.assertEquals("HTTP/2.0", response.getHeaderString(Http2ServerSupport.PROTOCOL_HEADER));
            }
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void chunkedEntityIsSentWithoutALength(final UriBuilder uriBuilder) {
        try (Client client = newClient()) {
            final byte[] entity = "a chunked request entity".getBytes(StandardCharsets.UTF_8);
            final ClientInvocationBuilder builder = (ClientInvocationBuilder) client
                    .target(uriBuilder.path("echo").build()).request();
            builder.setChunked(true);
            try (Response response = builder.post(Entity.entity(entity, MediaType.APPLICATION_OCTET_STREAM))) {
                Assertions.assertEquals(200, response.getStatus());
                Assertions.assertEquals("none", response.getHeaderString("Request-Content-Length"));
                Assertions.assertArrayEquals(entity, response.readEntity(byte[].class));
            }
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void headHasNoEntity(final UriBuilder uriBuilder) {
        try (Client client = newClient()) {
            try (Response response = client.target(uriBuilder.path("text").build()).request().head()) {
                Assertions.assertEquals(200, response.getStatus());
                Assertions.assertFalse(response.hasEntity());
                Assertions.assertEquals("HTTP/2.0", response.getHeaderString(Http2ServerSupport.PROTOCOL_HEADER));
            }
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void noContentHasNoEntity(final UriBuilder uriBuilder) {
        try (Client client = newClient()) {
            try (Response response = client.target(uriBuilder.path("empty").build()).request().get()) {
                Assertions.assertEquals(204, response.getStatus());
                Assertions.assertEquals("No Content", response.getStatusInfo().getReasonPhrase());
                Assertions.assertFalse(response.hasEntity());
            }
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void headersAreSentAndReceived(final UriBuilder uriBuilder) {
        try (Client client = newClient()) {
            try (Response response = client.target(uriBuilder.path("headers").build()).request()
                    .header("Test", "first")
                    .header("Test", "second")
                    .get()) {
                Assertions.assertEquals(200, response.getStatus());
                Assertions.assertEquals("first,second", response.getHeaderString("Echo"));
                // HTTP/2 header names arrive in lowercase, and are still found by their usual name
                Assertions.assertEquals("first,second", response.getHeaderString("echo"));
                // Only the headers the server sent, without the extension headers of the HTTP/2 conversion
                final Set<String> names = response.getStringHeaders().keySet();
                Assertions.assertTrue(names.stream().noneMatch(name -> name.startsWith("x-http2-")),
                        () -> "Unexpected HTTP/2 extension header in " + names);
            }
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void reasonPhraseIsStandardOrEmpty() throws Exception {
        try (Http2TestServer server = new Http2TestServer(certificate.serverSslContext(),
                request -> request.respondWithStatus(Integer.parseInt(request.path().substring(1))));
                Client client = newClient()) {
            try (Response response = client.target(server.uri("/404")).request().get()) {
                Assertions.assertEquals(404, response.getStatus());
                Assertions.assertEquals("Not Found", response.getStatusInfo().getReasonPhrase());
            }
            try (Response response = client.target(server.uri("/299")).request().get()) {
                Assertions.assertEquals(299, response.getStatus());
                Assertions.assertEquals("", response.getStatusInfo().getReasonPhrase());
            }
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void responseWithoutLengthHasNoTransferEncoding() throws Exception {
        try (Http2TestServer server = new Http2TestServer(certificate.serverSslContext(),
                request -> request.respondWithoutLength("streamed"));
                Client client = newClient()) {
            try (Response response = client.target(server.uri("/")).request().get()) {
                Assertions.assertEquals("streamed", response.readEntity(String.class));
                // HTTP/2 does not use Transfer-Encoding, so the server did not send one
                Assertions.assertNull(response.getHeaderString("Transfer-Encoding"));
            }
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void bodyLargerThanTheWindowIsReceived(final UriBuilder uriBuilder) {
        try (Client client = newClient()) {
            final byte[] body = client.target(uriBuilder.path("large").build()).request().get(byte[].class);
            Assertions.assertArrayEquals(Http2Resource.largeBody(), body);
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void sequentialRequestsShareTheConnection(final UriBuilder uriBuilder) {
        try (Client client = newClient()) {
            for (int i = 0; i < 3; i++) {
                Assertions.assertEquals("hello",
                        client.target(uriBuilder.clone().path("text").build()).request().get(String.class));
            }
            EngineTestSupport.assertNoActiveExchanges(client);
            Assertions.assertEquals(1, EngineTestSupport.pool(client).openConnections());
        }
    }

    @Test
    public void concurrentRequestsShareOneConnection(final UriBuilder uriBuilder) throws Exception {
        try (Client client = EngineTestSupport.newClient(poolBuilder())) {
            final Set<String> ports = sendConcurrently(client, uriBuilder.path("concurrent").build(), 10);
            Assertions.assertEquals(1, ports.size(), () -> "The server saw connections from the ports " + ports);
            EngineTestSupport.assertNoActiveExchanges(client);
            Assertions.assertEquals(1, EngineTestSupport.pool(client).openConnections());
        }
    }

    @Test
    public void localStreamLimitOpensMoreConnections(final UriBuilder uriBuilder) throws Exception {
        try (Client client = EngineTestSupport.newClient(poolBuilder()
                .property(NettyClientProperties.HTTP2_MAX_CONCURRENT_STREAMS, 2))) {
            final Set<String> ports = sendConcurrently(client, uriBuilder.path("concurrent").build(), 10);
            Assertions.assertEquals(5, ports.size(), () -> "The server saw connections from the ports " + ports);
            EngineTestSupport.assertNoActiveExchanges(client);
            Assertions.assertEquals(5, EngineTestSupport.pool(client).openConnections());
        }
    }

    private ResteasyClientBuilder poolBuilder() {
        return ((ResteasyClientBuilder) ClientBuilder.newBuilder())
                .connectionPoolSize(20)
                .maxPooledPerRoute(20)
                .sslContext(certificate.clientSslContext());
    }

    private Client newClient() {
        return EngineTestSupport.newClient(ClientBuilder.newBuilder().sslContext(certificate.clientSslContext()));
    }

    // Sends the requests at the same time, and returns the client ports the server saw them from
    private static Set<String> sendConcurrently(final Client client, final URI uri, final int count)
            throws Exception {
        Http2Resource.arrivals = new CountDownLatch(count);
        final List<CompletableFuture<String>> responses = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            responses.add(client.target(uri).request().rx().get(String.class).toCompletableFuture());
        }
        final Set<String> ports = new HashSet<>();
        for (CompletableFuture<String> response : responses) {
            ports.add(response.get(20, TimeUnit.SECONDS));
        }
        return ports;
    }

    @Path("/")
    public static class Http2Resource {
        static volatile CountDownLatch arrivals;

        @GET
        @Path("text")
        @Produces(MediaType.TEXT_PLAIN)
        public String text() {
            return "hello";
        }

        @POST
        @Path("echo")
        @Consumes(MediaType.WILDCARD)
        @Produces(MediaType.APPLICATION_OCTET_STREAM)
        public Response echo(final byte[] entity, @HeaderParam("Content-Length") final String length) {
            return Response.ok(entity).header("Request-Content-Length", length == null ? "none" : length).build();
        }

        @GET
        @Path("empty")
        public Response empty() {
            return Response.noContent().build();
        }

        @GET
        @Path("headers")
        public Response headers(@HeaderParam("Test") final List<String> values) {
            return Response.ok().header("Echo", String.join(",", values)).build();
        }

        @GET
        @Path("concurrent")
        @Produces(MediaType.TEXT_PLAIN)
        public String concurrent(@Context final HttpServletRequest request) throws InterruptedException {
            final CountDownLatch latch = arrivals;
            latch.countDown();
            // Held until every request arrived, so they are all in flight at the same time
            latch.await(10, TimeUnit.SECONDS);
            return Integer.toString(request.getRemotePort());
        }

        @GET
        @Path("large")
        @Produces(MediaType.APPLICATION_OCTET_STREAM)
        public byte[] large() {
            return largeBody();
        }

        static byte[] largeBody() {
            final byte[] body = new byte[LARGE_SIZE];
            for (int i = 0; i < body.length; i++) {
                body[i] = (byte) (i % 251);
            }
            return body;
        }
    }
}
