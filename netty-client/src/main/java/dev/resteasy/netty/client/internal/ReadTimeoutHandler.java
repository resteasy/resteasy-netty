/*
 * Copyright The RESTEasy Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.resteasy.netty.client.internal;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

import io.netty.channel.EventLoop;
import io.netty.util.concurrent.ScheduledFuture;

import dev.resteasy.netty.client.i18n.Messages;

/**
 * An idle timer for one exchange, which runs on the connection's event loop.
 * <p>
 * Each call to {@link #arm()} restarts the timer. If it is not restarted or {@linkplain #disarm() disarmed} within the
 * timeout, the timeout action receives a {@link TimeoutException}. All methods must be called on the event loop.
 * </p>
 *
 * @author <a href="mailto:jperkins@ibm.com">James R. Perkins</a>
 */
final class ReadTimeoutHandler {
    private final EventLoop eventLoop;
    private final long timeoutMillis;
    private final Consumer<TimeoutException> onTimeout;
    private ScheduledFuture<?> timer;

    /**
     * Creates a timer. It does nothing until armed.
     *
     * @param eventLoop     the event loop of the exchange's connection
     * @param timeoutMillis the idle timeout in milliseconds, greater than 0
     * @param onTimeout     called on the event loop when the timeout expires
     */
    ReadTimeoutHandler(final EventLoop eventLoop, final long timeoutMillis,
            final Consumer<TimeoutException> onTimeout) {
        this.eventLoop = eventLoop;
        this.timeoutMillis = timeoutMillis;
        this.onTimeout = onTimeout;
    }

    /**
     * Starts the timer, or restarts it if it is running.
     */
    void arm() {
        disarm();
        timer = eventLoop.schedule(() -> {
            timer = null;
            onTimeout.accept(Messages.MESSAGES.readTimeout(timeoutMillis));
        }, timeoutMillis, TimeUnit.MILLISECONDS);
    }

    /**
     * Stops the timer if it is running.
     */
    void disarm() {
        if (timer != null) {
            timer.cancel(false);
            timer = null;
        }
    }
}
