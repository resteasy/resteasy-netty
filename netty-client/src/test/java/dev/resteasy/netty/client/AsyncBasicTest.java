/*
 * Copyright The RESTEasy Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.resteasy.netty.client;

import java.util.List;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.ProcessingException;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.client.Client;
import jakarta.ws.rs.client.ClientRequestContext;
import jakarta.ws.rs.client.ClientResponseContext;
import jakarta.ws.rs.client.ClientResponseFilter;
import jakarta.ws.rs.client.InvocationCallback;
import jakarta.ws.rs.client.WebTarget;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.UriBuilder;

import org.jboss.resteasy.client.jaxrs.ResteasyClient;
import org.jboss.resteasy.client.jaxrs.engines.AsyncClientHttpEngine;
import org.jboss.resteasy.client.jaxrs.internal.ClientInvocation;
import org.jboss.resteasy.spi.concurrent.ThreadContext;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import dev.resteasy.junit.extension.annotations.RestBootstrap;

/**
 * Tests asynchronous requests, and that response filters and callbacks do not run on an engine event loop thread.
 *
 * @author <a href="mailto:jperkins@ibm.com">James R. Perkins</a>
 */
@RestBootstrap(AsyncBasicTest.AsyncResource.class)
@ExtendWith(LeakDetectionExtension.class)
public class AsyncBasicTest {
    private static final String EVENT_LOOP_PREFIX = "resteasy-netty-client-";

    private final Queue<String> threads = new ConcurrentLinkedQueue<>();

    @BeforeEach
    public void clearThreads() {
        threads.clear();
    }

    @Test
    public void asyncGet(final UriBuilder uriBuilder) throws Exception {
        try (Client client = newClient()) {
            Assertions.assertEquals("async", target(client, uriBuilder).request().async().get(String.class)
                    .get(10, TimeUnit.SECONDS));
            assertNotEventLoopThreads(1);
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void rxGet(final UriBuilder uriBuilder) throws Exception {
        try (Client client = newClient()) {
            final String result = target(client, uriBuilder).request().rx().get(String.class)
                    .thenApply(value -> {
                        threads.add(Thread.currentThread().getName());
                        return value;
                    })
                    .toCompletableFuture()
                    .get(10, TimeUnit.SECONDS);
            Assertions.assertEquals("async", result);
            assertNotEventLoopThreads(2);
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void invocationCallback(final UriBuilder uriBuilder) throws Exception {
        try (Client client = newClient()) {
            final CompletableFuture<String> completed = new CompletableFuture<>();
            target(client, uriBuilder).request().async().get(new InvocationCallback<String>() {
                @Override
                public void completed(final String response) {
                    threads.add(Thread.currentThread().getName());
                    completed.complete(response);
                }

                @Override
                public void failed(final Throwable throwable) {
                    completed.completeExceptionally(throwable);
                }
            });
            Assertions.assertEquals("async", completed.get(10, TimeUnit.SECONDS));
            assertNotEventLoopThreads(2);
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void rejectedExtractionFailsOffTheEventLoop(final UriBuilder uriBuilder) throws Exception {
        // Accepts the task that sends the request, and rejects the extraction
        final AtomicInteger tasks = new AtomicInteger();
        final ExecutorService rejecting = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>()) {
            @Override
            public void execute(final Runnable command) {
                if (tasks.getAndIncrement() > 0) {
                    throw new RejectedExecutionException();
                }
                super.execute(command);
            }
        };
        try (Client client = EngineTestSupport.newClient()) {
            final AsyncClientHttpEngine engine = (AsyncClientHttpEngine) ((ResteasyClient) client).httpEngine();
            final ClientInvocation invocation = (ClientInvocation) target(client, uriBuilder).request().buildGet();
            final CompletableFuture<String> completedOn = new CompletableFuture<>();
            final CompletableFuture<String> result = engine.submit(invocation, false, response -> "unused", rejecting);
            result.whenComplete((value, error) -> completedOn.complete(Thread.currentThread().getName()));

            final ExecutionException e = Assertions.assertThrows(ExecutionException.class,
                    () -> result.get(10, TimeUnit.SECONDS));
            Assertions.assertInstanceOf(ProcessingException.class, e.getCause());
            Assertions.assertInstanceOf(RejectedExecutionException.class, e.getCause().getCause());
            final String thread = completedOn.get(10, TimeUnit.SECONDS);
            Assertions.assertFalse(thread.startsWith(EVENT_LOOP_PREFIX),
                    () -> "The future completed on an event loop thread: " + thread);
            EngineTestSupport.assertNoActiveExchanges(client);
        } finally {
            rejecting.shutdownNow();
        }
    }

    @Test
    public void passedExecutorIsUsedWithoutCapturingContexts(final UriBuilder uriBuilder) throws Exception {
        final AtomicInteger captures = new AtomicInteger();
        final ExecutorService executor = Executors.newSingleThreadExecutor(task -> new Thread(task, "passed"));
        try (Client client = EngineTestSupport.newClient()) {
            client.register(new CountingThreadContext(captures));
            final ClientInvocation invocation = (ClientInvocation) target(client, uriBuilder).request().buildGet();
            final String thread = EngineTestSupport.engine(client).submit(invocation, false, response -> {
                response.close();
                return Thread.currentThread().getName();
            }, executor).get(10, TimeUnit.SECONDS);
            Assertions.assertEquals("passed", thread);
            Assertions.assertEquals(0, captures.get(), "The passed executor already captured the contexts");
            EngineTestSupport.assertNoActiveExchanges(client);
        } finally {
            executor.shutdownNow();
        }
    }

    private Client newClient() {
        final Client client = EngineTestSupport.newClient();
        client.register(new ClientResponseFilter() {
            @Override
            public void filter(final ClientRequestContext requestContext,
                    final ClientResponseContext responseContext) {
                threads.add(Thread.currentThread().getName());
            }
        });
        return client;
    }

    private void assertNotEventLoopThreads(final int expected) {
        final List<String> names = List.copyOf(threads);
        Assertions.assertEquals(expected, names.size(), () -> "Recorded threads: " + names);
        for (String name : names) {
            Assertions.assertFalse(name.startsWith(EVENT_LOOP_PREFIX),
                    () -> "User code ran on an event loop thread: " + names);
        }
    }

    private static WebTarget target(final Client client, final UriBuilder uriBuilder) {
        return client.target(uriBuilder.path("async"));
    }

    @Path("/async")
    public static class AsyncResource {

        @GET
        @Produces(MediaType.TEXT_PLAIN)
        public String get() {
            return "async";
        }
    }

    private static final class CountingThreadContext implements ThreadContext<String> {
        private final AtomicInteger captures;

        private CountingThreadContext(final AtomicInteger captures) {
            this.captures = captures;
        }

        @Override
        public String capture() {
            captures.incrementAndGet();
            return "captured";
        }

        @Override
        public void push(final String context) {
        }

        @Override
        public void reset(final String context) {
        }
    }
}
