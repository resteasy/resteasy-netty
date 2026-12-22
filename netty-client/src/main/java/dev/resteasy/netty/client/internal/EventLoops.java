/*
 * Copyright The RESTEasy Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.resteasy.netty.client.internal;

import java.lang.ref.Cleaner;
import java.util.concurrent.TimeUnit;

import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.nio.NioIoHandler;
import io.netty.util.concurrent.DefaultThreadFactory;
import io.netty.util.concurrent.EventExecutor;

/**
 * The event loop group an engine runs its connections on, which the engine either owns or was given.
 *
 * @author <a href="mailto:jperkins@ibm.com">James R. Perkins</a>
 */
public final class EventLoops implements AutoCloseable {
    private static final String THREAD_NAME_PREFIX = "resteasy-netty-client";
    private static final Cleaner CLEANER = Cleaner.create();
    // The longest an owned group takes to shut down. Tasks still queued after this are dropped.
    private static final long SHUTDOWN_TIMEOUT_SECONDS = 2;

    private final EventLoopGroup group;
    private final boolean owned;

    private EventLoops(final EventLoopGroup group, final boolean owned) {
        this.group = group;
        this.owned = owned;
    }

    /**
     * Shuts down an owned event loop group without a quiet period, within a bounded time. A supplied group is not
     * shut down. Calling this more than once has no further effect.
     */
    @Override
    public void close() {
        if (owned) {
            group.shutdownGracefully(0, SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        }
    }

    /**
     * Registers an action to run once the owner becomes unreachable. The action must not reference the owner, and the
     * owner must not be reachable from the event loop threads, or the owner never becomes unreachable.
     *
     * @param owner  the object whose unreachability runs the action
     * @param action the cleanup, which runs at most once
     * @return the registration. Calling {@link Cleaner.Cleanable#clean()} runs the action at once and removes the
     *         registration.
     */
    public static Cleaner.Cleanable whenUnreachable(final Object owner, final Runnable action) {
        return CLEANER.register(owner, action);
    }

    /**
     * Resolves the event loops from the engine settings: the supplied group if the settings have one, otherwise a new
     * owned group.
     *
     * @param settings the engine settings
     * @return the event loops
     */
    public static EventLoops of(final EngineSettings settings) {
        return settings.eventLoopGroup() == null ? create(settings.eventLoopThreads())
                : new EventLoops(settings.eventLoopGroup(), false);
    }

    public EventLoopGroup group() {
        return group;
    }

    /**
     * Checks whether the calling thread is one of this group's event loop threads.
     *
     * @return {@code true} if the calling thread is an event loop thread of this group
     */
    public boolean inEventLoop() {
        for (EventExecutor executor : group) {
            if (executor.inEventLoop()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Creates an owned event loop group with one daemon thread named {@code resteasy-netty-client-<n>-<m>}.
     *
     * @return the new event loops
     */
    static EventLoops create() {
        return create(1);
    }

    /**
     * Creates an owned NIO event loop group with daemon threads named {@code resteasy-netty-client-<n>-<m>}.
     *
     * @param threads the number of threads, greater than 0
     * @return the new event loops
     */
    static EventLoops create(final int threads) {
        return new EventLoops(new MultiThreadIoEventLoopGroup(threads,
                new DefaultThreadFactory(THREAD_NAME_PREFIX, true), NioIoHandler.newFactory()), true);
    }

}
