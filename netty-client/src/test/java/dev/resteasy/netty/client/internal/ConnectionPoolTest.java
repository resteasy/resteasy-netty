/*
 * Copyright The RESTEasy Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.resteasy.netty.client.internal;

import java.net.URI;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.core.UriBuilder;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpClientCodec;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.util.AttributeKey;
import io.netty.util.concurrent.Future;
import io.netty.util.concurrent.Promise;

import dev.resteasy.junit.extension.annotations.RestBootstrap;
import dev.resteasy.netty.client.LeakDetectionExtension;

/**
 * Tests connection reuse and removal in the {@link ConnectionPool} against a running server.
 *
 * @author <a href="mailto:jperkins@ibm.com">James R. Perkins</a>
 */
@RestBootstrap(ConnectionPoolTest.PoolResource.class)
@ExtendWith(LeakDetectionExtension.class)
public class ConnectionPoolTest {
    private static final AttributeKey<Promise<FullHttpResponse>> RESPONSE = AttributeKey.valueOf("response");

    private EventLoops eventLoops;
    private ConnectionPool pool;

    @BeforeEach
    public void createPool() {
        eventLoops = EventLoops.create();
        pool = new ConnectionPool(eventLoops.group(), 0, 50, 0, -1, -1, false, (route, channel) -> channel.pipeline()
                .addLast(new HttpClientCodec(), new HttpObjectAggregator(8192), new ResponseHandler()), Http1Connection::new);
    }

    @AfterEach
    public void closePool() {
        pool.close();
        eventLoops.close();
    }

    @Test
    public void roomFreedBeforeARouteJoinsTheQueueWakesIt(final UriBuilder uriBuilder) throws Exception {
        final URI base = uriBuilder.build();
        final String otherHost = "localhost".equals(base.getHost()) ? "127.0.0.1" : "localhost";
        // Two threads, so route A and route B are bound to different event loops
        try (EventLoops twoLoops = EventLoops.create(2);
                ConnectionPool limited = new ConnectionPool(twoLoops.group(), 0, 1, 0, -1, -1, false,
                        (route, channel) -> channel.pipeline().addLast(new HttpClientCodec()), Http1Connection::new)) {
            final PooledConnection routeA = limited.acquire(Route.of(base)).get(10, TimeUnit.SECONDS);
            // Route B finds no room. Before it joins the queue, route A's connection closes and frees the room, so the
            // wake-up of that close finds nobody waiting.
            limited.heldBackHook(() -> {
                final CountDownLatch closed = new CountDownLatch(1);
                // Added after the pool's own close listener, so it runs once the pool has freed the room
                routeA.channel().close();
                routeA.channel().closeFuture().addListener(ignored -> closed.countDown());
                try {
                    Assertions.assertTrue(closed.await(10, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            final Future<PooledConnection> routeB = limited
                    .acquire(Route.of(UriBuilder.fromUri(base).host(otherHost).build()));
            // Route B checks for room again after it joins the queue
            final PooledConnection connection = routeB.get(5, TimeUnit.SECONDS);
            limited.release(connection);
            limited.release(routeA);
        }
    }

    @Test
    public void sequentialExchangesReuseConnection(final UriBuilder uriBuilder) throws Exception {
        final URI uri = uriBuilder.path("pool").build();
        final Route route = Route.of(uri);

        final PooledConnection first = pool.acquire(route).get(10, TimeUnit.SECONDS);
        Assertions.assertEquals(200, exchange(first, uri, false));
        pool.release(first);

        final PooledConnection second = pool.acquire(route).get(10, TimeUnit.SECONDS);
        Assertions.assertSame(first.channel(), second.channel());
        Assertions.assertEquals(200, exchange(second, uri, false));
        pool.release(second);

        assertEventually(() -> pool.activeExchanges() == 0, "Expected no active exchanges");
        Assertions.assertEquals(1, pool.openConnections());
    }

    @Test
    public void newConnectionAcquireClosesAnIdleConnectionAtTheLimit(final UriBuilder uriBuilder) throws Exception {
        final URI uri = uriBuilder.path("pool").build();
        final Route route = Route.of(uri);
        try (ConnectionPool limited = new ConnectionPool(eventLoops.group(), 0, 1, 0, -1, -1, false,
                (key, channel) -> channel.pipeline().addLast(new HttpClientCodec(), new HttpObjectAggregator(8192),
                        new ResponseHandler()),
                Http1Connection::new)) {
            final PooledConnection first = limited.acquire(route).get(10, TimeUnit.SECONDS);
            Assertions.assertEquals(200, exchange(first, uri, false));
            limited.release(first);

            // The route is at its limit with an idle connection, which is closed to make room
            final PooledConnection second = limited.acquire(route, true).get(10, TimeUnit.SECONDS);
            Assertions.assertNotSame(first.channel(), second.channel());
            Assertions.assertTrue(first.channel().closeFuture().await(10, TimeUnit.SECONDS),
                    "Expected the idle connection to be closed");
            Assertions.assertEquals(200, exchange(second, uri, false));
            limited.release(second);

            assertEventually(() -> limited.activeExchanges() == 0, "Expected no active exchanges");
            Assertions.assertEquals(1, limited.openConnections());
        }
    }

    @Test
    public void serverClosedConnectionIsRemoved(final UriBuilder uriBuilder) throws Exception {
        final URI uri = uriBuilder.path("pool").build();

        final PooledConnection connection = pool.acquire(Route.of(uri)).get(10, TimeUnit.SECONDS);
        Assertions.assertEquals(200, exchange(connection, uri, true));
        pool.release(connection);

        Assertions.assertTrue(connection.channel().closeFuture().await(10, TimeUnit.SECONDS),
                "Expected the server to close the connection");
        assertEventually(() -> pool.openConnections() == 0, "Expected the closed connection to be removed");
        Assertions.assertEquals(0, pool.activeExchanges());
    }

    @Test
    public void notReusableConnectionIsClosedOnRelease(final UriBuilder uriBuilder) throws Exception {
        final URI uri = uriBuilder.path("pool").build();

        final PooledConnection connection = pool.acquire(Route.of(uri)).get(10, TimeUnit.SECONDS);
        Assertions.assertEquals(200, exchange(connection, uri, false));
        connection.markNotReusable();
        pool.release(connection);

        Assertions.assertTrue(connection.channel().closeFuture().await(10, TimeUnit.SECONDS),
                "Expected the pool to close the connection");
        assertEventually(() -> pool.openConnections() == 0, "Expected the closed connection to be removed");
        Assertions.assertEquals(0, pool.activeExchanges());
    }

    @Test
    public void slotOnRemovedConnectionIsCounted(final UriBuilder uriBuilder) throws Exception {
        final URI uri = uriBuilder.path("pool").build();

        final PooledConnection connection = pool.acquire(Route.of(uri)).get(10, TimeUnit.SECONDS);
        connection.channel().close().await(10, TimeUnit.SECONDS);
        assertEventually(() -> pool.openConnections() == 0, "Expected the closed connection to be removed");
        Assertions.assertEquals(1, pool.activeExchanges(), "Expected the unreleased slot to be counted");

        pool.release(connection);
        assertEventually(() -> pool.activeExchanges() == 0, "Expected no active exchanges");
    }

    @Test
    public void unusedRouteIsRemoved(final UriBuilder uriBuilder) throws Exception {
        final URI uri = uriBuilder.path("pool").build();
        final Route route = Route.of(uri);

        final PooledConnection connection = pool.acquire(route).get(10, TimeUnit.SECONDS);
        Assertions.assertEquals(200, exchange(connection, uri, false));
        pool.release(connection);
        Assertions.assertEquals(1, pool.routeCount());

        connection.channel().close().await(10, TimeUnit.SECONDS);
        assertEventually(() -> pool.routeCount() == 0, "Expected the route without connections to be removed");

        // The route gets a new pool
        final PooledConnection next = pool.acquire(route).get(10, TimeUnit.SECONDS);
        Assertions.assertNotSame(connection.channel(), next.channel());
        Assertions.assertEquals(200, exchange(next, uri, false));
        pool.release(next);
        assertEventually(() -> pool.activeExchanges() == 0, "Expected no active exchanges");
        Assertions.assertEquals(1, pool.routeCount());
    }

    @Test
    public void initializerFailureFailsTheAcquireWithItsCause(final UriBuilder uriBuilder) throws Exception {
        final IllegalStateException failure = new IllegalStateException("initializer failed");
        try (ConnectionPool failing = new ConnectionPool(eventLoops.group(), 0, 50, 0, -1, -1, false, (route, channel) -> {
            throw failure;
        }, Http1Connection::new)) {
            final ExecutionException e = Assertions.assertThrows(ExecutionException.class,
                    () -> failing.acquire(Route.of(uriBuilder.build())).get(10, TimeUnit.SECONDS));
            Assertions.assertSame(failure, e.getCause());
            assertEventually(() -> failing.routeCount() == 0, "Expected the failed route to be removed");
            Assertions.assertEquals(0, failing.openConnections());
        }
    }

    private static int exchange(final PooledConnection connection, final URI uri, final boolean close)
            throws Exception {
        final Channel channel = connection.channel();
        final Promise<FullHttpResponse> promise = channel.eventLoop().newPromise();
        channel.attr(RESPONSE).set(promise);
        final FullHttpRequest request = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET,
                uri.getRawPath());
        request.headers().set(HttpHeaderNames.HOST, uri.getHost() + ':' + uri.getPort());
        if (close) {
            request.headers().set(HttpHeaderNames.CONNECTION, HttpHeaderValues.CLOSE);
        }
        channel.writeAndFlush(request);
        final FullHttpResponse response = promise.get(10, TimeUnit.SECONDS);
        try {
            return response.status().code();
        } finally {
            response.release();
        }
    }

    private static void assertEventually(final BooleanSupplier condition, final String message)
            throws InterruptedException {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                Assertions.fail(message);
            }
            Thread.sleep(10L);
        }
    }

    @Path("/pool")
    public static class PoolResource {

        @GET
        public String get() {
            return "ok";
        }
    }

    private static class ResponseHandler extends SimpleChannelInboundHandler<FullHttpResponse> {

        @Override
        protected void channelRead0(final ChannelHandlerContext ctx, final FullHttpResponse response) {
            final Promise<FullHttpResponse> promise = ctx.channel().attr(RESPONSE).getAndSet(null);
            if (promise != null) {
                final FullHttpResponse retained = response.retain();
                if (!promise.trySuccess(retained)) {
                    retained.release();
                }
            }
        }

        @Override
        public void exceptionCaught(final ChannelHandlerContext ctx, final Throwable cause) {
            final Promise<FullHttpResponse> promise = ctx.channel().attr(RESPONSE).getAndSet(null);
            if (promise != null) {
                promise.tryFailure(cause);
            }
            ctx.close();
        }
    }
}
