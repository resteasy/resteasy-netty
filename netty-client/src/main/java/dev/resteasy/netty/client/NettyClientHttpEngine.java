/*
 * Copyright The RESTEasy Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.resteasy.netty.client;

import java.io.IOException;
import java.lang.ref.Cleaner;
import java.net.URI;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.SSLContext;

import jakarta.ws.rs.ProcessingException;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.client.Invocation;
import jakarta.ws.rs.client.InvocationCallback;
import jakarta.ws.rs.core.Response;

import org.jboss.resteasy.client.jaxrs.api.ClientBuilderConfiguration;
import org.jboss.resteasy.client.jaxrs.engines.AsyncClientHttpEngine;
import org.jboss.resteasy.client.jaxrs.internal.ClientInvocation;
import org.jboss.resteasy.concurrent.ContextualExecutors;
import org.jboss.resteasy.spi.concurrent.ThreadContexts;

import io.netty.channel.EventLoopGroup;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponse;

import dev.resteasy.netty.client.i18n.LogMessages;
import dev.resteasy.netty.client.i18n.Messages;
import dev.resteasy.netty.client.internal.ConnectionPool;
import dev.resteasy.netty.client.internal.CookieSupport;
import dev.resteasy.netty.client.internal.EngineSettings;
import dev.resteasy.netty.client.internal.EventLoops;
import dev.resteasy.netty.client.internal.Exchange;
import dev.resteasy.netty.client.internal.Http1Connection;
import dev.resteasy.netty.client.internal.Http2Connection;
import dev.resteasy.netty.client.internal.NettyClientResponse;
import dev.resteasy.netty.client.internal.ProxySupport;
import dev.resteasy.netty.client.internal.RedirectPolicy;
import dev.resteasy.netty.client.internal.RequestEncoder;
import dev.resteasy.netty.client.internal.Route;
import dev.resteasy.netty.client.internal.TlsSupport;

/**
 * A RESTEasy client engine that sends requests with Netty.
 * <p>
 * By default each engine creates its own event loop group and shuts it down when the engine is closed, or once the
 * engine becomes unreachable without being closed. A group supplied through
 * {@link NettyClientProperties#EVENT_LOOP_GROUP} is used but never shut down. Instances are safe to share between
 * threads.
 * </p>
 * <p>
 * A {@link javax.net.ssl.HostnameVerifier} set on the client runs on the event loop of the connection once its TLS
 * handshake ends, so it must not block. A verifier that blocks delays every connection that shares the event loop.
 * </p>
 * <p>
 * Two {@code ClientBuilderConfiguration} values do not apply to this engine. The response buffer size configures the
 * Apache engines' buffer, and the engine reads responses in the chunks Netty decodes. The scheduled executor service is
 * used by the client above the engine, for example to reconnect a server-sent events source, and the engine schedules
 * its timers on its event loop.
 * </p>
 * <p>
 * With cookie management on, the requests of a client share one cookie store. If a
 * {@link org.jboss.resteasy.client.jaxrs.spi.ClientConfigProvider} supplies the SSL contexts, each SSL context has its
 * own store, so a cookie set for one client certificate is not sent with another. All {@code http} requests then share
 * a store of their own. Users with different credentials but the same SSL context still share cookies. For those, use a
 * client per user or leave cookie management off.
 * </p>
 * <p>
 * Connections are also pooled per SSL context. A provider that returns a different SSL context instance on each call
 * gets neither connection reuse nor stored cookies, so it should return the same instance for the same identity.
 * </p>
 *
 * @author <a href="mailto:jperkins@ibm.com">James R. Perkins</a>
 */
public final class NettyClientHttpEngine implements AsyncClientHttpEngine {
    // The wait for a proxy tunnel or the server's HTTP/2 settings without a connect timeout, the same as Netty's TLS
    // handshake timeout
    private static final long DEFAULT_NEGOTIATION_TIMEOUT = 10_000;

    private final ClientBuilderConfiguration configuration;
    private final EventLoops eventLoops;
    private final ConnectionPool pool;
    private final Set<Exchange> exchanges = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final Cleaner.Cleanable cleanable;
    private final AtomicBoolean followRedirects;
    private final TlsSupport tls;
    private final ProxySupport proxies;
    private final Sender sender;

    NettyClientHttpEngine(final ClientBuilderConfiguration configuration, final EngineSettings settings) {
        this.configuration = configuration;
        // Waiting for a proxy tunnel or the server's HTTP/2 settings is part of opening the connection
        final long connectTimeout = configuration.connectionTimeout(TimeUnit.MILLISECONDS);
        final long negotiationTimeout = connectTimeout > 0 ? connectTimeout : DEFAULT_NEGOTIATION_TIMEOUT;
        // Before the event loops, so an invalid SNI host name or proxy does not leave a group running
        final TlsSupport createdTls = new TlsSupport(configuration.sslContext(), configuration.sniHostNames(),
                configuration.hostnameVerifier().orElse(null), settings.http1Only());
        this.tls = createdTls;
        final ProxySupport createdProxies = new ProxySupport(ProxySupport.proxy(configuration), createdTls,
                negotiationTimeout);
        this.proxies = createdProxies;
        this.eventLoops = EventLoops.of(settings);
        // The initializer stays reachable from the event loop threads through pooled connections, so it must not
        // capture this engine, or an unclosed engine would never become unreachable
        this.pool = new ConnectionPool(eventLoops.group(), configuration.connectionTimeout(TimeUnit.MILLISECONDS),
                configuration.maxConnections(), configuration.maxConnectionsPerRoute(),
                configuration.connectionCheckoutTimeout(TimeUnit.MILLISECONDS),
                // Core stores the idle time in milliseconds and returns it without converting it to the unit
                configuration.connectionIdleTime(TimeUnit.MILLISECONDS), settings.http1Only(),
                (route, channel) -> createdProxies.initialize(channel.pipeline(), route),
                // Cleartext connections, and TLS connections without h2 selected through ALPN, use HTTP/1.1
                (route, channel) -> TlsSupport.selectedHttp2(channel)
                        ? Http2Connection.initialize(route, channel, settings, negotiationTimeout)
                        : Http1Connection.initialize(route, channel, settings));
        this.followRedirects = new AtomicBoolean(configuration.isFollowRedirects());
        this.sender = new Sender(pool, settings, configuration.readTimeout(TimeUnit.MILLISECONDS), exchanges, closed,
                followRedirects, configuration.isCookieManagementEnabled()
                        ? cookieStores(createdTls.hasProvider(), settings.rejectPublicSuffixCookies())
                        : null,
                proxies);
        // An engine that is never closed still closes its connections, and shuts down a group it created, once it
        // becomes unreachable. The action captures only the pool and the event loops, never this engine.
        final ConnectionPool createdPool = pool;
        final EventLoops createdEventLoops = eventLoops;
        this.cleanable = EventLoops.whenUnreachable(this, () -> {
            createdPool.close();
            createdEventLoops.close();
        });
    }

    /**
     * Sends the request asynchronously, as {@link #submit(ClientInvocation, boolean, ResultExtractor, ExecutorService)}
     * does with the client's executor.
     * <p>
     * The callback, if not {@code null}, is called after the returned future completes, on the thread that completed
     * it. Exceptions thrown by the callback are ignored. Cancelling the returned future aborts the exchange, and the
     * callback's {@code failed} receives the {@link CancellationException}.
     * </p>
     */
    @Override
    public <T> Future<T> submit(final ClientInvocation request, final boolean buffered,
            final InvocationCallback<T> callback, final ResultExtractor<T> extractor) {
        final CompletableFuture<T> future = submit(request, buffered, extractor, null);
        if (callback != null) {
            future.whenComplete((result, error) -> {
                if (error == null) {
                    callback.completed(result);
                } else {
                    callback.failed(error instanceof CompletionException ? error.getCause() : error);
                }
            });
        }
        return future;
    }

    /**
     * Sends the request asynchronously. No user code runs on the engine's event loop threads.
     * <p>
     * If {@code executorService} is not {@code null}, the entity is written and the extractor runs on it. It is used as
     * is, and no thread contexts are captured, because RESTEasy 8 passes an executor that already applies the contexts
     * of the thread that started the invocation. An executor passed by other code must apply any contexts itself.
     * </p>
     * <p>
     * Without one, the entity is written on the invocation's {@linkplain ClientInvocation#asyncInvocationExecutor()
     * async executor}. The extractor runs on the client builder's executor service if one was set, otherwise on the
     * invocation's async executor. The thread contexts of the calling thread are applied to both.
     * </p>
     * <p>
     * If {@code buffered} is {@code true}, the extractor runs after the whole response has been received, so reading
     * the entity does not wait on the network. Otherwise, it runs when the response head arrives, and the entity is
     * read from the connection as the extractor reads it.
     * </p>
     * <p>
     * The returned future fails with a {@link ProcessingException} if the request cannot be sent or the connection
     * fails before the response head arrives. Exceptions thrown while writing the entity or by the extractor are
     * passed through if they are a {@link ProcessingException} or a {@link WebApplicationException}.
     * </p>
     * <p>
     * Cancelling the returned future, or completing it exceptionally, such as with
     * {@link CompletableFuture#orTimeout(long, TimeUnit)}, aborts the exchange. The HTTP/1.1 connection is closed or
     * the HTTP/2 stream reset, its pool capacity is freed, and the buffered entity is deleted. Completing it with a
     * value aborts the exchange once the response head arrives, and a result extracted after that is closed.
     * </p>
     */
    @Override
    public <T> CompletableFuture<T> submit(final ClientInvocation request, final boolean buffered,
            final ResultExtractor<T> extractor, final ExecutorService executorService) {
        if (closed.get()) {
            return CompletableFuture.failedFuture(closedException());
        }
        final CompletableFuture<T> result = new CompletableFuture<>();
        final Executor requestExecutor = executorService != null ? executorService : request.asyncInvocationExecutor();
        final Executor extractionExecutor = executorService != null ? executorService
                : configuration.executorService().<Executor> map(executor -> executor)
                        .orElseGet(request::asyncInvocationExecutor);
        // The exchange in progress, which changes with each redirect followed
        final AtomicReference<Exchange> current = new AtomicReference<>();
        final CompletableFuture<Exchange> last = new CompletableFuture<>();
        final Runnable extract = () -> extract(request, last, buffered, extractor, result);
        // Contextual executors capture the contexts of the thread that submits a task. The extraction is submitted
        // from an event loop thread, so capture the caller's contexts now. An executor passed to this method already
        // captured them, and capturing again would replace them with the contexts of this thread.
        final Runnable extraction = executorService != null ? offEventLoop(eventLoops, executorService, extract)
                : offEventLoop(eventLoops,
                        ContextCapture.capture(request.getClientConfiguration().getThreadContexts(), extract));
        final Executor resolver = redirectResolver(request, executorService);
        try {
            requestExecutor.execute(() -> {
                final Route route;
                final RequestEncoder.EncodedRequest encoded;
                try {
                    encoded = encode(request);
                    route = route(request.getUri(), encoded);
                } catch (Throwable t) {
                    result.completeExceptionally(passThrough(t));
                    return;
                }
                // A buffered extraction waits for the whole body, so it does no network I/O
                last.thenCompose(exchange -> buffered ? exchange.received() : exchange.response().thenRun(() -> {
                }))
                        .whenComplete((ignored, error) -> {
                            if (result.isDone()) {
                                // The caller completed the result, so nobody waits for the extraction
                                abort(current, last, new CancellationException());
                                return;
                            }
                            try {
                                extractionExecutor.execute(extraction);
                            } catch (RejectedExecutionException e) {
                                final Exchange exchange = current.get();
                                if (exchange != null) {
                                    exchange.cancel(e);
                                }
                                // This runs on the event loop, so complete on another thread to keep the caller's
                                // dependent stages and callbacks off the event loop
                                CompletableFuture
                                        .runAsync(() -> result.completeExceptionally(new ProcessingException(e)));
                            }
                        });
                sender.send(request.getUri(), route, encoded, buffered, 0, false, false, current, last, resolver);
            });
        } catch (RejectedExecutionException e) {
            result.completeExceptionally(new ProcessingException(e));
        }
        // Completing the returned future exceptionally, such as by cancel() or orTimeout(), aborts the exchange: the
        // connection is closed and the entity deleted. On the engine's own failure paths the exchange has already failed
        // or been released, so the abort does nothing, except that a redirect body still being discarded is closed
        // instead of drained.
        result.whenComplete((ignored, error) -> {
            if (error != null) {
                abort(current, last, error);
            }
        });
        return result;
    }

    /**
     * Returns the SSL context of {@code https} targets the {@link org.jboss.resteasy.client.jaxrs.spi.ClientConfigProvider}
     * has no SSL context for.
     *
     * @return the SSL context set on the client builder, else the JDK default, or {@code null} if the JDK default cannot
     *         be created
     */
    @Override
    public SSLContext getSslContext() {
        return tls.sslContext();
    }

    /**
     * Returns the host name verifier that checks the host of each {@code https} connection after its handshake.
     *
     * @return the configured verifier, or {@code null} if HTTPS endpoint identification checks the host
     */
    @Override
    public HostnameVerifier getHostnameVerifier() {
        return configuration.hostnameVerifier().orElse(null);
    }

    /**
     * Sends the request and blocks until the response head arrives. The entity is written on the calling thread.
     * <p>
     * The returned response reads its entity from the connection as the caller reads it. Closing the response
     * returns the connection to the pool if the whole entity has arrived, whether or not it was read. Otherwise the
     * rest of an HTTP/1.1 entity is discarded without blocking the caller, and the connection is closed if more than
     * the read high-water mark of it arrives. The connection of an unfinished {@code text/event-stream} entity is closed
     * without discarding the rest. An HTTP/2 stream is reset instead.
     * </p>
     *
     * @throws ProcessingException if the request cannot be sent, if the connection fails before the response head
     *                             arrives, or if this is called on one of the engine's event loop threads
     */
    @Override
    public Response invoke(final Invocation request) {
        if (eventLoops.inEventLoop()) {
            // The response is read on this thread, so waiting for it here would never end
            throw Messages.MESSAGES.syncRequestOnEventLoop();
        }
        if (closed.get()) {
            throw closedException();
        }
        final ClientInvocation invocation = (ClientInvocation) request;
        final AtomicReference<Exchange> current = new AtomicReference<>();
        final CompletableFuture<Exchange> last = new CompletableFuture<>();
        final RequestEncoder.EncodedRequest encoded = encode(invocation);
        final Route route = route(invocation.getUri(), encoded);
        // The lookups run on this thread while it waits, so they cannot wait for an executor this thread belongs to
        final WaitingThreadExecutor resolver = tls.hasProvider() ? new WaitingThreadExecutor() : null;
        sender.send(invocation.getUri(), route, encoded, false, 0, false, false, current, last, resolver);
        final Exchange exchange;
        final HttpResponse head;
        try {
            exchange = resolver == null ? last.get() : resolver.runUntilDone(last);
            head = exchange.response().get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            abort(current, last, e);
            throw Messages.MESSAGES.interruptedWaitingForResponse(e);
        } catch (ExecutionException e) {
            throw toProcessingException(e.getCause());
        } finally {
            if (resolver != null) {
                resolver.shutdown();
            }
        }
        return new NettyClientResponse(invocation, exchange, head);
    }

    @Override
    public boolean isFollowRedirects() {
        return followRedirects.get();
    }

    @Override
    public void setFollowRedirects(final boolean followRedirects) {
        this.followRedirects.set(followRedirects);
    }

    /**
     * Closes the engine. Calling this more than once has no further effect.
     * <p>
     * Requests made after the engine is closed fail with a {@link ProcessingException}. Requests in flight fail with
     * a {@link ProcessingException}, and a caller reading a response body gets an {@link java.io.IOException} once
     * the data that already arrived is read. All connections are closed. An event loop group the engine created is
     * shut down within a bounded time. A group supplied through {@link NettyClientProperties#EVENT_LOOP_GROUP} is not
     * shut down.
     * </p>
     */
    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        for (Exchange exchange : exchanges) {
            exchange.fail(closedException());
        }
        // Closes the pool and the event loops
        cleanable.clean();
    }

    ConnectionPool pool() {
        return pool;
    }

    EventLoopGroup eventLoopGroup() {
        return eventLoops.group();
    }

    // Closes the request if it has no route, because the caller then never sends it
    private Route route(final URI uri, final RequestEncoder.EncodedRequest request) {
        try {
            return proxies.route(uri, request.headers());
        } catch (IllegalArgumentException e) {
            request.close();
            throw new ProcessingException(e);
        } catch (RuntimeException | Error e) {
            request.close();
            throw e;
        }
    }

    /**
     * Returns the executor that looks up the routes of an asynchronous invocation's {@code https} redirects, or
     * {@code null} if the routes do not ask a {@link org.jboss.resteasy.client.jaxrs.spi.ClientConfigProvider}.
     * <p>
     * The executor runs each lookup on {@code executorService} as is, if it is not {@code null}. Otherwise it uses the
     * invocation's async executor, with the thread contexts of the thread that calls this method. Call it on the
     * thread that sends the request. It then holds one pending task, which is enough because the redirects of a request
     * are followed one after the other.
     * </p>
     */
    private Executor redirectResolver(final ClientInvocation invocation, final ExecutorService executorService) {
        if (!tls.hasProvider()) {
            return null;
        }
        if (executorService != null) {
            // Reachable from the event loop, so it must not capture this engine
            final EventLoops loops = eventLoops;
            return task -> executorService.execute(offEventLoop(loops, executorService, task));
        }
        final AtomicReference<Runnable> next = new AtomicReference<>();
        final Runnable withContexts = offEventLoop(eventLoops,
                ContextCapture.capture(invocation.getClientConfiguration().getThreadContexts(),
                        () -> next.getAndSet(null).run()));
        final Executor executor = invocation.asyncInvocationExecutor();
        // Reachable from the event loop, so it must not capture this engine
        return task -> {
            next.set(task);
            executor.execute(withContexts);
        };
    }

    /**
     * Returns the function that finds the cookie store of a route. It is called from several threads, and is reachable
     * from the event loop, so it must not capture an engine.
     */
    private static Function<Route, CookieSupport> cookieStores(final boolean perSslContext,
            final boolean rejectPublicSuffixes) {
        if (!perSslContext) {
            final CookieSupport shared = new CookieSupport(rejectPublicSuffixes);
            return route -> shared;
        }
        // An SSL context can hold a client certificate, so each one can be a different identity. The keys are weak, so
        // the cookies go away with the context. The key of http routes is null, which a WeakHashMap allows.
        final Map<SSLContext, CookieSupport> stores = Collections.synchronizedMap(new WeakHashMap<>());
        return route -> stores.computeIfAbsent(route.sslContext(), context -> new CookieSupport(rejectPublicSuffixes));
    }

    private static void abort(final AtomicReference<Exchange> current, final CompletableFuture<Exchange> last,
            final Throwable cause) {
        // Set before the current exchange is read, so an exchange created after this aborts itself
        last.completeExceptionally(cause);
        final Exchange exchange = current.get();
        if (exchange != null) {
            exchange.cancel(cause);
        }
    }

    private static <T> void extract(final ClientInvocation request, final CompletableFuture<Exchange> last,
            final boolean buffered, final ResultExtractor<T> extractor, final CompletableFuture<T> result) {
        final Exchange exchange;
        try {
            exchange = last.join();
        } catch (CompletionException | CancellationException e) {
            result.completeExceptionally(toProcessingException(e instanceof CompletionException ? e.getCause() : e));
            return;
        }
        final HttpResponse head;
        try {
            head = exchange.response().join();
            if (buffered) {
                // The head arrived but the body did not, so the extractor would only read a failed body
                exchange.received().join();
            }
        } catch (CompletionException | CancellationException e) {
            // join() throws a cancellation as it is, and wraps any other failure
            final Throwable cause = e instanceof CompletionException ? e.getCause() : e;
            // The exchange already failed, so this only releases any part of the body that did arrive
            exchange.cancel(cause);
            result.completeExceptionally(toProcessingException(cause));
            return;
        }
        final NettyClientResponse response = new NettyClientResponse(request, exchange, head);
        try {
            // The caller may have completed the result already, so the extracted value would have no owner
            completeOrClose(result, extractor.extractResult(response));
        } catch (Throwable t) {
            try {
                response.close();
            } catch (RuntimeException suppressed) {
                t.addSuppressed(suppressed);
            }
            result.completeExceptionally(passThrough(t));
        }
    }

    /**
     * Returns a task that runs the given task, unless it is called on one of the event loop threads. There it passes
     * the task to the common pool instead. An executor can run a task on the thread that submits it, as
     * {@link java.util.concurrent.ThreadPoolExecutor.CallerRunsPolicy} does, and a task that waits for the response
     * body on an event loop would never end.
     */
    private static Runnable offEventLoop(final EventLoops eventLoops, final Runnable task) {
        return () -> {
            if (eventLoops.inEventLoop()) {
                CompletableFuture.runAsync(task);
            } else {
                task.run();
            }
        };
    }

    /**
     * Returns a task for an executor that applies thread contexts itself. If the executor runs it on one of the event
     * loop threads, the task goes back to the executor from the common pool, so it still runs with those contexts. It
     * checks again each time, because the executor can queue it behind the task still running on the event loop.
     */
    private static Runnable offEventLoop(final EventLoops eventLoops, final Executor executor, final Runnable task) {
        return new Runnable() {
            @Override
            public void run() {
                if (!eventLoops.inEventLoop()) {
                    task.run();
                    return;
                }
                CompletableFuture.runAsync(() -> {
                    try {
                        executor.execute(this);
                    } catch (RejectedExecutionException e) {
                        // The executor accepted the task before, and nothing else would complete the invocation
                        task.run();
                    }
                });
            }
        };
    }

    private static ProcessingException closedException() {
        return Messages.MESSAGES.clientClosed();
    }

    private static RequestEncoder.EncodedRequest encode(final ClientInvocation invocation) {
        try {
            return RequestEncoder.encode(invocation);
        } catch (RuntimeException e) {
            // Netty rejects an invalid method, header name or header value with an IllegalArgumentException
            throw (RuntimeException) passThrough(e);
        }
    }

    private static ProcessingException toProcessingException(final Throwable cause) {
        if (cause instanceof ProcessingException processingException) {
            return processingException;
        }
        return new ProcessingException(cause);
    }

    private static Throwable passThrough(final Throwable cause) {
        if (cause instanceof WebApplicationException) {
            return cause;
        }
        return toProcessingException(cause);
    }

    // Completes the future with the value, or closes the value when the future was already completed, because nothing
    // else would own it then
    private static <T> void completeOrClose(final CompletableFuture<T> future, final T value) {
        if (!future.complete(value) && value instanceof AutoCloseable closeable) {
            try {
                closeable.close();
            } catch (Exception e) {
                LogMessages.LOGGER.debug("Failed to close an extracted value the caller no longer waits for", e);
            }
        }
    }

    /**
     * Sends requests and follows their redirects. The callbacks it leaves on an exchange can stay reachable from an
     * event loop thread while the exchange is unfinished, so this class must never reference the engine. Otherwise
     * an engine that is never closed would never become unreachable.
     */
    private static final class Sender {
        // Requests that can be sent again after a stale connection, because sending them twice has the effect of once
        private static final Set<HttpMethod> IDEMPOTENT = Set.of(HttpMethod.GET, HttpMethod.HEAD, HttpMethod.OPTIONS,
                HttpMethod.PUT, HttpMethod.DELETE, HttpMethod.TRACE);

        private final ConnectionPool pool;
        private final EngineSettings settings;
        private final long readTimeout;
        private final Set<Exchange> exchanges;
        private final AtomicBoolean closed;
        private final AtomicBoolean followRedirects;
        // Null when cookie management is off
        private final Function<Route, CookieSupport> cookieStores;
        private final ProxySupport proxies;

        private Sender(final ConnectionPool pool, final EngineSettings settings, final long readTimeout,
                final Set<Exchange> exchanges, final AtomicBoolean closed, final AtomicBoolean followRedirects,
                final Function<Route, CookieSupport> cookieStores, final ProxySupport proxies) {
            this.pool = pool;
            this.settings = settings;
            this.readTimeout = readTimeout;
            this.exchanges = exchanges;
            this.closed = closed;
            this.followRedirects = followRedirects;
            this.cookieStores = cookieStores;
            this.proxies = proxies;
        }

        /**
         * Sends a request and follows its redirects while redirects are followed. Each exchange is set in
         * {@code current} before it starts, so an abort reaches the exchange in progress.
         * <p>
         * Each request is closed by its exchange. The response body of a redirect is discarded. With cookie
         * management on, the stored cookies are added to each request, and the cookies each response sets, including
         * a redirect, are stored. The next request of a redirect is built from the request without the stored
         * cookies, so they are added again for the new URI.
         * </p>
         *
         * @param uri           the URI to send the request to
         * @param route         the route for the URI
         * @param request       the request
         * @param buffered      whether the exchanges are buffered
         * @param redirects     the number of redirects already followed
         * @param retried       {@code true} if this request was already sent once and failed on a stale connection or
         *                      was not processed by the server, so it is not sent again
         * @param newConnection {@code true} to send the request on a connection no exchange used before, because it
         *                      failed on a stale connection and the route's other idle connections may be stale too
         * @param current       receives each exchange created
         * @param last          completed with the exchange whose response head is the final response, once that head
         *                      arrives or the exchange fails. It fails if a redirect cannot be followed.
         * @param resolver      runs the route lookup of each {@code https} redirect, or {@code null} to look the route up
         *                      on the thread that follows the redirect. It is {@code null} unless the routes ask a
         *                      {@link org.jboss.resteasy.client.jaxrs.spi.ClientConfigProvider}.
         */
        void send(final URI uri, final Route route, final RequestEncoder.EncodedRequest request,
                final boolean buffered, final int redirects, final boolean retried, final boolean newConnection,
                final AtomicReference<Exchange> current, final CompletableFuture<Exchange> last,
                final Executor resolver) {
            final CookieSupport cookies = cookieStores == null ? null : cookieStores.apply(route);
            final Exchange exchange = new Exchange(pool, route, uri,
                    cookies == null ? request : cookies.addTo(uri, request),
                    buffered, readTimeout, settings.readHighWaterMark(), settings.expectContinueTimeout().toMillis());
            current.set(exchange);
            if (last.isDone()) {
                // Aborted before this exchange existed, so the abort could not reach it
                exchange.cancel(new CancellationException());
                return;
            }
            final int maxRedirects = settings.maxRedirects();
            exchange.response().whenComplete((head, error) -> {
                // A request the server did not process is sent again whatever its method
                if (error != null && !retried && (exchange.failedUnprocessed()
                        || exchange.failedOnStaleConnection() && IDEMPOTENT.contains(request.method()))) {
                    retry(uri, route, request, buffered, redirects, exchange, current, last, resolver);
                    return;
                }
                if (error == null && cookies != null) {
                    cookies.store(uri, head);
                }
                if (error != null || !followRedirects.get()) {
                    last.complete(exchange);
                    return;
                }
                final RedirectPolicy.Redirect redirect;
                try {
                    redirect = RedirectPolicy.next(uri, request, head, redirects, maxRedirects,
                            proxies.proxied());
                } catch (RuntimeException e) {
                    exchange.discard();
                    last.completeExceptionally(e);
                    return;
                }
                if (redirect == null) {
                    last.complete(exchange);
                    return;
                }
                exchange.discard();
                // Once the connection of the redirect is back in the pool, so the next request can reuse it
                exchange.finished().whenComplete((ignored, finishError) -> {
                    // The body failed while it was discarded, such as by the read timeout
                    if (exchange.received().isCompletedExceptionally()) {
                        redirect.request().close();
                        exchange.received().whenComplete((none, discardError) -> last.completeExceptionally(discardError));
                        return;
                    }
                    if (resolver == null || !"https".equalsIgnoreCase(redirect.uri().getScheme())) {
                        follow(redirect, buffered, redirects, current, last, resolver);
                        return;
                    }
                    // The provider is user code, so it does not run on the event loop
                    try {
                        resolver.execute(() -> follow(redirect, buffered, redirects, current, last, resolver));
                    } catch (RejectedExecutionException e) {
                        redirect.request().close();
                        last.completeExceptionally(new ProcessingException(e));
                    }
                });
            });
            if (register(exchange)) {
                exchange.start(newConnection);
            }
        }

        /**
         * Sends the request once more, after the exchange failed on a stale connection or the server sent
         * {@code GOAWAY} without processing it. Must run before the failed
         * exchange closes its request, so the entity can still be shared. If the entity was already deleted,
         * {@code last} completes with the failed exchange.
         */
        private void retry(final URI uri, final Route route, final RequestEncoder.EncodedRequest request,
                final boolean buffered, final int redirects, final Exchange failed,
                final AtomicReference<Exchange> current, final CompletableFuture<Exchange> last,
                final Executor resolver) {
            final RequestEncoder.EncodedRequest again;
            try {
                again = request.share();
            } catch (IOException e) {
                last.complete(failed);
                return;
            }
            // Once the stale connection has left the pool
            final boolean newConnection = failed.failedOnStaleConnection();
            failed.finished().whenComplete((ignored, error) -> send(uri, route, again, buffered, redirects, true,
                    newConnection, current, last, resolver));
        }

        /**
         * Sends the next request of a redirect. If the route of the redirect URI cannot be found, the request is
         * closed and {@code last} fails.
         */
        private void follow(final RedirectPolicy.Redirect redirect, final boolean buffered, final int redirects,
                final AtomicReference<Exchange> current, final CompletableFuture<Exchange> last,
                final Executor resolver) {
            // The policy only returns an http or https URI with a host, which has a route unless the provider fails
            // or the JDK default SSL context cannot be created
            final Route next;
            try {
                next = proxies.route(redirect.uri(), redirect.request().headers());
            } catch (RuntimeException | Error e) {
                // Runs in a callback whose own failure nobody reads, so a throw would leave last incomplete
                redirect.request().close();
                last.completeExceptionally(toProcessingException(e));
                return;
            }
            send(redirect.uri(), next, redirect.request(), buffered, redirects + 1, false, false, current, last,
                    resolver);
        }

        /**
         * Tracks an exchange until it finishes, so {@link NettyClientHttpEngine#close()} can fail it. An exchange
         * registered after the engine closed, or after its event loop group started to shut down, is failed at once.
         *
         * @return {@code true} if the exchange can start, or {@code false} if it was failed because the engine is
         *         closed or its event loop group is shutting down
         */
        private boolean register(final Exchange exchange) {
            exchanges.add(exchange);
            exchange.finished().whenComplete((ignored, error) -> exchanges.remove(exchange));
            // close() sets the flag before it fails the registered exchanges, so one of the two sees this exchange
            if (closed.get()) {
                exchange.fail(closedException());
                return false;
            }
            // A group supplied with EVENT_LOOP_GROUP can be shut down while the engine is open
            if (pool.groupShuttingDown()) {
                exchange.fail(Messages.MESSAGES.eventLoopGroupShutDown());
                return false;
            }
            return true;
        }
    }

    /**
     * Captures the thread contexts of the calling thread in a task, to run the task later on another thread.
     * <p>
     * A contextual executor wraps each task it is given with the contexts of the submitting thread. This executor
     * keeps the wrapped task instead of running it.
     * </p>
     */
    private static final class ContextCapture extends AbstractExecutorService {
        private Runnable captured;

        @Override
        public void execute(final Runnable command) {
            captured = command;
        }

        @Override
        public void shutdown() {
        }

        @Override
        public List<Runnable> shutdownNow() {
            return List.of();
        }

        @Override
        public boolean isShutdown() {
            return false;
        }

        @Override
        public boolean isTerminated() {
            return false;
        }

        @Override
        public boolean awaitTermination(final long timeout, final TimeUnit unit) {
            return false;
        }

        static Runnable capture(final ThreadContexts threadContexts, final Runnable task) {
            final ContextCapture capture = new ContextCapture();
            ContextualExecutors.wrap(capture, true, threadContexts).execute(task);
            return capture.captured;
        }
    }

    /**
     * Runs the route lookups of a sync invocation's redirects on the thread that waits for the response. A lookup
     * queued on the client executor could wait forever when the waiting thread is that executor's only thread.
     */
    private static final class WaitingThreadExecutor implements Executor {
        private static final Runnable DONE = () -> {
        };
        private final BlockingQueue<Runnable> tasks = new LinkedBlockingQueue<>();
        private boolean shutdown;

        @Override
        public synchronized void execute(final Runnable task) {
            if (shutdown) {
                throw new RejectedExecutionException();
            }
            tasks.add(task);
        }

        /**
         * Runs the queued lookups until the final exchange is known.
         */
        Exchange runUntilDone(final CompletableFuture<Exchange> last) throws InterruptedException, ExecutionException {
            last.whenComplete((exchange, error) -> tasks.add(DONE));
            Runnable task;
            while ((task = tasks.take()) != DONE) {
                task.run();
            }
            return last.get();
        }

        /**
         * Rejects new lookups and runs the queued ones. After an abort, a queued lookup sends nothing and closes its
         * request, because the invocation is complete.
         */
        void shutdown() {
            synchronized (this) {
                shutdown = true;
            }
            Runnable task;
            while ((task = tasks.poll()) != null) {
                task.run();
            }
        }
    }
}
