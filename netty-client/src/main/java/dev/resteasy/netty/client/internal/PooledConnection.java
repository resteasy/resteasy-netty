/*
 * Copyright The RESTEasy Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.resteasy.netty.client.internal;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import io.netty.channel.Channel;
import io.netty.util.concurrent.Future;
import io.netty.util.concurrent.ScheduledFuture;

/**
 * A pooled connection that can carry up to {@link #capacity()} exchanges at the same time.
 * <p>
 * The {@link ConnectionPool} changes the active count on the channel's event loop. The count and the reusable flag can
 * be read from any thread.
 * </p>
 *
 * @author <a href="mailto:jperkins@ibm.com">James R. Perkins</a>
 */
public abstract class PooledConnection {
    private final Route route;
    private final Channel channel;
    private final AtomicInteger active = new AtomicInteger();
    private volatile boolean reusable = true;
    // Event loop only
    private ScheduledFuture<?> idleTimer;
    private int leases;
    private boolean counted = true;
    private Runnable changed;

    PooledConnection(final Route route, final Channel channel) {
        this.route = route;
        this.channel = channel;
    }

    public Channel channel() {
        return channel;
    }

    /**
     * Returns the number of exchanges this connection can carry at the same time.
     *
     * @return the capacity, or 0 while the connection takes no new exchanges
     */
    abstract int capacity();

    Route route() {
        return route;
    }

    /**
     * Returns the number of exchanges acquired on this connection and not yet released.
     *
     * @return the active exchange count
     */
    int activeCount() {
        return active.get();
    }

    boolean isReusable() {
        return reusable;
    }

    /**
     * Marks this connection so that the pool closes it, instead of reusing it, once its last exchange is released.
     */
    void markNotReusable() {
        reusable = false;
    }

    /**
     * Returns {@code true} if the connection is reusable, its channel is active, and it has a free exchange slot.
     *
     * @return {@code true} if another exchange can be acquired on this connection
     */
    boolean hasCapacity() {
        return reusable && channel.isActive() && active.get() < capacity();
    }

    /**
     * Sets the task that runs when the connection's capacity changes, or when it stops taking new exchanges while its
     * channel stays open. Must be called on the event loop.
     *
     * @param task the task, which runs on the event loop
     */
    void onChanged(final Runnable task) {
        changed = task;
    }

    /**
     * Runs the task set with {@link #onChanged(Runnable)}, if one is set. Must be called on the event loop.
     */
    void changed() {
        if (changed != null) {
            changed.run();
        }
    }

    /**
     * Stops counting this connection against the limits of the pool. Must be called on the event loop.
     *
     * @return {@code true} on the first call, {@code false} on later calls
     */
    boolean uncount() {
        if (!counted) {
            return false;
        }
        counted = false;
        return true;
    }

    /**
     * Runs the task on the connection's event loop after the timeout, unless an exchange is acquired on this
     * connection first. Must be called on the event loop.
     *
     * @param timeoutMillis the idle time in milliseconds
     * @param onIdle        the task, which closes the connection
     */
    void startIdleTimer(final long timeoutMillis, final Runnable onIdle) {
        cancelIdleTimer();
        idleTimer = channel.eventLoop().schedule(onIdle, timeoutMillis, TimeUnit.MILLISECONDS);
    }

    /**
     * Returns {@code true} if an exchange was acquired on this connection before the current one. Must be called on
     * the event loop.
     *
     * @return {@code true} if the connection is reused
     */
    boolean reused() {
        return leases > 1;
    }

    /**
     * Returns the future that completes when the connection can carry exchanges. Called once, on the event loop,
     * before the pool hands the connection out.
     *
     * @return a future that succeeds when the connection is ready, or fails if it closed or failed first
     */
    Future<Void> ready() {
        return channel.eventLoop().newSucceededFuture(null);
    }

    /**
     * Opens the channel one exchange runs on. Must be called on the event loop, while the exchange holds a slot.
     *
     * @return a future that completes with the channel the exchange writes its request to and reads its response
     *         from, or fails if the channel cannot be opened
     */
    abstract Future<Channel> newStream();

    /**
     * Ends an exchange's use of its channel. Must be called on the event loop, before the exchange's slot is released.
     *
     * @param stream   the channel from {@link #newStream()}, or {@code null} if the exchange ended before it had one
     * @param complete {@code true} if the request was written and the response received in full, so the exchange left
     *                 the channel ready for another exchange
     */
    abstract void endStream(Channel stream, boolean complete);

    // Must be called on the event loop
    void acquireSlot() {
        cancelIdleTimer();
        leases++;
        active.incrementAndGet();
    }

    void releaseSlot() {
        if (active.getAndUpdate(count -> count > 0 ? count - 1 : count) == 0) {
            throw new IllegalStateException("No exchange is active on " + channel);
        }
    }

    private void cancelIdleTimer() {
        if (idleTimer != null) {
            idleTimer.cancel(false);
            idleTimer = null;
        }
    }
}
