/*
 * Copyright The RESTEasy Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.resteasy.netty.client.internal;

import java.net.URI;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.EventLoop;
import io.netty.handler.codec.PrematureChannelClosureException;
import io.netty.handler.codec.http.HttpContent;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.handler.codec.http2.Http2Error;
import io.netty.handler.codec.http2.Http2Exception;
import io.netty.handler.codec.http2.StreamBufferingEncoder;
import io.netty.util.concurrent.Future;
import io.netty.util.concurrent.ScheduledFuture;

import dev.resteasy.netty.client.i18n.Messages;

/**
 * One request and its response on a pooled connection.
 * <p>
 * The exchange holds its exchange slot until the response is complete and the caller no longer needs the connection.
 * A response without an entity, or with an empty body, releases the slot when it completes. Otherwise the slot is
 * released when the caller reads the body to the end or closes it. An HTTP/1.1 connection is reused only if the request
 * was written, the response was complete, the caller read the whole body, the response did not switch protocols, and
 * neither the request nor the response asked to close the connection. On HTTP/2, the exchange runs on its own stream,
 * and a stream that did not complete is reset without closing the connection.
 * </p>
 *
 * @author <a href="mailto:jperkins@ibm.com">James R. Perkins</a>
 */
public final class Exchange {
    // The rest of a discarded body is drained only so the connection can be reused, which is not worth a long wait
    private static final long DRAIN_TIMEOUT_MILLIS = 1000;
    private final ConnectionPool pool;
    private final Route route;
    private final URI uri;
    private final RequestEncoder.EncodedRequest request;
    private final CompletableFuture<HttpResponse> response = new CompletableFuture<>();
    private final CompletableFuture<Void> received = new CompletableFuture<>();
    private final CompletableFuture<Void> finished = new CompletableFuture<>();
    private final ResponseBodyInputStream body;
    private final boolean buffered;
    private final long readTimeout;
    private final long highWaterMark;
    private final long expectContinueTimeout;
    // Guarded by this
    private PooledConnection connection;
    private boolean released;
    // Written on the event loop, read when the exchange is released
    private volatile boolean writeComplete;
    private volatile boolean responseComplete;
    private volatile boolean noEntity;
    private volatile boolean keepAlive = true;
    private volatile boolean eventStream;
    private volatile boolean discarding;
    private volatile Future<PooledConnection> acquiring;
    private volatile boolean reusedConnection;
    private volatile boolean responseStarted;
    private volatile boolean staleConnection;
    private volatile boolean unprocessed;
    // Event loop only. The channel this exchange runs on: the connection's channel, or its HTTP/2 stream.
    private Channel stream;
    private ExchangeHandler handler;
    private boolean interim;
    private boolean bodyReceived;
    private boolean headReceived;
    private boolean requestStopped;
    private long discardedBytes;
    private ReadTimeoutHandler readTimeoutHandler;
    private ContinueSupport expectContinue;
    private ScheduledFuture<?> drainDeadline;

    /**
     * Creates an exchange. It does nothing until {@link #start(boolean)}.
     *
     * @param pool                  the pool to acquire a connection from
     * @param route                 the route to send the request on
     * @param uri                   the request URI, which names the target of a request through a proxy
     * @param request               the request, which the exchange closes when it completes
     * @param buffered              {@code true} to receive the whole body without pausing, because the caller
     *                              reads it only after {@link #received()} completes. The connection is released
     *                              once the whole body is received, before the caller reads it. Otherwise reading
     *                              from the connection pauses while the caller is not reading.
     * @param readTimeout           the read timeout in milliseconds, or 0 or less for none. It limits the wait for the
     *                              response head after the request is written, each wait of a body read, and, for a buffered
     *                              exchange, each gap in receiving the body.
     * @param highWaterMark         the number of unread response bytes above which an exchange that is not buffered stops
     *                              reading from the connection until the caller reads
     * @param expectContinueTimeout the wait in milliseconds for {@code 100 Continue} before the entity of a request
     *                              with {@code Expect: 100-continue} is sent
     */
    public Exchange(final ConnectionPool pool, final Route route, final URI uri,
            final RequestEncoder.EncodedRequest request,
            final boolean buffered, final long readTimeout, final long highWaterMark,
            final long expectContinueTimeout) {
        this.pool = pool;
        this.route = route;
        this.uri = uri;
        this.request = request;
        this.buffered = buffered;
        this.readTimeout = readTimeout;
        this.highWaterMark = highWaterMark;
        this.expectContinueTimeout = expectContinueTimeout;
        this.body = new ResponseBodyInputStream(buffered ? Long.MAX_VALUE : highWaterMark, this::updateAutoRead,
                readTimeout, this::readTimedOut, this::bodyFinished, this::onConnectionEventLoop);
    }

    /**
     * Acquires a connection for the route and sends the request. The result is reported through
     * {@link #response()}.
     *
     * @param newConnection {@code true} to send the request on a connection that no exchange used before
     */
    public void start(final boolean newConnection) {
        acquiring = pool.acquire(route, newConnection);
        acquiring.addListener((Future<PooledConnection> future) -> {
            if (future.isSuccess()) {
                onAcquired(future.getNow());
            } else {
                fail(future.cause());
            }
        });
    }

    /**
     * Returns the response head.
     *
     * @return a future that completes with the final response head, or fails if the exchange fails before the head
     *         arrives
     */
    public CompletableFuture<HttpResponse> response() {
        return response;
    }

    /**
     * Returns a future that completes when the whole response has been received, which can be before the caller
     * reads the body.
     *
     * @return a future that completes when the response ends, or fails if the exchange fails before then
     */
    public CompletableFuture<Void> received() {
        return received;
    }

    /**
     * Returns a future that completes once the exchange gives up its connection: when it fails, or when the response
     * is complete and the caller no longer needs the body.
     *
     * @return a future that completes when the exchange is finished. It never fails.
     */
    public CompletableFuture<Void> finished() {
        return finished;
    }

    /**
     * Fails the exchange and closes its HTTP/1.1 connection or resets its HTTP/2 stream, unless the response is already
     * complete. The body is closed, because the caller of a cancelled exchange never reads it.
     *
     * @param cause the reason for cancelling
     */
    public void cancel(final Throwable cause) {
        fail(cause);
        body.close();
    }

    /**
     * Discards the response body, for a response the caller does not read. The connection is returned to the pool
     * once the rest of the body arrives. It is closed instead if more than the high-water mark of the body is still
     * to arrive, if the rest of the body does not arrive within one second, or if the connection cannot be reused.
     * The connection of a {@code text/event-stream} response is closed without waiting, because the server can keep
     * the stream open without an end. Only valid after {@link #response()} completes.
     */
    public void discard() {
        discarding = true;
        // Releases the data that already arrived. Later data is released as it arrives.
        body.close();
        if (!keepAlive || eventStream) {
            // The connection is closed when the exchange ends, so the rest of the body is not read
            release(false);
            return;
        }
        onEventLoop(channel -> {
            // Reading may have been paused for the reader, which is gone
            channel.config().setAutoRead(true);
            // No reader times the waits for the rest of the body, so a body that stalls fails the exchange
            if (!responseComplete) {
                armReadTimeout();
                // A body that trickles in re-arms the read timeout with each chunk, so the drain also has a deadline
                drainDeadline = channel.eventLoop().schedule(() -> release(false), DRAIN_TIMEOUT_MILLIS,
                        TimeUnit.MILLISECONDS);
            }
        });
        if (responseComplete) {
            release(true);
        }
    }

    /**
     * Returns {@code true} if the exchange failed because a reused connection closed or failed before any part of the
     * response arrived. The server may have closed the idle connection as the request was sent, so the request can be
     * sent again on another connection if its method is idempotent.
     *
     * @return {@code true} if the exchange failed on a stale connection
     */
    public boolean failedOnStaleConnection() {
        return staleConnection;
    }

    /**
     * Returns {@code true} if the exchange failed because the server sent {@code GOAWAY} without processing its
     * HTTP/2 stream. The request can be sent again on another connection, whatever its method.
     *
     * @return {@code true} if the server did not process the request
     */
    public boolean failedUnprocessed() {
        return unprocessed;
    }

    /**
     * Fails the exchange and closes its HTTP/1.1 connection or resets its HTTP/2 stream, unless the response is already
     * complete. A caller reading the body reads the data that already arrived, then gets an
     * {@link java.io.IOException} with this cause.
     *
     * @param cause the reason for the failure
     */
    public void fail(final Throwable cause) {
        if (responseComplete) {
            return;
        }
        received.completeExceptionally(cause);
        if (response.completeExceptionally(cause)) {
            // Nobody gets the body, so release anything that arrives before the handler is detached
            body.close();
        } else {
            body.fail(cause);
        }
        release(false);
    }

    /**
     * Returns {@code false} for a response that cannot have an entity: a response to {@code HEAD}, a {@code 204} or
     * a {@code 304}. Only valid after {@link #response()} completes.
     *
     * @return {@code true} if the response has an entity stream
     */
    boolean hasEntity() {
        return !noEntity;
    }

    /**
     * Returns whether the exchange runs on an HTTP/2 connection. Only valid after {@link #response()} completes.
     *
     * @return {@code true} if the exchange runs on an HTTP/2 stream
     */
    boolean http2() {
        return connection instanceof Http2Connection;
    }

    /**
     * Returns the response body. Closing it, or reading it to the end, finishes the exchange.
     *
     * @return the response body stream
     */
    ResponseBodyInputStream body() {
        return body;
    }

    /**
     * Fails the exchange because the server did not process its HTTP/2 stream: the stream is above the last stream id
     * of a {@code GOAWAY}, or was reset with {@code REFUSED_STREAM}.
     *
     * @param cause the failure
     */
    void notProcessed(final Throwable cause) {
        unprocessed = true;
        fail(cause);
    }

    /**
     * Fails the exchange because its connection closed or failed. If Netty refused to open the HTTP/2 stream, the
     * request never reached the server, so the exchange is marked as not processed instead.
     *
     * @param cause the connection failure
     */
    void connectionLost(final Throwable cause) {
        // Netty refuses a new stream above the last stream id of a GOAWAY, or above the server's
        // SETTINGS_MAX_CONCURRENT_STREAMS, when either arrives after the connection was leased
        if (!responseStarted && refusedStream(cause)) {
            notProcessed(cause);
            return;
        }
        if (reusedConnection && !responseStarted) {
            staleConnection = true;
        }
        fail(cause);
    }

    /**
     * Handles a reset of the HTTP/2 stream with {@code NO_ERROR}. After the response head, the server is asking the
     * client to stop sending the request (RFC 9113 section 8.1): the request is not sent further, and the response
     * stays readable. A stream that ends before the response is complete still fails the exchange. Before the
     * response head, the reset fails the exchange.
     *
     * @param cause the failure, used when the response head has not arrived
     */
    void resetWithoutError(final Throwable cause) {
        if (headReceived) {
            requestStopped = true;
        } else {
            fail(cause);
        }
    }

    void onResponse(final HttpResponse head) {
        if (afterResponse()) {
            return;
        }
        if (head.decoderResult().isFailure()) {
            final Throwable cause = head.decoderResult().cause();
            if (cause instanceof PrematureChannelClosureException) {
                // The connection closed in the middle of the head, which is how a stale connection fails
                connectionLost(cause);
            } else {
                responseStarted = true;
                fail(cause);
            }
            return;
        }
        responseStarted = true;
        final int code = head.status().code();
        if (code >= 100 && code < 200 && code != 101) {
            // An interim response, such as 100 Continue. The final response follows.
            interim = true;
            if (code == 100 && expectContinue != null) {
                expectContinue.proceed();
            }
            // Until the request is written, the wait for the response has not started
            if (writeComplete) {
                armReadTimeout();
            }
            return;
        }
        headReceived = true;
        // The server answered without asking for the entity, so the connection is in the middle of the request
        final boolean entitySkipped = expectContinue != null && expectContinue.skip();
        // A buffered exchange keeps waiting for the body. Otherwise the body reads have their own timeout.
        if (buffered) {
            armReadTimeout();
        } else {
            disarmReadTimeout();
        }
        noEntity = HttpMethod.HEAD.equals(request.method()) || code == 101 || code == 204 || code == 304;
        final CharSequence mimeType = HttpUtil.getMimeType(head);
        eventStream = mimeType != null && HttpHeaderValues.TEXT_EVENT_STREAM.contentEqualsIgnoreCase(mimeType);
        // Either side can ask to close the connection after this exchange. After a 101 the connection no longer
        // speaks HTTP/1.1, so it cannot carry another exchange.
        keepAlive = !entitySkipped && code != 101 && HttpUtil.isKeepAlive(head)
                && !request.headers().containsValue(HttpHeaderNames.CONNECTION, HttpHeaderValues.CLOSE, true);
        response.complete(head);
    }

    void onContent(final HttpContent content) {
        if (afterResponse()) {
            return;
        }
        if (content.decoderResult().isFailure()) {
            fail(content.decoderResult().cause());
            return;
        }
        if (interim) {
            if (content instanceof LastHttpContent) {
                interim = false;
            }
            return;
        }
        final ByteBuf buffer = content.content();
        if (discarding && !(content instanceof LastHttpContent)) {
            discardedBytes += buffer.readableBytes();
            if (discardedBytes > highWaterMark) {
                // Draining a large body costs more than a new connection
                release(false);
                return;
            }
        }
        if (buffer.isReadable() && !noEntity) {
            bodyReceived = true;
            body.offer(buffer.retain());
        }
        if ((buffered || discarding) && !(content instanceof LastHttpContent)) {
            armReadTimeout();
        }
        if (content instanceof LastHttpContent) {
            disarmReadTimeout();
            responseComplete = true;
            body.end();
            // A buffered body is all in the body stream now, so a response the caller keeps open does not hold the
            // connection. Released before the response is reported received, so the connection is free by the time
            // the extraction starts.
            if (buffered || noEntity || !bodyReceived || discarding) {
                release(true);
            }
            received.complete(null);
        }
    }

    // Runs on the event loop of the connection
    private void onAcquired(final PooledConnection acquired) {
        final boolean abandoned;
        synchronized (this) {
            abandoned = released;
            if (!abandoned) {
                connection = acquired;
            }
        }
        if (abandoned) {
            pool.release(acquired);
            return;
        }
        // An HTTP/2 stream fails with its connection whether or not the connection was reused, and is not sent again
        reusedConnection = acquired instanceof Http1Connection && acquired.reused();
        acquired.newStream().addListener((Future<Channel> opened) -> {
            if (opened.isSuccess()) {
                onStream(acquired, opened.getNow());
            } else {
                connectionLost(opened.cause());
            }
        });
    }

    // Runs on the event loop of the connection
    private void onStream(final PooledConnection acquired, final Channel opened) {
        if (owned() == null) {
            // Released while the stream was opened, so nobody uses it
            acquired.endStream(opened, false);
            return;
        }
        final ExchangeHandler found = opened.pipeline().get(ExchangeHandler.class);
        if (found == null) {
            // The connection closed after the pool handed it out and its pipeline was torn down, so nothing was sent
            acquired.endStream(opened, false);
            connectionLost(Messages.MESSAGES.connectionClosedBeforeResponse());
            return;
        }
        stream = opened;
        handler = found;
        handler.begin(this);
        if (readTimeout > 0) {
            readTimeoutHandler = new ReadTimeoutHandler(opened.eventLoop(), readTimeout, this::readTimedOut);
        }
        final RequestEncoder.EncodedRequest sent = request.forRoute(uri, acquired.route());
        if (sent.entity() != null && ContinueSupport.expectsContinue(sent.headers())) {
            expectContinue = new ContinueSupport(opened, sent, expectContinueTimeout, this::onWritten);
            expectContinue.start();
        } else {
            sent.writeTo(opened).addListener((ChannelFuture future) -> onWritten(future));
        }
    }

    private void onWritten(final ChannelFuture future) {
        if (future.isSuccess()) {
            writeComplete = true;
            // The wait for the response head starts once the request is written
            if (!headReceived) {
                armReadTimeout();
            }
        } else if (!requestStopped) {
            connectionLost(future.cause());
        }
    }

    /**
     * Fails the exchange after a read timeout. The connection takes no new exchanges, so an HTTP/2 connection whose
     * server stopped responding is closed once its other streams end, and new requests use another connection. Until
     * then it no longer counts against the limits of the pool.
     */
    private void readTimedOut(final Throwable cause) {
        final PooledConnection current = owned();
        if (current != null) {
            current.markNotReusable();
            if (current instanceof Http2Connection) {
                current.changed();
            }
        }
        fail(cause);
    }

    private void armReadTimeout() {
        if (readTimeoutHandler != null) {
            readTimeoutHandler.arm();
        }
    }

    private void disarmReadTimeout() {
        if (readTimeoutHandler != null) {
            readTimeoutHandler.disarm();
        }
    }

    /**
     * Pauses or resumes reading from the connection to match the body. The change is made on the event loop, which
     * orders it with the release task, so a late call cannot change the connection after it is released.
     */
    private void updateAutoRead() {
        onEventLoop(channel -> channel.config().setAutoRead(discarding || !body.isPaused()));
    }

    /**
     * Runs the task with the exchange's channel on the event loop of the connection, if the exchange still owns the
     * connection then and its channel is open. The release task also runs on the event loop, so the task cannot change
     * the channel after it is released.
     */
    private void onEventLoop(final Consumer<Channel> task) {
        final PooledConnection current = owned();
        if (current == null) {
            return;
        }
        final Runnable owned = () -> {
            // After the release the connection belongs to the pool, or to the next exchange
            if (owned() != null && stream != null) {
                task.accept(stream);
            }
        };
        final EventLoop eventLoop = current.channel().eventLoop();
        if (eventLoop.inEventLoop()) {
            owned.run();
        } else {
            try {
                eventLoop.execute(owned);
            } catch (RejectedExecutionException ignore) {
                // The event loop is shutting down and closes the connection
            }
        }
    }

    private void bodyFinished(final boolean drained) {
        // A discarded body is released when the response ends, not when the stream is closed
        if (discarding) {
            return;
        }
        if (drained || responseComplete) {
            // The stream released the unread buffers, so a response that ended leaves the connection clean
            release(true);
        } else if (owned() instanceof Http1Connection) {
            // Draining the rest of the body is cheaper than a new connection. The drain closes the connection once
            // more than the high-water mark arrives.
            discard();
        } else {
            // Resets the HTTP/2 stream, which leaves the connection open. Does nothing if the exchange failed.
            release(false);
        }
    }

    private synchronized PooledConnection owned() {
        return released ? null : connection;
    }

    /**
     * Returns whether the response is already complete. On HTTP/1.1, anything that arrives after it, such as a
     * {@code 408} a server sends before it closes the connection or data the decoder cannot parse, belongs to no
     * request. The connection no longer matches requests to responses, so it is closed when the exchange ends instead
     * of being reused.
     *
     * @return {@code true} if the message must be ignored
     */
    private boolean afterResponse() {
        if (responseComplete) {
            keepAlive = false;
            return true;
        }
        return false;
    }

    private boolean onConnectionEventLoop() {
        final PooledConnection current = owned();
        return current != null && current.channel().eventLoop().inEventLoop();
    }

    private void release(final boolean reusable) {
        final PooledConnection current;
        synchronized (this) {
            if (released) {
                return;
            }
            released = true;
            current = connection;
        }
        // Deletes the entity's temp file once the write, if any, stops reading it
        request.close();
        if (current == null) {
            // Stops a wait for a connection, so the pool does not open one for nobody
            final Future<PooledConnection> pending = acquiring;
            if (pending != null) {
                pending.cancel(false);
            }
            finished.complete(null);
            return;
        }
        final Runnable task = () -> {
            // Decided on the event loop, after any message already read for this exchange marked the connection
            final boolean complete = reusable && writeComplete && responseComplete && keepAlive;
            try {
                disarmReadTimeout();
                if (drainDeadline != null) {
                    drainDeadline.cancel(false);
                }
                if (expectContinue != null) {
                    // The connection now belongs to the pool, or is closed
                    expectContinue.skip();
                }
                if (stream != null) {
                    handler.end(this);
                    // A reused connection reads for the next exchange, and an idle one must notice when the server
                    // closes it
                    stream.config().setAutoRead(true);
                }
                current.endStream(stream, complete);
                pool.release(current);
            } finally {
                // After the release, so an exchange started when this one finishes can reuse the connection
                finished.complete(null);
            }
        };
        final EventLoop eventLoop = current.channel().eventLoop();
        if (eventLoop.inEventLoop()) {
            task.run();
        } else {
            try {
                eventLoop.execute(task);
            } catch (RejectedExecutionException e) {
                current.channel().close();
                finished.complete(null);
            }
        }
    }

    private static boolean refusedStream(final Throwable cause) {
        for (Throwable t = cause; t != null; t = t.getCause()) {
            if (t instanceof Http2Exception e && e.error() == Http2Error.REFUSED_STREAM) {
                return true;
            }
            // A stream the codec held back over the server's limit, then failed when a GOAWAY arrived, was not sent
            if (t instanceof StreamBufferingEncoder.Http2GoAwayException) {
                return true;
            }
        }
        return false;
    }
}
