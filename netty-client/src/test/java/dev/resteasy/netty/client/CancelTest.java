/*
 * Copyright The RESTEasy Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.resteasy.netty.client;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.util.Queue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.client.Client;
import jakarta.ws.rs.client.Entity;
import jakarta.ws.rs.client.InvocationCallback;
import jakarta.ws.rs.client.WebTarget;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.StreamingOutput;
import jakarta.ws.rs.core.UriBuilder;

import org.jboss.resteasy.client.jaxrs.internal.ClientInvocation;
import org.jboss.resteasy.spi.config.Options;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import dev.resteasy.junit.extension.annotations.RestBootstrap;

/**
 * Tests that cancelling the future returned by the engine aborts the exchange. The shared invocation layer does not
 * pass {@code cancel} on to the engine, so these tests call the engine directly.
 *
 * @author <a href="mailto:jperkins@ibm.com">James R. Perkins</a>
 */
@RestBootstrap(CancelTest.HangResource.class)
@ExtendWith(LeakDetectionExtension.class)
public class CancelTest {
    private static final String THRESHOLD_PROPERTY = "dev.resteasy.entity.memory.threshold";
    private static final String FILE_PREFIX = "resteasy-netty-client-entity-";

    private static String previousThreshold;

    @BeforeAll
    public static void lowerThreshold() {
        previousThreshold = System.setProperty(THRESHOLD_PROPERTY, "1KB");
    }

    @AfterAll
    public static void release() {
        // Let the hung resources finish, so the server can stop
        HangResource.RELEASE.countDown();
        if (previousThreshold == null) {
            System.clearProperty(THRESHOLD_PROPERTY);
        } else {
            System.setProperty(THRESHOLD_PROPERTY, previousThreshold);
        }
    }

    @BeforeEach
    public void resetArrival() {
        HangResource.arrived = new CountDownLatch(1);
    }

    @Test
    public void cancelFreesTheConnection(final UriBuilder uriBuilder) throws Exception {
        try (Client client = EngineTestSupport.newClient()) {
            final CompletableFuture<String> future = EngineTestSupport.engine(client)
                    .submit(invocation(client.target(uriBuilder.clone().path("hang")), null), false,
                            response -> response.readEntity(String.class), null);
            awaitArrival();
            Assertions.assertTrue(future.cancel(true));
            assertAborted(client);
            // The pool has no stuck slot, so the next request on the route succeeds
            Assertions.assertEquals("ok", client.target(uriBuilder.clone().path("ok")).request().get(String.class));
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void timeoutFreesTheConnection(final UriBuilder uriBuilder) throws Exception {
        try (Client client = EngineTestSupport.newClient()) {
            final CompletableFuture<String> future = EngineTestSupport.engine(client)
                    .submit(invocation(client.target(uriBuilder.clone().path("hang")), null), false,
                            response -> response.readEntity(String.class), null);
            awaitArrival();
            // Completes the same future exceptionally, without cancelling it
            future.orTimeout(100, TimeUnit.MILLISECONDS);
            final ExecutionException e = Assertions.assertThrows(ExecutionException.class,
                    () -> future.get(10, TimeUnit.SECONDS));
            Assertions.assertInstanceOf(TimeoutException.class, e.getCause());
            assertAborted(client);
            Assertions.assertEquals("ok", client.target(uriBuilder.clone().path("ok")).request().get(String.class));
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void cancelBeforeHeadDoesNotFailTheExtractionTask(final UriBuilder uriBuilder) throws Exception {
        final Queue<Throwable> uncaught = new ConcurrentLinkedQueue<>();
        final ExecutorService executor = Executors.newSingleThreadExecutor(task -> {
            final Thread thread = new Thread(task, "cancel-test-extraction");
            thread.setUncaughtExceptionHandler((t, e) -> uncaught.add(e));
            return thread;
        });
        try (Client client = EngineTestSupport.newClient()) {
            final CompletableFuture<String> future = EngineTestSupport.engine(client)
                    .submit(invocation(client.target(uriBuilder.clone().path("hang")), null), false,
                            response -> response.readEntity(String.class), executor);
            awaitArrival();
            Assertions.assertTrue(future.cancel(true));
            assertAborted(client);
        } finally {
            // Runs any extraction the cancel scheduled before checking what it threw
            executor.shutdown();
            Assertions.assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
        }
        Assertions.assertTrue(uncaught.isEmpty(), () -> "The extraction task threw " + uncaught);
    }

    @Test
    public void cancelFailsTheCallback(final UriBuilder uriBuilder) throws Exception {
        try (Client client = EngineTestSupport.newClient()) {
            final CompletableFuture<Throwable> failed = new CompletableFuture<>();
            final Future<String> future = EngineTestSupport.engine(client)
                    .submit(invocation(client.target(uriBuilder.clone().path("hang")), null), true,
                            new InvocationCallback<String>() {
                                @Override
                                public void completed(final String response) {
                                    failed.completeExceptionally(new AssertionError("Unexpected response " + response));
                                }

                                @Override
                                public void failed(final Throwable throwable) {
                                    failed.complete(throwable);
                                }
                            }, response -> response.readEntity(String.class));
            awaitArrival();
            Assertions.assertTrue(future.cancel(true));
            Assertions.assertInstanceOf(CancellationException.class, failed.get(10, TimeUnit.SECONDS));
            assertAborted(client);
        }
    }

    @Test
    public void cancelMidBodyFreesTheConnection(final UriBuilder uriBuilder) throws Exception {
        try (Client client = EngineTestSupport.newClient()) {
            final CountDownLatch extracting = new CountDownLatch(1);
            final CompletableFuture<String> future = EngineTestSupport.engine(client)
                    .submit(invocation(client.target(uriBuilder.clone().path("trickle")), null), false, response -> {
                        extracting.countDown();
                        return response.readEntity(String.class);
                    }, null);
            // The extractor runs once the head arrives, and blocks reading the rest of the body
            Assertions.assertTrue(extracting.await(10, TimeUnit.SECONDS), "Expected the response head to arrive");
            Assertions.assertTrue(future.cancel(true));
            assertAborted(client);
        }
    }

    @Test
    public void cancelDeletesTheEntityTempFile(final UriBuilder uriBuilder) throws Exception {
        try (Client client = EngineTestSupport.newClient()) {
            final Entity<byte[]> entity = Entity.entity(new byte[256 * 1024], MediaType.APPLICATION_OCTET_STREAM_TYPE);
            final CompletableFuture<String> future = EngineTestSupport.engine(client)
                    .submit(invocation(client.target(uriBuilder.clone().path("hang")), entity), false,
                            response -> response.readEntity(String.class), null);
            awaitArrival();
            Assertions.assertTrue(future.cancel(true));
            assertAborted(client);
            EngineTestSupport.assertEventually(() -> countTempFiles() == 0,
                    () -> "Expected the entity temp file to be deleted, found " + countTempFiles());
        }
    }

    private static ClientInvocation invocation(final WebTarget target, final Entity<?> entity) {
        return (ClientInvocation) (entity == null ? target.request().buildGet() : target.request().buildPost(entity));
    }

    private static void awaitArrival() throws InterruptedException {
        Assertions.assertTrue(HangResource.arrived.await(10, TimeUnit.SECONDS),
                "Expected the request to reach the server");
    }

    private static void assertAborted(final Client client) {
        EngineTestSupport.assertNoActiveExchanges(client);
        EngineTestSupport.assertEventually(() -> EngineTestSupport.pool(client).openConnections() == 0,
                () -> "Expected the cancelled connection to be closed");
    }

    private static int countTempFiles() {
        int count = 0;
        try (DirectoryStream<java.nio.file.Path> files = Files.newDirectoryStream(Options.ENTITY_TMP_DIR.getValue(),
                FILE_PREFIX + "*")) {
            for (java.nio.file.Path ignored : files) {
                count++;
            }
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        return count;
    }

    @Path("/")
    public static class HangResource {
        static final CountDownLatch RELEASE = new CountDownLatch(1);
        static volatile CountDownLatch arrived = new CountDownLatch(1);

        @GET
        @Path("hang")
        @Produces(MediaType.TEXT_PLAIN)
        public String hang() throws InterruptedException {
            arrived.countDown();
            // Longer than the tests wait for the exchange to end, so only a cancel can end it in time
            RELEASE.await(30, TimeUnit.SECONDS);
            return "late";
        }

        @POST
        @Path("hang")
        @Consumes(MediaType.WILDCARD)
        @Produces(MediaType.TEXT_PLAIN)
        public String hangPost(final byte[] body) throws InterruptedException {
            return hang();
        }

        @GET
        @Path("trickle")
        @Produces(MediaType.TEXT_PLAIN)
        public StreamingOutput trickle() {
            return out -> {
                out.write('x');
                out.flush();
                try {
                    RELEASE.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            };
        }

        @GET
        @Path("ok")
        @Produces(MediaType.TEXT_PLAIN)
        public String ok() {
            return "ok";
        }
    }
}
