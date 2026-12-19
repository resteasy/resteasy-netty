/*
 * Copyright The RESTEasy Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.jboss.resteasy.plugins.server.netty;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Date;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import jakarta.ws.rs.ServiceUnavailableException;
import jakarta.ws.rs.container.CompletionCallback;
import jakarta.ws.rs.core.Response;

import org.jboss.resteasy.core.SynchronousDispatcher;
import org.jboss.resteasy.spi.HttpRequest;
import org.jboss.resteasy.spi.HttpResponse;
import org.jboss.resteasy.spi.ResteasyAsynchronousResponse;
import org.jboss.resteasy.spi.ResteasyProviderFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.util.concurrent.DefaultEventExecutor;

class NettyHttpRequestTimeoutTest {
    private final EmbeddedChannel channel = new EmbeddedChannel(new ChannelInboundHandlerAdapter());

    private final ChannelHandlerContext transport = channel.pipeline().firstContext();

    @AfterEach
    void close() {
        channel.finishAndReleaseAll();
    }

    private ResteasyAsynchronousResponse suspend() {
        channel.freezeTime();
        return newRequest(transport).getAsyncContext().suspend();
    }

    private NettyHttpRequest newRequest(ChannelHandlerContext context) {
        return newRequest(context, new SynchronousDispatcher(ResteasyProviderFactory.getInstance()));
    }

    private NettyHttpRequest newRequest(ChannelHandlerContext context, SynchronousDispatcher dispatcher) {
        var factory = ResteasyProviderFactory.getInstance();
        var request = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/");
        var response = new NettyHttpResponse(transport, true, factory, HttpMethod.GET);
        return new NettyHttpRequest(context, NettyUtil.extractHttpHeaders(request),
                NettyUtil.extractUriInfo(request, "", "http"), "GET", dispatcher, response, false);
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
        assertCancellation(response -> Assertions.assertTrue(response.cancel()), null);
    }

    @Test
    void cancelWithDelayRemovesTimeout() {
        assertCancellation(response -> Assertions.assertTrue(response.cancel(10)), "10");
    }

    @Test
    void cancelWithDateRemovesTimeout() {
        assertCancellation(response -> Assertions.assertTrue(response.cancel(new Date(0))),
                "Thu, 01 Jan 1970 00:00:00 GMT");
    }

    private void assertCancellation(Consumer<ResteasyAsynchronousResponse> cancel, String retryAfter) {
        var response = assertTimeoutRemoved(cancel);
        Assertions.assertTrue(response.isCancelled());
        Assertions.assertTrue(response.cancel());
        Assertions.assertFalse(response.resume(Response.ok().build()));
        assertSingleResponse(503, retryAfter);
    }

    private void assertSingleResponse(int status, String retryAfter) {
        FullHttpResponse message = channel.readOutbound();
        Assertions.assertNotNull(message);
        try {
            Assertions.assertEquals(status, message.status().code());
            Assertions.assertEquals(retryAfter, message.headers().get(HttpHeaderNames.RETRY_AFTER));
            Assertions.assertNull(channel.readOutbound());
        } finally {
            message.release();
        }
    }

    private ResteasyAsynchronousResponse assertTimeoutRemoved(Consumer<ResteasyAsynchronousResponse> finish) {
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
        return response;
    }

    @Test
    void runningTimeoutHandlerCannotResumeAnAlreadyResumedResponse() throws Exception {
        var executor = new DefaultEventExecutor();
        var release = new CountDownLatch(1);
        try {
            channel.pipeline().addLast(executor, "timer", new ChannelInboundHandlerAdapter());
            var response = newRequest(channel.pipeline().context("timer")).getAsyncContext().suspend();
            var started = new CountDownLatch(1);
            var lateResume = new CompletableFuture<Boolean>();
            var completions = new AtomicInteger();
            response.register((CompletionCallback) failure -> completions.incrementAndGet());
            response.setTimeoutHandler(suspended -> {
                started.countDown();
                try {
                    Assertions.assertTrue(release.await(5, TimeUnit.SECONDS));
                    lateResume.complete(suspended.resume(Response.status(503).build()));
                } catch (Throwable failure) {
                    lateResume.completeExceptionally(failure);
                }
            });
            Assertions.assertTrue(response.setTimeout(1, TimeUnit.MILLISECONDS));
            Assertions.assertTrue(started.await(5, TimeUnit.SECONDS));
            Assertions.assertTrue(response.resume(Response.ok().build()));
            release.countDown();

            Assertions.assertFalse(lateResume.get(5, TimeUnit.SECONDS));
            Assertions.assertEquals(1, completions.get());
            assertSingleResponse(200, null);
        } finally {
            release.countDown();
            channel.pipeline().remove("timer");
            executor.shutdownGracefully(0, 5, TimeUnit.SECONDS).sync();
        }
    }

    @Test
    void failedFlushStillRemovesTimeout() {
        channel.freezeTime();
        var request = newRequest(transport);
        var failure = new IOException("Flush failed");
        request.getResponse().setOutputStream(new ByteArrayOutputStream() {
            @Override
            public void flush() throws IOException {
                throw failure;
            }
        });
        var response = request.getAsyncContext().suspend();
        Assertions.assertTrue(response.setTimeout(1, TimeUnit.MINUTES));
        var thrown = Assertions.assertThrows(RuntimeException.class, response::complete);
        Assertions.assertSame(failure, thrown.getCause());
        Assertions.assertEquals(-1, channel.runScheduledPendingTasks());
    }

    @Test
    void timeoutCannotOvertakePendingDelivery() {
        channel.freezeTime();
        var pending = new AtomicReference<Consumer<Throwable>>();
        var dispatcher = new SynchronousDispatcher(ResteasyProviderFactory.getInstance()) {
            @Override
            public void asynchronousDelivery(HttpRequest request, HttpResponse response, Response entity,
                    Consumer<Throwable> onComplete) {
                pending.set(onComplete);
            }
        };
        var request = newRequest(transport, dispatcher);
        var response = request.getAsyncContext().suspend();
        var timeouts = new AtomicInteger();
        response.setTimeoutHandler(ignored -> timeouts.incrementAndGet());
        Assertions.assertTrue(response.setTimeout(1, TimeUnit.SECONDS));
        Assertions.assertTrue(response.resume(Response.ok().build()));
        Assertions.assertFalse(request.isFlushed());

        channel.advanceTimeBy(1, TimeUnit.SECONDS);
        channel.runScheduledPendingTasks();
        Assertions.assertEquals(0, timeouts.get());
        Assertions.assertFalse(response.setTimeout(1, TimeUnit.SECONDS));
        pending.get().accept(null);
        Assertions.assertTrue(request.isFlushed());
    }

    @Test
    void failedDispatchReleasesTimeoutAndPropagatesFailure() {
        var failure = new RejectedExecutionException();
        var dispatcher = new SynchronousDispatcher(ResteasyProviderFactory.getInstance()) {
            @Override
            public void asynchronousExceptionDelivery(HttpRequest request, HttpResponse response, Throwable exception,
                    Consumer<Throwable> onComplete) {
                throw failure;
            }
        };
        var response = newRequest(transport, dispatcher).getAsyncContext().suspend();
        Assertions.assertTrue(response.setTimeout(1, TimeUnit.MINUTES));
        Assertions.assertSame(failure, Assertions.assertThrows(RejectedExecutionException.class,
                () -> response.resume(new ServiceUnavailableException())));
        Assertions.assertEquals(-1, channel.runScheduledPendingTasks());
    }

    @Test
    void rejectedTimeoutRemovalStillDeliversTheResponse() throws Exception {
        resumeWithLimitedQueueSpace(0);
    }

    @Test
    void responseWriteGetsTheLastQueueSlotBeforeTimerRemoval() throws Exception {
        resumeWithLimitedQueueSpace(1);
    }

    private void resumeWithLimitedQueueSpace(int freeSlots) throws Exception {
        int capacity = 16;
        var rejections = new AtomicInteger();
        var executor = new DefaultEventExecutor(null, Executors.defaultThreadFactory(), capacity, (task, loop) -> {
            rejections.incrementAndGet();
            throw new RejectedExecutionException();
        });
        var release = new CountDownLatch(1);
        try {
            // Keep the transport independent of the saturated timer queue unless we want the write
            // and timer removal to compete for the last slot.
            if (freeSlots == 1) {
                channel.pipeline().addFirst(executor, "writer", new ChannelOutboundHandlerAdapter() {
                    @Override
                    public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
                        ctx.write(msg, promise);
                    }
                });
            }
            channel.pipeline().addLast(executor, "request", new ChannelInboundHandlerAdapter());
            var request = newRequest(channel.pipeline().context("request"));
            var response = request.getAsyncContext().suspend();
            var completions = new AtomicInteger();
            response.register((CompletionCallback) failure -> completions.incrementAndGet());
            Assertions.assertTrue(executor.submit(() -> response.setTimeout(1, TimeUnit.MINUTES)).get(5, TimeUnit.SECONDS));

            // Pause the event loop so that it cannot drain the queue while we resume from another thread.
            var started = new CountDownLatch(1);
            var blocker = executor.submit(() -> {
                started.countDown();
                return release.await(10, TimeUnit.SECONDS);
            });
            Assertions.assertTrue(started.await(5, TimeUnit.SECONDS));
            Runnable noop = () -> {
            };
            for (int i = 1; i < capacity - freeSlots; i++) {
                executor.execute(noop);
            }
            var drained = executor.submit(noop);

            try {
                Assertions.assertTrue(response.resume(Response.ok().build()));
                Assertions.assertEquals(1, rejections.get(), "Expected the timer removal to be rejected");
                Assertions.assertTrue(request.isFlushed());
                Assertions.assertEquals(1, completions.get());
                Assertions.assertFalse(response.resume(Response.ok().build()));
            } finally {
                release.countDown();
                Assertions.assertTrue(blocker.get(5, TimeUnit.SECONDS));
                drained.get(5, TimeUnit.SECONDS);
                channel.pipeline().remove("request");
                if (freeSlots == 1) {
                    channel.pipeline().remove("writer");
                }
                executor.submit(noop).get(5, TimeUnit.SECONDS);
            }
            channel.runPendingTasks();
            assertSingleResponse(200, null);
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
