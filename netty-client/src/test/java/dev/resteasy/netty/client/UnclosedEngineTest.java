/*
 * Copyright The RESTEasy Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.resteasy.netty.client;

import java.io.InputStream;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.client.Client;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.StreamingOutput;
import jakarta.ws.rs.core.UriBuilder;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import dev.resteasy.junit.extension.annotations.RestBootstrap;

/**
 * Tests that an engine that is never closed shuts down its event loop group once it becomes unreachable.
 *
 * @author <a href="mailto:jperkins@ibm.com">James R. Perkins</a>
 */
@RestBootstrap(UnclosedEngineTest.OkResource.class)
@ExtendWith(LeakDetectionExtension.class)
public class UnclosedEngineTest {

    @AfterAll
    public static void release() {
        // Let the stalled resource finish, so the server can stop
        OkResource.RELEASE.countDown();
    }

    @Test
    public void unreachableEngineShutsDownItsGroup(final UriBuilder uriBuilder) throws Exception {
        awaitShutdown(useAndAbandon(uriBuilder));
    }

    @Test
    public void unfinishedExchangeDoesNotKeepTheEngineReachable(final UriBuilder uriBuilder) throws Exception {
        awaitShutdown(abandonUnfinishedResponse(uriBuilder));
    }

    private static void awaitShutdown(final Thread eventLoopThread) throws InterruptedException {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (eventLoopThread.isAlive()) {
            if (System.nanoTime() > deadline) {
                Assertions.fail(eventLoopThread.getName() + " is still running, so the unclosed engine was not"
                        + " cleaned up");
            }
            System.gc();
            eventLoopThread.join(100L);
        }
    }

    /**
     * Makes one request, which leaves an idle pooled connection, and returns the engine's event loop thread. The
     * client and engine are not referenced once this returns.
     */
    private static Thread useAndAbandon(final UriBuilder uriBuilder) throws Exception {
        final Client client = EngineTestSupport.newClient();
        Assertions.assertEquals("ok", client.target(uriBuilder.path("ok")).request().get(String.class));
        EngineTestSupport.assertNoActiveExchanges(client);
        return EngineTestSupport.engine(client).eventLoopGroup().next().submit(Thread::currentThread)
                .get(10, TimeUnit.SECONDS);
    }

    /**
     * Starts reading a response whose body never ends, then drops the response without closing it. The exchange
     * never finishes, and the client and engine are not referenced once this returns.
     */
    private static Thread abandonUnfinishedResponse(final UriBuilder uriBuilder) throws Exception {
        final Client client = EngineTestSupport.newClient();
        final Response response = client.target(uriBuilder.path("stall")).request().get();
        // Reading the only byte sent leaves no unread buffer behind to be reported as a leak
        Assertions.assertEquals('x', response.readEntity(InputStream.class).read());
        return EngineTestSupport.engine(client).eventLoopGroup().next().submit(Thread::currentThread)
                .get(10, TimeUnit.SECONDS);
    }

    @Path("/")
    public static class OkResource {
        static final CountDownLatch RELEASE = new CountDownLatch(1);

        @GET
        @Path("stall")
        @Produces(MediaType.TEXT_PLAIN)
        public StreamingOutput stall() {
            return out -> {
                out.write('x');
                out.flush();
                try {
                    RELEASE.await(60, TimeUnit.SECONDS);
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
