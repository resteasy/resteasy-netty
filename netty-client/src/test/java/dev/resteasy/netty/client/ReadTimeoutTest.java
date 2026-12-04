/*
 * Copyright The RESTEasy Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.resteasy.netty.client;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.ProcessingException;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.client.Client;
import jakarta.ws.rs.client.ClientBuilder;
import jakarta.ws.rs.client.ResponseProcessingException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.StreamingOutput;
import jakarta.ws.rs.core.UriBuilder;

import org.jboss.resteasy.client.jaxrs.internal.ClientInvocation;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import dev.resteasy.junit.extension.annotations.RestBootstrap;

/**
 * Tests the read timeout against resources that delay the response head or stall in the body.
 *
 * @author <a href="mailto:jperkins@ibm.com">James R. Perkins</a>
 */
@RestBootstrap(ReadTimeoutTest.StallResource.class)
@ExtendWith(LeakDetectionExtension.class)
public class ReadTimeoutTest {
    private static final long READ_TIMEOUT = 500;

    @AfterAll
    public static void release() {
        // Let the stalled resources finish, so the server can stop
        StallResource.RELEASE.countDown();
    }

    @Test
    public void syncHeadTimeout(final UriBuilder uriBuilder) {
        try (Client client = newClient()) {
            final long start = System.nanoTime();
            final ProcessingException e = Assertions.assertThrows(ProcessingException.class,
                    () -> client.target(uriBuilder.path("stall/head")).request().get(String.class));
            assertTimedOut(start);
            Assertions.assertInstanceOf(TimeoutException.class, e.getCause());
            assertConnectionClosed(client);
        }
    }

    @Test
    public void asyncHeadTimeout(final UriBuilder uriBuilder) {
        try (Client client = newClient()) {
            final long start = System.nanoTime();
            final ExecutionException e = Assertions.assertThrows(ExecutionException.class,
                    () -> client.target(uriBuilder.path("stall/head")).request().async().get(String.class)
                            .get(10, TimeUnit.SECONDS));
            assertTimedOut(start);
            Assertions.assertInstanceOf(ProcessingException.class, e.getCause());
            Assertions.assertInstanceOf(TimeoutException.class, e.getCause().getCause());
            assertConnectionClosed(client);
        }
    }

    @Test
    public void slowChunksWithinTimeoutSucceed(final UriBuilder uriBuilder) throws Exception {
        try (Client client = newClient()) {
            Assertions.assertEquals("0123456", client.target(uriBuilder.clone().path("stall/slow")).request()
                    .get(String.class));
            // rx() receives the body before the reader runs, so the engine times the gaps itself
            Assertions.assertEquals("0123456", client.target(uriBuilder.clone().path("stall/slow")).request().rx()
                    .get(String.class).toCompletableFuture().get(10, TimeUnit.SECONDS));
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void stalledBodyReadTimesOut(final UriBuilder uriBuilder) throws IOException {
        try (Client client = newClient()) {
            try (Response response = client.target(uriBuilder.path("stall/body")).request().get()) {
                final InputStream in = response.readEntity(InputStream.class);
                Assertions.assertEquals('x', in.read());
                final long start = System.nanoTime();
                final IOException e = Assertions.assertThrows(IOException.class, in::read);
                assertTimedOut(start);
                Assertions.assertInstanceOf(TimeoutException.class, e.getCause());
            }
            assertConnectionClosed(client);
        }
    }

    @Test
    public void bufferedStalledBodyTimesOut(final UriBuilder uriBuilder) {
        try (Client client = newClient()) {
            final long start = System.nanoTime();
            final ExecutionException e = Assertions.assertThrows(ExecutionException.class,
                    () -> client.target(uriBuilder.path("stall/body")).request().rx().get(String.class)
                            .toCompletableFuture().get(10, TimeUnit.SECONDS));
            assertTimedOut(start);
            Assertions.assertInstanceOf(ProcessingException.class, e.getCause());
            Assertions.assertInstanceOf(TimeoutException.class, e.getCause().getCause());
            assertConnectionClosed(client);
        }
    }

    @Test
    public void bufferedStalledBodyFailsResponseResult(final UriBuilder uriBuilder) {
        try (Client client = newClient()) {
            // The extractor returns the Response without reading it, so only the engine can fail the result. The
            // shared layer never asks for a buffered Response, so this calls the engine directly.
            final ClientInvocation invocation = (ClientInvocation) client.target(uriBuilder.path("stall/body"))
                    .request().buildGet();
            final ExecutionException e = Assertions.assertThrows(ExecutionException.class,
                    () -> EngineTestSupport.engine(client).submit(invocation, true, response -> response, null)
                            .get(10, TimeUnit.SECONDS).close());
            Assertions.assertInstanceOf(ProcessingException.class, e.getCause());
            Assertions.assertInstanceOf(TimeoutException.class, e.getCause().getCause());
            assertConnectionClosed(client);
        }
    }

    @Test
    public void readEntityStalledBodyTimesOut(final UriBuilder uriBuilder) {
        try (Client client = newClient()) {
            try (Response response = client.target(uriBuilder.path("stall/body")).request().get()) {
                final long start = System.nanoTime();
                final ProcessingException e = Assertions.assertThrows(ProcessingException.class,
                        () -> response.readEntity(String.class));
                assertTimedOut(start);
                // The read throws an IOException, which the response wraps
                Assertions.assertFalse(e instanceof ResponseProcessingException, () -> "Unexpected wrapper " + e);
                Assertions.assertInstanceOf(IOException.class, e.getCause());
                Assertions.assertInstanceOf(TimeoutException.class, e.getCause().getCause());
            }
            assertConnectionClosed(client);
        }
    }

    @Test
    public void syncStalledBodyReadTimesOut(final UriBuilder uriBuilder) {
        try (Client client = newClient()) {
            final long start = System.nanoTime();
            final ProcessingException e = Assertions.assertThrows(ProcessingException.class,
                    () -> client.target(uriBuilder.path("stall/body")).request().get(String.class));
            assertTimedOut(start);
            // The read throws an IOException. The response wraps it in a ProcessingException, and the typed read
            // wraps that in a ResponseProcessingException.
            Assertions.assertInstanceOf(ResponseProcessingException.class, e);
            Assertions.assertInstanceOf(ProcessingException.class, e.getCause());
            Assertions.assertInstanceOf(IOException.class, e.getCause().getCause());
            Assertions.assertInstanceOf(TimeoutException.class, e.getCause().getCause().getCause());
            assertConnectionClosed(client);
        }
    }

    private static Client newClient() {
        return EngineTestSupport.newClient(ClientBuilder.newBuilder().readTimeout(READ_TIMEOUT, TimeUnit.MILLISECONDS));
    }

    private static void assertTimedOut(final long start) {
        final long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        // The resources stall for 5 seconds, so a timeout well before that came from the read timeout
        Assertions.assertTrue(elapsed >= READ_TIMEOUT - 50 && elapsed < 4000,
                () -> "Expected the read timeout after about " + READ_TIMEOUT + " ms, took " + elapsed + " ms");
    }

    private static void assertConnectionClosed(final Client client) {
        EngineTestSupport.assertNoActiveExchanges(client);
        EngineTestSupport.assertEventually(() -> EngineTestSupport.pool(client).openConnections() == 0,
                () -> "Expected the timed out connection to be closed");
    }

    @Path("/stall")
    public static class StallResource {
        static final CountDownLatch RELEASE = new CountDownLatch(1);

        @GET
        @Path("head")
        @Produces(MediaType.TEXT_PLAIN)
        public String head() throws InterruptedException {
            // Delay the response head longer than the read timeout of the client
            RELEASE.await(5, TimeUnit.SECONDS);
            return "ok";
        }

        @GET
        @Path("slow")
        @Produces(MediaType.TEXT_PLAIN)
        public StreamingOutput slow() {
            // Each chunk arrives within the read timeout, and all of them take longer than it
            return out -> {
                for (int i = 0; i < 7; i++) {
                    out.write(String.valueOf(i).getBytes(StandardCharsets.UTF_8));
                    out.flush();
                    sleep(200);
                }
            };
        }

        @GET
        @Path("body")
        @Produces(MediaType.TEXT_PLAIN)
        public StreamingOutput body() {
            return out -> {
                out.write('x');
                out.flush();
                try {
                    RELEASE.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            };
        }

        private static void sleep(final long millis) {
            try {
                Thread.sleep(millis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
