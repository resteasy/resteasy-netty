/*
 * Copyright The RESTEasy Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.resteasy.netty.client;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.annotation.Annotation;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.ProcessingException;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.client.Client;
import jakarta.ws.rs.client.ClientBuilder;
import jakarta.ws.rs.client.ClientRequestContext;
import jakarta.ws.rs.client.ClientRequestFilter;
import jakarta.ws.rs.client.ClientResponseContext;
import jakarta.ws.rs.client.ClientResponseFilter;
import jakarta.ws.rs.client.Entity;
import jakarta.ws.rs.client.InvocationCallback;
import jakarta.ws.rs.client.WebTarget;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriBuilder;
import jakarta.ws.rs.ext.MessageBodyReader;
import jakarta.ws.rs.ext.MessageBodyWriter;
import jakarta.ws.rs.ext.WriterInterceptor;
import jakarta.ws.rs.ext.WriterInterceptorContext;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultithreadEventLoopGroup;

import dev.resteasy.junit.extension.annotations.RestBootstrap;
import dev.resteasy.netty.client.internal.ConnectionPool;

/**
 * Tests which threads run user code, buffered extraction, and synchronous calls made from client threads.
 *
 * @author <a href="mailto:jperkins@ibm.com">James R. Perkins</a>
 */
@RestBootstrap(ExecutorModelTest.TextResource.class)
@ExtendWith(LeakDetectionExtension.class)
public class ExecutorModelTest {
    private static final String EVENT_LOOP_PREFIX = "resteasy-netty-client-";
    // Above the response high-water mark, so a buffered exchange that paused reading would never complete
    private static final int LARGE_SIZE = 256 * 1024;

    private final Queue<String> threads = new ConcurrentLinkedQueue<>();

    @BeforeEach
    public void clearThreads() {
        threads.clear();
    }

    @Test
    public void userCodeNeverRunsOnEventLoop(final UriBuilder uriBuilder) throws Exception {
        try (Client client = newRecordingClient(ClientBuilder.newBuilder())) {
            final WebTarget target = client.target(uriBuilder.path("text"));
            Assertions.assertEquals("text", target.request().get(Text.class).value());
            Assertions.assertEquals("text", target.request().async().get(Text.class).get(10, TimeUnit.SECONDS)
                    .value());
            Assertions.assertEquals("text", target.request().rx().get(Text.class).toCompletableFuture()
                    .get(10, TimeUnit.SECONDS).value());
            final CompletableFuture<Text> callback = new CompletableFuture<>();
            target.request().async().get(new InvocationCallback<Text>() {
                @Override
                public void completed(final Text response) {
                    threads.add("callback:" + Thread.currentThread().getName());
                    callback.complete(response);
                }

                @Override
                public void failed(final Throwable throwable) {
                    callback.completeExceptionally(throwable);
                }
            });
            Assertions.assertEquals("text", callback.get(10, TimeUnit.SECONDS).value());

            final List<String> names = List.copyOf(threads);
            // A request filter, response filter and reader for each of the four requests, and one callback
            Assertions.assertEquals(13, names.size(), () -> "Recorded threads: " + names);
            for (String name : names) {
                Assertions.assertFalse(name.substring(name.indexOf(':') + 1).startsWith(EVENT_LOOP_PREFIX),
                        () -> "User code ran on an event loop thread: " + names);
            }
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void entityWritersNeverRunOnEventLoop(final UriBuilder uriBuilder) throws Exception {
        try (Client client = EngineTestSupport.newClient()) {
            client.register(new TextWriter(threads));
            client.register(new WriterInterceptor() {
                @Override
                public void aroundWriteTo(final WriterInterceptorContext context) throws IOException {
                    threads.add("writer-interceptor:" + Thread.currentThread().getName());
                    context.proceed();
                }
            });
            final WebTarget target = client.target(uriBuilder.path("echo"));
            final Entity<Text> entity = Entity.text(new Text("text"));
            Assertions.assertEquals("text", target.request().post(entity, String.class));
            Assertions.assertEquals("text", target.request().async().post(entity, String.class)
                    .get(10, TimeUnit.SECONDS));
            Assertions.assertEquals("text", target.request().rx().post(entity, String.class).toCompletableFuture()
                    .get(10, TimeUnit.SECONDS));

            final List<String> names = List.copyOf(threads);
            // A writer interceptor and a writer for each of the three requests
            Assertions.assertEquals(6, names.size(), () -> "Recorded threads: " + names);
            for (String name : names) {
                Assertions.assertFalse(name.substring(name.indexOf(':') + 1).startsWith(EVENT_LOOP_PREFIX),
                        () -> "User code ran on an event loop thread: " + names);
            }
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void bufferedExtractionHasTheWholeBody(final UriBuilder uriBuilder) throws Exception {
        try (Client client = EngineTestSupport.newClient()) {
            client.register(new AvailableReader());
            final WebTarget target = client.target(uriBuilder.path("large"));
            // rx() extracts buffered, so the reader finds the whole body already received
            final Available buffered = target.request().rx().get(Available.class).toCompletableFuture()
                    .get(10, TimeUnit.SECONDS);
            Assertions.assertEquals(LARGE_SIZE, buffered.atStart());
            Assertions.assertEquals(LARGE_SIZE, buffered.total());
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void bufferedResponseDoesNotHoldItsConnection(final UriBuilder uriBuilder) throws Exception {
        try (Client client = EngineTestSupport.newClient()) {
            final ConnectionPool pool = EngineTestSupport.pool(client);
            final CompletableFuture<int[]> seen = new CompletableFuture<>();
            // A callback is extracted buffered, so the whole body has arrived when completed() runs. The Response is
            // still open there, whether or not core closes it after the callback returns.
            client.target(uriBuilder.path("large")).request().async().get(new InvocationCallback<Response>() {
                @Override
                public void completed(final Response response) {
                    try {
                        final int active = pool.activeExchanges();
                        seen.complete(new int[] { active, response.readEntity(byte[].class).length });
                    } catch (Throwable t) {
                        seen.completeExceptionally(t);
                    }
                }

                @Override
                public void failed(final Throwable throwable) {
                    seen.completeExceptionally(throwable);
                }
            });
            final int[] result = seen.get(10, TimeUnit.SECONDS);
            Assertions.assertEquals(0, result[0], "Expected the connection to be released before the body is read");
            Assertions.assertEquals(LARGE_SIZE, result[1]);
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void syncCallFromCallbackOnSingleThreadExecutor(final UriBuilder uriBuilder) throws Exception {
        final ExecutorService executor = Executors.newSingleThreadExecutor();
        try (Client client = EngineTestSupport.newClient(ClientBuilder.newBuilder().executorService(executor))) {
            final WebTarget target = client.target(uriBuilder.path("text"));
            final CompletableFuture<String> nested = new CompletableFuture<>();
            target.request().async().get(new InvocationCallback<String>() {
                @Override
                public void completed(final String response) {
                    try {
                        nested.complete(response + "+" + target.request().get(String.class));
                    } catch (Throwable t) {
                        nested.completeExceptionally(t);
                    }
                }

                @Override
                public void failed(final Throwable throwable) {
                    nested.completeExceptionally(throwable);
                }
            });
            Assertions.assertEquals("text+text", nested.get(10, TimeUnit.SECONDS));
            EngineTestSupport.assertNoActiveExchanges(client);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    public void callerRunsExecutorDoesNotExtractOnEventLoop(final UriBuilder uriBuilder) throws Exception {
        // The pool's only thread is busy and it has no queue, so CallerRunsPolicy runs every task on the thread that
        // submits it, as a saturated pool does
        final CountDownLatch busy = new CountDownLatch(1);
        final ThreadPoolExecutor executor = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
                new SynchronousQueue<>(), new ThreadPoolExecutor.CallerRunsPolicy());
        executor.execute(() -> {
            try {
                busy.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        try (Client client = EngineTestSupport.newClient(ClientBuilder.newBuilder().executorService(executor))) {
            // Not buffered, so the extraction waits for the body, which only the event loop delivers
            final byte[] body = client.target(uriBuilder.path("large")).request().async().get(byte[].class)
                    .get(10, TimeUnit.SECONDS);
            Assertions.assertEquals(LARGE_SIZE, body.length);
            EngineTestSupport.assertNoActiveExchanges(client);
        } finally {
            busy.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    public void syncCallOnEventLoopFailsFast(final UriBuilder uriBuilder) throws Exception {
        try (Client client = EngineTestSupport.newClient()) {
            final WebTarget target = client.target(uriBuilder.path("text"));
            final io.netty.util.concurrent.Future<Response> future = EngineTestSupport.engine(client).eventLoopGroup()
                    .next().submit(() -> target.request().get());
            final ExecutionException e = Assertions.assertThrows(ExecutionException.class,
                    () -> future.get(10, TimeUnit.SECONDS));
            Assertions.assertInstanceOf(ProcessingException.class, e.getCause());
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void eventLoopThreadsSetsTheGroupSize() {
        try (Client client = EngineTestSupport.newClient(ClientBuilder.newBuilder()
                .property(NettyClientProperties.EVENT_LOOP_THREADS, 2))) {
            final EventLoopGroup group = EngineTestSupport.engine(client).eventLoopGroup();
            Assertions.assertEquals(2, ((MultithreadEventLoopGroup) group).executorCount());
        }
    }

    private Client newRecordingClient(final ClientBuilder builder) {
        final Client client = EngineTestSupport.newClient(builder);
        client.register(new ClientRequestFilter() {
            @Override
            public void filter(final ClientRequestContext requestContext) {
                threads.add("request-filter:" + Thread.currentThread().getName());
            }
        });
        client.register(new ClientResponseFilter() {
            @Override
            public void filter(final ClientRequestContext requestContext,
                    final ClientResponseContext responseContext) {
                threads.add("response-filter:" + Thread.currentThread().getName());
            }
        });
        client.register(new TextReader(threads));
        return client;
    }

    public record Text(String value) {
    }

    public record Available(int atStart, int total) {
    }

    @Path("/")
    public static class TextResource {

        @GET
        @Path("text")
        @Produces(MediaType.TEXT_PLAIN)
        public String text() {
            return "text";
        }

        @POST
        @Path("echo")
        @Consumes(MediaType.TEXT_PLAIN)
        @Produces(MediaType.TEXT_PLAIN)
        public String echo(final String body) {
            return body;
        }

        @GET
        @Path("large")
        @Produces(MediaType.APPLICATION_OCTET_STREAM)
        public byte[] large() {
            return new byte[LARGE_SIZE];
        }
    }

    private static final class TextReader implements MessageBodyReader<Text> {
        private final Queue<String> threads;

        private TextReader(final Queue<String> threads) {
            this.threads = threads;
        }

        @Override
        public boolean isReadable(final Class<?> type, final Type genericType, final Annotation[] annotations,
                final MediaType mediaType) {
            return type == Text.class;
        }

        @Override
        public Text readFrom(final Class<Text> type, final Type genericType, final Annotation[] annotations,
                final MediaType mediaType, final MultivaluedMap<String, String> httpHeaders,
                final InputStream entityStream) throws IOException {
            threads.add("reader:" + Thread.currentThread().getName());
            return new Text(new String(entityStream.readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    private static final class TextWriter implements MessageBodyWriter<Text> {
        private final Queue<String> threads;

        private TextWriter(final Queue<String> threads) {
            this.threads = threads;
        }

        @Override
        public boolean isWriteable(final Class<?> type, final Type genericType, final Annotation[] annotations,
                final MediaType mediaType) {
            return type == Text.class;
        }

        @Override
        public void writeTo(final Text text, final Class<?> type, final Type genericType,
                final Annotation[] annotations, final MediaType mediaType,
                final MultivaluedMap<String, Object> httpHeaders, final OutputStream entityStream) throws IOException {
            threads.add("writer:" + Thread.currentThread().getName());
            entityStream.write(text.value().getBytes(StandardCharsets.UTF_8));
        }
    }

    private static final class AvailableReader implements MessageBodyReader<Available> {

        @Override
        public boolean isReadable(final Class<?> type, final Type genericType, final Annotation[] annotations,
                final MediaType mediaType) {
            return type == Available.class;
        }

        @Override
        public Available readFrom(final Class<Available> type, final Type genericType,
                final Annotation[] annotations, final MediaType mediaType,
                final MultivaluedMap<String, String> httpHeaders, final InputStream entityStream) throws IOException {
            final int atStart = entityStream.available();
            return new Available(atStart, entityStream.readAllBytes().length);
        }
    }
}
