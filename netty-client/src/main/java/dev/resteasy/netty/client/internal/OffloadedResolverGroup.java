/*
 * Copyright The RESTEasy Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.resteasy.netty.client.internal;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import io.netty.resolver.AddressResolver;
import io.netty.resolver.AddressResolverGroup;
import io.netty.resolver.InetNameResolver;
import io.netty.util.concurrent.DefaultThreadFactory;
import io.netty.util.concurrent.EventExecutor;
import io.netty.util.concurrent.Promise;

/**
 * Resolves host names with the JDK resolver on its own threads, so a slow lookup does not block an event loop.
 * <p>
 * Netty's default resolver calls {@link InetAddress#getAllByName(String)} on the event loop of the connection. The
 * JDK resolver is kept, rather than Netty's DNS resolver, so names resolve as they do for the other RESTEasy client
 * engines: through the hosts file, the JDK's address cache and any {@code InetAddressResolverProvider}. The results are
 * delivered on the event loop.
 * </p>
 *
 * @author <a href="mailto:jperkins@ibm.com">James R. Perkins</a>
 */
final class OffloadedResolverGroup extends AddressResolverGroup<InetSocketAddress> {
    // Lookups beyond this many wait in the queue
    private static final int THREADS = 4;
    private static final long IDLE_SECONDS = 60;

    private final ThreadPoolExecutor lookups;

    OffloadedResolverGroup() {
        lookups = new ThreadPoolExecutor(THREADS, THREADS, IDLE_SECONDS, TimeUnit.SECONDS, new LinkedBlockingQueue<>(),
                new DefaultThreadFactory("resteasy-netty-client-dns", true));
        lookups.allowCoreThreadTimeOut(true);
    }

    /**
     * Closes the resolvers and stops the lookup threads. A lookup that is running finishes, and lookups requested
     * after this fail with a {@link RejectedExecutionException}.
     */
    @Override
    public void close() {
        try {
            super.close();
        } finally {
            lookups.shutdown();
        }
    }

    @Override
    protected AddressResolver<InetSocketAddress> newResolver(final EventExecutor executor) {
        return new InetNameResolver(executor) {
            @Override
            protected void doResolve(final String inetHost, final Promise<InetAddress> promise) {
                lookup(() -> InetAddress.getByName(inetHost), promise);
            }

            @Override
            protected void doResolveAll(final String inetHost, final Promise<List<InetAddress>> promise) {
                lookup(() -> Arrays.asList(InetAddress.getAllByName(inetHost)), promise);
            }
        }.asAddressResolver();
    }

    private <T> void lookup(final Callable<T> lookup, final Promise<T> promise) {
        try {
            lookups.execute(() -> {
                try {
                    promise.trySuccess(lookup.call());
                } catch (Throwable t) {
                    promise.tryFailure(t);
                }
            });
        } catch (RejectedExecutionException e) {
            promise.tryFailure(e);
        }
    }
}
