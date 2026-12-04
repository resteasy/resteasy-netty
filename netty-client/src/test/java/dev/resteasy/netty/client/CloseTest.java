/*
 * Copyright The RESTEasy Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.resteasy.netty.client;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.ProcessingException;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.client.Client;
import jakarta.ws.rs.client.ClientBuilder;
import jakarta.ws.rs.client.InvocationCallback;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.UriBuilder;

import org.jboss.resteasy.client.jaxrs.internal.ClientInvocation;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.nio.NioIoHandler;

import dev.resteasy.junit.extension.annotations.RestBootstrap;
import dev.resteasy.netty.client.internal.ConnectionPool;

/**
 * Tests closing the engine: in-flight and later requests fail, and only an engine-owned event loop group is shut down.
 *
 * @author <a href="mailto:jperkins@ibm.com">James R. Perkins</a>
 */
@RestBootstrap(CloseTest.SlowResource.class)
@ExtendWith(LeakDetectionExtension.class)
public class CloseTest {

    @AfterAll
    public static void release() {
        // Let the slow resources finish, so the server can stop
        SlowResource.RELEASE.countDown();
    }

    @BeforeEach
    public void resetArrival() {
        SlowResource.arrived = new CountDownLatch(1);
    }

    @Test
    public void inFlightRequestFailsOnClose(final UriBuilder uriBuilder) throws Exception {
        final Client client = EngineTestSupport.newClient();
        final Thread eventLoopThread = eventLoopThread(client);
        // Taken before the close, because a closed client rejects further use
        final ConnectionPool pool = EngineTestSupport.pool(client);
        final CompletableFuture<Throwable> failed = new CompletableFuture<>();
        final Future<String> future = client.target(uriBuilder.path("slow")).request().async()
                .get(new InvocationCallback<String>() {
                    @Override
                    public void completed(final String response) {
                        failed.completeExceptionally(new AssertionError("Unexpected response " + response));
                    }

                    @Override
                    public void failed(final Throwable throwable) {
                        failed.complete(throwable);
                    }
                });
        awaitArrival();
        client.close();

        final ExecutionException e = Assertions.assertThrows(ExecutionException.class,
                () -> future.get(10, TimeUnit.SECONDS));
        Assertions.assertInstanceOf(ProcessingException.class, e.getCause());
        // The shared invocation layer passes the callback a CompletionException that wraps the failure
        final Throwable callbackFailure = failed.get(10, TimeUnit.SECONDS);
        Assertions.assertInstanceOf(ProcessingException.class, callbackFailure instanceof CompletionException
                ? callbackFailure.getCause()
                : callbackFailure);
        EngineTestSupport.assertEventually(() -> pool.activeExchanges() == 0 && pool.openConnections() == 0,
                () -> "Expected no active exchanges or open connections after the close");
        // The engine's own group is shut down without a long quiet period
        eventLoopThread.join(TimeUnit.SECONDS.toMillis(5));
        Assertions.assertFalse(eventLoopThread.isAlive(), () -> eventLoopThread.getName() + " is still running");
    }

    @Test
    public void requestAfterCloseFails(final UriBuilder uriBuilder) throws Exception {
        final Client client = EngineTestSupport.newClient();
        final NettyClientHttpEngine engine = EngineTestSupport.engine(client);
        final ClientInvocation invocation = (ClientInvocation) client.target(uriBuilder.path("slow")).request()
                .buildGet();
        client.close();
        // Closing again has no further effect
        engine.close();

        final ProcessingException e = Assertions.assertThrows(ProcessingException.class,
                () -> engine.invoke(invocation));
        Assertions.assertTrue(e.getMessage().contains("The client is closed"), e::getMessage);
        final ExecutionException async = Assertions.assertThrows(ExecutionException.class,
                () -> engine.submit(invocation, false, response -> response.readEntity(String.class), null)
                        .get(10, TimeUnit.SECONDS));
        Assertions.assertInstanceOf(ProcessingException.class, async.getCause());
        Assertions.assertTrue(async.getCause().getMessage().contains("The client is closed"),
                async.getCause()::getMessage);
    }

    @Test
    public void suppliedGroupIsNotShutDown(final UriBuilder uriBuilder) throws Exception {
        final EventLoopGroup group = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
        try {
            final ConnectionPool pool;
            try (Client client = EngineTestSupport.newClient(ClientBuilder.newBuilder()
                    .property(NettyClientProperties.EVENT_LOOP_GROUP, group))) {
                Assertions.assertSame(group, EngineTestSupport.engine(client).eventLoopGroup());
                Assertions.assertEquals("ok", client.target(uriBuilder.path("ok")).request().get(String.class));
                EngineTestSupport.assertNoActiveExchanges(client);
                pool = EngineTestSupport.pool(client);
                Assertions.assertEquals(1, pool.openConnections());
            }
            // The group keeps running, so only the engine's close can close its pooled connection
            EngineTestSupport.assertEventually(() -> pool.openConnections() == 0,
                    () -> "Expected the pooled connection to be closed after the close");
            Assertions.assertFalse(group.isShuttingDown());
            Assertions.assertEquals(42, group.submit(() -> 42).get(10, TimeUnit.SECONDS));
        } finally {
            group.shutdownGracefully(0, 0, TimeUnit.SECONDS).await(10, TimeUnit.SECONDS);
        }
    }

    @Test
    public void requestAfterSuppliedGroupShutDownFails(final UriBuilder uriBuilder) throws Exception {
        final EventLoopGroup group = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
        try (Client client = EngineTestSupport.newClient(ClientBuilder.newBuilder()
                .property(NettyClientProperties.EVENT_LOOP_GROUP, group))) {
            Assertions.assertEquals("ok", client.target(uriBuilder.clone().path("ok")).request().get(String.class));
            Assertions.assertTrue(group.shutdownGracefully(0, 0, TimeUnit.SECONDS).await(10, TimeUnit.SECONDS));
            // Without a running event loop, nothing would complete the request
            final ProcessingException e = Assertions.assertTimeoutPreemptively(Duration.ofSeconds(5),
                    () -> Assertions.assertThrows(ProcessingException.class,
                            () -> client.target(uriBuilder.clone().path("ok")).request().get(String.class)));
            Assertions.assertInstanceOf(IllegalStateException.class, e.getCause());
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    private static Thread eventLoopThread(final Client client) throws Exception {
        return EngineTestSupport.engine(client).eventLoopGroup().next().submit(Thread::currentThread)
                .get(10, TimeUnit.SECONDS);
    }

    private static void awaitArrival() throws InterruptedException {
        Assertions.assertTrue(SlowResource.arrived.await(10, TimeUnit.SECONDS),
                "Expected the request to reach the server");
    }

    @Path("/")
    public static class SlowResource {
        static final CountDownLatch RELEASE = new CountDownLatch(1);
        static volatile CountDownLatch arrived = new CountDownLatch(1);

        @GET
        @Path("slow")
        @Produces(MediaType.TEXT_PLAIN)
        public String slow() throws InterruptedException {
            arrived.countDown();
            // Longer than the tests wait, so only closing the client can end the request in time
            RELEASE.await(30, TimeUnit.SECONDS);
            return "late";
        }

        @GET
        @Path("ok")
        @Produces(MediaType.TEXT_PLAIN)
        public String ok() {
            return "ok";
        }
    }
}
