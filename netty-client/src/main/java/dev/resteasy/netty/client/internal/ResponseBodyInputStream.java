/*
 * Copyright The RESTEasy Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.resteasy.netty.client.internal;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import io.netty.buffer.ByteBuf;

import dev.resteasy.netty.client.i18n.Messages;

/**
 * A response body that the event loop fills and the caller reads, blocking until data arrives.
 * <p>
 * The stream owns each buffer it is offered and releases it once the buffer is read, or when the stream is closed.
 * When the unread data goes above the high-water mark the stream asks to pause reading from the connection, and it
 * asks to resume once the reader has drained the unread data to half the mark.
 * </p>
 * <p>
 * A read that waits for data longer than the read timeout fails the body. Time the caller spends not reading does not
 * count.
 * </p>
 *
 * @author <a href="mailto:jperkins@ibm.com">James R. Perkins</a>
 */
final class ResponseBodyInputStream extends InputStream {
    private final Lock lock = new ReentrantLock();
    private final Condition changed = lock.newCondition();
    private final Deque<ByteBuf> buffers = new ArrayDeque<>();
    private final AtomicBoolean finished = new AtomicBoolean();
    private final long highWaterMark;
    private final Runnable pausedChanged;
    private final long readTimeoutNanos;
    private final Consumer<TimeoutException> onTimeout;
    private final Consumer<Boolean> onFinished;
    private final BooleanSupplier onEventLoop;
    private long unread;
    private boolean paused;
    private boolean ended;
    private boolean closed;
    private Throwable failure;

    /**
     * Creates a body stream.
     *
     * @param highWaterMark the number of unread bytes above which reading from the connection pauses, or
     *                      {@link Long#MAX_VALUE} to never pause
     * @param pausedChanged called, outside the stream's lock, after {@link #isPaused()} changes. Calls can arrive
     *                      out of order from different threads, so the callee must act on the current value of
     *                      {@link #isPaused()}, not on the change that caused the call.
     * @param readTimeout   the longest time in milliseconds a read waits for data, or 0 or less to wait without a
     *                      limit
     * @param onTimeout     called on the reader's thread when a read times out, to fail the exchange. It must fail
     *                      this body.
     * @param onFinished    called once, when the reader reaches the end of the body or closes the stream, with
     *                      {@code true} if the whole body was received and read
     * @param onEventLoop   returns {@code true} if the calling thread is the event loop that delivers the body's data.
     *                      Called with the stream's lock held, only when a read must wait for data.
     */
    ResponseBodyInputStream(final long highWaterMark, final Runnable pausedChanged, final long readTimeout,
            final Consumer<TimeoutException> onTimeout, final Consumer<Boolean> onFinished,
            final BooleanSupplier onEventLoop) {
        this.highWaterMark = highWaterMark;
        this.pausedChanged = pausedChanged;
        this.readTimeoutNanos = readTimeout > 0 ? TimeUnit.MILLISECONDS.toNanos(readTimeout) : 0;
        this.onTimeout = onTimeout;
        this.onFinished = onFinished;
        this.onEventLoop = onEventLoop;
    }

    @Override
    public int read() throws IOException {
        final byte[] b = new byte[1];
        return read(b, 0, 1) == -1 ? -1 : b[0] & 0xFF;
    }

    /**
     * Reads up to {@code len} bytes, blocking until at least one byte is available, the body ends, or the body
     * fails.
     *
     * @throws InterruptedIOException if the thread is interrupted while waiting
     * @throws IOException            if the stream is closed, if the connection failed before the body was complete,
     *                                if no data arrived within the read timeout, or if the read must wait for data on
     *                                the event loop thread that delivers it. A timeout has a {@link TimeoutException}
     *                                cause.
     */
    @Override
    public int read(final byte[] b, final int off, final int len) throws IOException {
        Objects.checkFromIndexSize(off, len, b.length);
        if (len == 0) {
            return 0;
        }
        int count = -1;
        boolean resumeReading = false;
        boolean timedOut = false;
        long remaining = readTimeoutNanos;
        lock.lock();
        try {
            while (true) {
                if (closed) {
                    throw Messages.MESSAGES.responseBodyClosed();
                }
                final ByteBuf head = buffers.peek();
                if (head != null) {
                    count = Math.min(len, head.readableBytes());
                    head.readBytes(b, off, count);
                    if (!head.isReadable()) {
                        buffers.poll();
                        head.release();
                    }
                    unread -= count;
                    if (paused && unread <= highWaterMark / 2) {
                        paused = false;
                        resumeReading = true;
                    }
                    break;
                }
                if (failure != null) {
                    throw Messages.MESSAGES.connectionFailedBeforeBodyComplete(failure);
                }
                if (ended) {
                    break;
                }
                if (readTimeoutNanos > 0 && remaining <= 0) {
                    timedOut = true;
                    break;
                }
                if (onEventLoop.getAsBoolean()) {
                    // Only this thread can deliver the data, so the wait would never end
                    throw Messages.MESSAGES.bodyReadOnEventLoop();
                }
                try {
                    if (readTimeoutNanos > 0) {
                        remaining = changed.awaitNanos(remaining);
                    } else {
                        changed.await();
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw Messages.MESSAGES.interruptedWaitingForResponseBody();
                }
            }
        } finally {
            lock.unlock();
        }
        if (timedOut) {
            final TimeoutException timeout = Messages.MESSAGES
                    .readTimeout(TimeUnit.NANOSECONDS.toMillis(readTimeoutNanos));
            onTimeout.accept(timeout);
            throw new IOException(timeout.getMessage(), timeout);
        }
        if (resumeReading) {
            pausedChanged.run();
        }
        if (count == -1) {
            finish(true);
        }
        return count;
    }

    @Override
    public int available() {
        lock.lock();
        try {
            int count = 0;
            for (ByteBuf buffer : buffers) {
                count += buffer.readableBytes();
            }
            return count;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Releases the unread buffers. Data that arrives later is released when it arrives.
     */
    @Override
    public void close() {
        final boolean drained;
        lock.lock();
        try {
            if (closed) {
                return;
            }
            closed = true;
            drained = ended && failure == null && buffers.isEmpty();
            ByteBuf buffer;
            while ((buffer = buffers.poll()) != null) {
                buffer.release();
            }
            changed.signalAll();
        } finally {
            lock.unlock();
        }
        finish(drained);
    }

    /**
     * Adds a buffer to the body. The stream takes ownership of the buffer.
     */
    void offer(final ByteBuf buffer) {
        boolean pauseReading = false;
        lock.lock();
        try {
            if (closed) {
                buffer.release();
                return;
            }
            buffers.add(buffer);
            unread += buffer.readableBytes();
            if (!paused && unread > highWaterMark) {
                paused = true;
                pauseReading = true;
            }
            changed.signal();
        } finally {
            lock.unlock();
        }
        if (pauseReading) {
            pausedChanged.run();
        }
    }

    /**
     * Marks the end of the body. Buffered data stays readable.
     */
    void end() {
        lock.lock();
        try {
            ended = true;
            changed.signalAll();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Fails the body if it has not ended. Buffered data stays readable, and the read after it throws.
     */
    void fail(final Throwable cause) {
        lock.lock();
        try {
            if (!ended && failure == null) {
                failure = cause;
                changed.signalAll();
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * Returns whether reading from the connection should be paused, because the unread data went above the
     * high-water mark and the reader has not yet drained it to half the mark.
     *
     * @return {@code true} if reading from the connection should be paused
     */
    boolean isPaused() {
        lock.lock();
        try {
            return paused;
        } finally {
            lock.unlock();
        }
    }

    private void finish(final boolean drained) {
        if (finished.compareAndSet(false, true)) {
            onFinished.accept(drained);
        }
    }
}
