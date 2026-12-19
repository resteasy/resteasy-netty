/*
 * Copyright The RESTEasy Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.jboss.resteasy.plugins.server.netty;

import java.util.Date;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import jakarta.ws.rs.ServiceUnavailableException;
import jakarta.ws.rs.container.CompletionCallback;
import jakarta.ws.rs.core.Response;

import org.jboss.resteasy.core.SynchronousDispatcher;
import org.jboss.resteasy.spi.ResteasyAsynchronousResponse;
import org.jboss.resteasy.spi.ResteasyProviderFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultHttpRequest;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.util.concurrent.DefaultEventExecutor;
import io.netty.util.concurrent.RejectedExecutionHandlers;

class NettyHttpRequestTimeoutTest {
    private final EmbeddedChannel channel = new EmbeddedChannel(new ChannelInboundHandlerAdapter());

    @AfterEach
    void close() {
        channel.finishAndReleaseAll();
    }

    private ResteasyAsynchronousResponse suspend() {
        channel.freezeTime();
        return newRequest(channel.pipeline().firstContext()).getAsyncContext().suspend();
    }

    private NettyHttpRequest newRequest(ChannelHandlerContext context) {
        var factory = ResteasyProviderFactory.getInstance();
        var request = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/");
        var response = new NettyHttpResponse(context, true, factory, HttpMethod.GET);
        return new NettyHttpRequest(context, NettyUtil.extractHttpHeaders(request),
                NettyUtil.extractUriInfo(request, "", "http"), "GET", new SynchronousDispatcher(factory), response, false);
    }

    @Test
    void completeRemovesTimeout() {
        assertTimeoutRemoved(ResteasyAsynchronousResponse::complete);
    }

    @Test
    void resumeRemovesTimeout() {
        assertTimeoutRemoved(response -> response.resume(Response.ok().build()));
    }

    @Test
    void exceptionalResumeRemovesTimeout() {
        assertTimeoutRemoved(response -> response.resume(new ServiceUnavailableException()));
    }

    @Test
    void cancelRemovesTimeout() {
        assertTimeoutRemoved(response -> response.cancel());
    }

    @Test
    void cancelWithDelayRemovesTimeout() {
        assertTimeoutRemoved(response -> response.cancel(10));
    }

    @Test
    void cancelWithDateRemovesTimeout() {
        assertTimeoutRemoved(response -> response.cancel(new Date(0)));
    }

    private void assertTimeoutRemoved(Consumer<ResteasyAsynchronousResponse> finish) {
        var response = suspend();
        var timeouts = new AtomicInteger();
        response.setTimeoutHandler(ignored -> timeouts.incrementAndGet());
        Assertions.assertTrue(response.setTimeout(1, TimeUnit.MINUTES));

        finish.accept(response);
        Assertions.assertTrue(response.isDone());
        Assertions.assertEquals(-1, channel.runScheduledPendingTasks(), "The event loop still holds the timeout");
        channel.advanceTimeBy(1, TimeUnit.MINUTES);
        channel.runScheduledPendingTasks();
        Assertions.assertEquals(0, timeouts.get());
    }

    @Test
    void rejectedTimeoutRemovalStillDeliversTheResponse() throws Exception {
        int capacity = 16;
        var executor = new DefaultEventExecutor(null, Executors.defaultThreadFactory(), capacity,
                RejectedExecutionHandlers.reject());
        var release = new CountDownLatch(1);
        try {
            channel.pipeline().addLast(executor, "request", new ChannelInboundHandlerAdapter());
            var request = newRequest(channel.pipeline().context("request"));
            var response = request.getAsyncContext().suspend();
            var completions = new AtomicInteger();
            response.register((CompletionCallback) failure -> completions.incrementAndGet());
            Assertions.assertTrue(executor.submit(() -> response.setTimeout(1, TimeUnit.MINUTES)).get(5, TimeUnit.SECONDS));

            // Block the event loop after it schedules the timeout, then fill its queue from the test thread.
            // Resuming on this thread now forces Netty to submit the removal task to a full queue.
            var started = new CountDownLatch(1);
            var blocker = executor.submit(() -> {
                started.countDown();
                return release.await(10, TimeUnit.SECONDS);
            });
            Assertions.assertTrue(started.await(5, TimeUnit.SECONDS));
            Runnable noop = () -> {
            };
            for (int i = 1; i < capacity; i++) {
                executor.execute(noop);
            }
            var drained = executor.submit(noop);
            Assertions.assertThrows(RejectedExecutionException.class, () -> executor.execute(noop));

            try {
                Assertions.assertTrue(response.resume(Response.ok().build()));
                Assertions.assertTrue(request.isFlushed());
                Assertions.assertEquals(1, completions.get());
                Assertions.assertFalse(response.resume(Response.ok().build()));
            } finally {
                release.countDown();
                Assertions.assertTrue(blocker.get(5, TimeUnit.SECONDS));
                drained.get(5, TimeUnit.SECONDS);
                channel.pipeline().remove("request");
            }
        } finally {
            release.countDown();
            executor.shutdownGracefully(0, 5, TimeUnit.SECONDS).sync();
        }
    }

    @Test
    void onlyTheReplacementTimeoutFiresWhileSuspended() {
        var response = suspend();
        var timeouts = new AtomicInteger();
        response.setTimeoutHandler(ignored -> {
            timeouts.incrementAndGet();
            response.complete();
        });
        Assertions.assertTrue(response.setTimeout(1, TimeUnit.SECONDS));
        Assertions.assertTrue(response.setTimeout(2, TimeUnit.SECONDS));

        channel.advanceTimeBy(1, TimeUnit.SECONDS);
        channel.runScheduledPendingTasks();
        Assertions.assertEquals(0, timeouts.get());
        Assertions.assertTrue(response.isSuspended());

        channel.advanceTimeBy(1, TimeUnit.SECONDS);
        channel.runScheduledPendingTasks();
        Assertions.assertEquals(1, timeouts.get());
        Assertions.assertTrue(response.isDone());
        Assertions.assertFalse(response.resume(Response.ok().build()));
    }
}
