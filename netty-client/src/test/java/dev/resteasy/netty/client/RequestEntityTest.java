/*
 * Copyright The RESTEasy Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.resteasy.netty.client;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.ProcessingException;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.client.Client;
import jakarta.ws.rs.client.ClientBuilder;
import jakarta.ws.rs.client.Entity;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriBuilder;

import org.jboss.resteasy.client.jaxrs.internal.ClientInvocationBuilder;
import org.jboss.resteasy.spi.config.Options;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import dev.resteasy.junit.extension.annotations.RestBootstrap;

/**
 * Tests that request entities above the memory threshold are sent from a temp file, and that the temp file is
 * deleted when the exchange completes.
 *
 * @author <a href="mailto:jperkins@ibm.com">James R. Perkins</a>
 */
@RestBootstrap(RequestEntityTest.EntityResource.class)
@ExtendWith(LeakDetectionExtension.class)
public class RequestEntityTest {
    private static final String THRESHOLD_PROPERTY = "dev.resteasy.entity.memory.threshold";
    private static final String FILE_PREFIX = "resteasy-netty-client-entity-";
    private static final int ENTITY_SIZE = 512 * 1024;

    private static String previousThreshold;

    @BeforeAll
    public static void lowerThreshold() {
        previousThreshold = System.setProperty(THRESHOLD_PROPERTY, "1KB");
    }

    @AfterAll
    public static void restoreThreshold() {
        // Let the stalled resource finish, so the server can stop
        EntityResource.RELEASE.countDown();
        if (previousThreshold == null) {
            System.clearProperty(THRESHOLD_PROPERTY);
        } else {
            System.setProperty(THRESHOLD_PROPERTY, previousThreshold);
        }
    }

    @Test
    public void entityAboveThresholdArrivesIntact(final UriBuilder uriBuilder) throws IOException {
        final byte[] body = randomBytes();
        try (Client client = EngineTestSupport.newClient()) {
            try (Response response = client.target(uriBuilder.path("echo")).request()
                    .post(Entity.entity(body, MediaType.APPLICATION_OCTET_STREAM_TYPE))) {
                Assertions.assertEquals(200, response.getStatus());
                Assertions.assertEquals(String.valueOf(ENTITY_SIZE), response.getHeaderString("Request-Content-Length"));
                Assertions.assertTrue(Integer.parseInt(response.getHeaderString("Temp-Files")) > 0,
                        "Expected the entity to be buffered in a temp file");
                Assertions.assertArrayEquals(body, response.readEntity(byte[].class));
            }
            assertTempFilesDeleted();
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void tempFileIsDeletedAfterServerError(final UriBuilder uriBuilder) throws IOException {
        try (Client client = EngineTestSupport.newClient()) {
            try (Response response = client.target(uriBuilder.path("error")).request()
                    .post(Entity.entity(randomBytes(), MediaType.APPLICATION_OCTET_STREAM_TYPE))) {
                Assertions.assertEquals(500, response.getStatus());
            }
            assertTempFilesDeleted();
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void tempFileIsDeletedAfterReadTimeout(final UriBuilder uriBuilder) {
        try (Client client = EngineTestSupport.newClient(ClientBuilder.newBuilder()
                .readTimeout(500, TimeUnit.MILLISECONDS))) {
            final ProcessingException e = Assertions.assertThrows(ProcessingException.class,
                    () -> client.target(uriBuilder.path("stall")).request()
                            .post(Entity.entity(randomBytes(), MediaType.APPLICATION_OCTET_STREAM_TYPE)));
            Assertions.assertInstanceOf(TimeoutException.class, e.getCause());
            assertTempFilesDeleted();
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void chunkedEntityIsSentChunked(final UriBuilder uriBuilder) throws IOException {
        final byte[] body = randomBytes();
        try (Client client = EngineTestSupport.newClient()) {
            final ClientInvocationBuilder builder = (ClientInvocationBuilder) client.target(uriBuilder.path("echo"))
                    .request();
            builder.setChunked(true);
            try (Response response = builder.post(Entity.entity(body, MediaType.APPLICATION_OCTET_STREAM_TYPE))) {
                Assertions.assertEquals(200, response.getStatus());
                Assertions.assertEquals("chunked", response.getHeaderString("Request-Transfer-Encoding"));
                Assertions.assertEquals("none", response.getHeaderString("Request-Content-Length"));
                Assertions.assertArrayEquals(body, response.readEntity(byte[].class));
            }
            assertTempFilesDeleted();
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void smallChunkedEntityIsSentChunked(final UriBuilder uriBuilder) {
        try (Client client = EngineTestSupport.newClient()) {
            final ClientInvocationBuilder builder = (ClientInvocationBuilder) client.target(uriBuilder.path("echo"))
                    .request();
            builder.setChunked(true);
            try (Response response = builder.post(Entity.entity("small", MediaType.APPLICATION_OCTET_STREAM_TYPE))) {
                Assertions.assertEquals(200, response.getStatus());
                Assertions.assertEquals("chunked", response.getHeaderString("Request-Transfer-Encoding"));
                Assertions.assertEquals("0", response.getHeaderString("Temp-Files"));
                Assertions.assertEquals("small", response.readEntity(String.class));
            }
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    private static byte[] randomBytes() {
        final byte[] bytes = new byte[ENTITY_SIZE];
        new Random(42).nextBytes(bytes);
        return bytes;
    }

    private static void assertTempFilesDeleted() {
        EngineTestSupport.assertEventually(() -> countTempFiles() == 0,
                () -> "Expected the entity temp files to be deleted, found " + countTempFiles());
    }

    private static int countTempFiles() {
        final java.nio.file.Path dir = Options.ENTITY_TMP_DIR.getValue();
        int count = 0;
        try (DirectoryStream<java.nio.file.Path> files = Files.newDirectoryStream(dir, FILE_PREFIX + "*")) {
            for (java.nio.file.Path ignored : files) {
                count++;
            }
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        return count;
    }

    @Path("/")
    public static class EntityResource {
        static final CountDownLatch RELEASE = new CountDownLatch(1);

        @POST
        @Path("echo")
        @Consumes(MediaType.WILDCARD)
        @Produces(MediaType.APPLICATION_OCTET_STREAM)
        public Response echo(final byte[] body, @Context final HttpHeaders headers) {
            return withRequestInfo(Response.ok(body), headers).build();
        }

        @POST
        @Path("stall")
        @Consumes(MediaType.WILDCARD)
        public Response stall(final byte[] body) throws InterruptedException {
            // Delay the response head longer than the read timeout of the client
            RELEASE.await(5, TimeUnit.SECONDS);
            return Response.ok().build();
        }

        @POST
        @Path("error")
        @Consumes(MediaType.WILDCARD)
        public Response error(final byte[] body, @Context final HttpHeaders headers) {
            return withRequestInfo(Response.serverError(), headers).build();
        }

        private static Response.ResponseBuilder withRequestInfo(final Response.ResponseBuilder builder,
                final HttpHeaders headers) {
            // The server runs in the same JVM, so it can see whether the client buffered the entity in a temp file
            return builder
                    .header("Request-Content-Length", valueOrNone(headers.getHeaderString(HttpHeaders.CONTENT_LENGTH)))
                    .header("Request-Transfer-Encoding", valueOrNone(headers.getHeaderString("Transfer-Encoding")))
                    .header("Temp-Files", countTempFiles());
        }

        private static String valueOrNone(final String value) {
            return value == null ? "none" : value;
        }
    }
}
