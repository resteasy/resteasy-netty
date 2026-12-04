/*
 * Copyright The RESTEasy Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.resteasy.netty.client.internal;

import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.StringJoiner;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;

import io.netty.bootstrap.Bootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoop;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.util.AttributeKey;
import io.netty.util.concurrent.Future;
import io.netty.util.concurrent.ImmediateEventExecutor;
import io.netty.util.concurrent.Promise;
import io.netty.util.concurrent.ScheduledFuture;

import dev.resteasy.netty.client.i18n.Messages;

/**
 * Pools connections by {@link Route} and hands out exchange slots on them.
 * <p>
 * Each route is bound to one event loop of the group. The route's connections run on that event loop, and the pool
 * changes the route's state only there. Instances are safe to share between threads.
 * </p>
 * <p>
 * The pool limits the number of open connections in total and per route. Connections that are still connecting are
 * counted. An acquire that finds no capacity waits, first in, first out, among the acquires for the same route. A
 * connection that closes makes room for a waiter on its own route first, then for a waiter on a route that the total
 * limit holds back. While a TLS connection of a route is connecting, and the route is not known to use HTTP/1.1, the
 * route's other acquires wait for it instead of opening more connections, because an HTTP/2 connection can carry
 * them as well. When the total limit holds a route back, an idle connection of another route is closed to make
 * room. A connection without an active exchange is closed after the idle timeout. A route's state is removed once the
 * route has no connections and no waiting acquires.
 * </p>
 *
 * @author <a href="mailto:jperkins@ibm.com">James R. Perkins</a>
 */
public final class ConnectionPool implements AutoCloseable {
    private static final long DEFAULT_IDLE_TIMEOUT = 30_000;
    // The exception the channel initializer threw, which fails the acquire instead of the closed channel's exception
    private static final AttributeKey<Throwable> INITIALIZER_FAILURE = AttributeKey
            .valueOf(ConnectionPool.class, "initializerFailure");

    private final EventLoopGroup group;
    private final long connectTimeout;
    private final int maxConnections;
    private final int maxConnectionsPerRoute;
    private final long checkoutTimeout;
    private final long idleTimeout;
    private final boolean http1Only;
    private final BiConsumer<Route, Channel> channelInitializer;
    private final BiFunction<Route, Channel, PooledConnection> connectionFactory;
    private final Map<Route, RoutePool> routes = new ConcurrentHashMap<>();
    // Host names are looked up off the event loops, because the JDK lookup blocks
    private final OffloadedResolverGroup resolvers = new OffloadedResolverGroup();
    // Counted apart from the connections, so a slot on a connection that left the pool is still counted
    private final AtomicInteger activeExchanges = new AtomicInteger();
    // Open and connecting connections across all routes, counted only when connections are pooled
    private final AtomicInteger openConnections = new AtomicInteger();
    // Routes with an acquire that the total limit holds back, in the order they were held back
    private final Queue<RoutePool> waitingForTotal = new ConcurrentLinkedQueue<>();
    private volatile boolean closed;
    // Runs on a route's event loop when an acquire finds no room under the total limit, before the route joins the
    // queue. Tests use it to free room inside that window.
    private volatile Runnable heldBackHook = () -> {
    };

    /**
     * Creates a pool that opens its connections on the event loop group.
     *
     * @param group                  the event loop group, which the pool does not shut down
     * @param connectTimeout         the TCP connect timeout in milliseconds, or 0 or less for Netty's default of 30
     *                               seconds. A connect that times out fails with a {@link java.net.ConnectException}.
     * @param maxConnections         the most open connections across all routes. With 0 or less, connections are not
     *                               pooled: there is no limit, and each acquire opens a connection that is closed when
     *                               it is released.
     * @param maxConnectionsPerRoute the most open connections for one route, or 0 or less for {@code maxConnections}
     * @param checkoutTimeout        the longest wait of an acquire for room under the limits, in milliseconds, or 0
     *                               or less to wait without a limit. An acquire that waits longer fails with a
     *                               {@link java.util.concurrent.TimeoutException}.
     * @param idleTimeout            how long a connection without an active exchange stays open, in milliseconds,
     *                               or 0 or less for 30 seconds
     * @param http1Only              {@code true} if TLS connections offer only {@code http/1.1} through ALPN, so an
     *                               acquire does not wait for a pending TLS connect that could select HTTP/2
     * @param channelInitializer     called with the route and the channel of each new connection, before it connects,
     *                               to set up the channel's pipeline
     * @param connectionFactory      called on the event loop with the route and the channel of each new connection,
     *                               once it is connected and, with TLS, its handshake and host name verification
     *                               succeeded. It adds the protocol handlers to the channel's pipeline and returns the
     *                               connection. If it throws, the acquire fails with its exception and the channel is
     *                               closed.
     */
    public ConnectionPool(final EventLoopGroup group, final long connectTimeout, final int maxConnections,
            final int maxConnectionsPerRoute, final long checkoutTimeout, final long idleTimeout,
            final boolean http1Only, final BiConsumer<Route, Channel> channelInitializer,
            final BiFunction<Route, Channel, PooledConnection> connectionFactory) {
        this.group = group;
        this.connectTimeout = connectTimeout;
        this.maxConnections = maxConnections;
        this.maxConnectionsPerRoute = maxConnectionsPerRoute > 0 ? maxConnectionsPerRoute : maxConnections;
        this.checkoutTimeout = checkoutTimeout;
        this.idleTimeout = idleTimeout > 0 ? idleTimeout : DEFAULT_IDLE_TIMEOUT;
        this.http1Only = http1Only;
        this.channelInitializer = channelInitializer;
        this.connectionFactory = connectionFactory;
    }

    /**
     * Closes every connection in the pool, including connections with active exchanges, and fails the acquires that
     * are waiting. After this, an acquire fails with a {@link jakarta.ws.rs.ProcessingException}, a connection whose
     * connect completes later is closed, and a released connection is closed. Calling this more than once has no
     * further effect.
     */
    @Override
    public void close() {
        closed = true;
        try {
            routes.values().forEach(RoutePool::close);
        } finally {
            resolvers.close();
        }
    }

    /**
     * Acquires an exchange slot on a connection for the route.
     * <p>
     * The pool uses a connection with a free slot, or opens a new connection if the limits allow it. Otherwise the
     * acquire waits until a slot is released or a connection closes. Each successful acquire must be followed by
     * exactly one {@link #release(PooledConnection)} of the returned connection. Cancelling the returned future before
     * it completes releases the slot, or stops the wait.
     * </p>
     *
     * @param route the route to acquire a slot for
     *
     * @return a future that completes with the connection, or fails if the connection could not be opened or the
     *         wait for room exceeded the checkout timeout
     */
    public Future<PooledConnection> acquire(final Route route) {
        return acquire(route, false);
    }

    /**
     * Acquires an exchange slot as {@link #acquire(Route)} does, optionally on a connection opened for this acquire.
     * <p>
     * With {@code newConnection}, the slot is on a connection that no exchange used before. When the route has no
     * room for another connection, an idle connection of the route is closed to make room, or the acquire waits until
     * one can be closed.
     * </p>
     *
     * @param route         the route to acquire a slot for
     * @param newConnection {@code true} to acquire the slot on a new connection
     *
     * @return a future that completes with the connection, or fails if the connection could not be opened or the
     *         wait for room exceeded the checkout timeout
     */
    public Future<PooledConnection> acquire(final Route route, final boolean newConnection) {
        // Counted inside compute, so the route's pool cannot be removed between this lookup and the acquire
        return routes.compute(route, (key, routePool) -> {
            final RoutePool result = routePool == null ? new RoutePool(key) : routePool;
            result.pendingAcquires.incrementAndGet();
            return result;
        }).acquire(newConnection);
    }

    /**
     * Releases an exchange slot acquired with {@link #acquire(Route)}.
     * <p>
     * The connection is closed and removed from the pool if it was {@linkplain PooledConnection#markNotReusable()
     * marked not reusable} or its channel is inactive. Otherwise it stays in the pool for later exchanges.
     * </p>
     *
     * @param connection the connection the slot was acquired on
     */
    public void release(final PooledConnection connection) {
        final RoutePool routePool = routes.get(connection.route());
        if (routePool == null || routePool.eventLoop != connection.channel().eventLoop()) {
            releaseRemoved(connection);
        } else {
            routePool.release(connection);
        }
    }

    /**
     * Returns the number of exchange slots acquired and not yet released, across all routes. Slots on connections
     * that were closed or removed from the pool are included.
     *
     * @return the active exchange count
     */
    public int activeExchanges() {
        return activeExchanges.get();
    }

    /**
     * Returns the number of acquires waiting for room under the limits, across all routes.
     *
     * @return the waiting acquire count
     */
    public int waitingAcquires() {
        int count = 0;
        for (RoutePool routePool : routes.values()) {
            count += routePool.waiters.size();
        }
        return count;
    }

    /**
     * Returns the number of connections in the pool, across all routes.
     *
     * @return the open connection count
     */
    public int openConnections() {
        int count = 0;
        for (RoutePool routePool : routes.values()) {
            count += routePool.connections.size();
        }
        return count;
    }

    /**
     * Returns whether the event loop group of the pool is shutting down or shut down. A group supplied by the caller
     * can be shut down while the pool is open.
     *
     * @return {@code true} once the shutdown of the group has started
     */
    public boolean groupShuttingDown() {
        return group.isShuttingDown();
    }

    /**
     * Returns the number of routes the pool keeps state for. A route's state is removed once it has no connections
     * and no waiting acquires. For tests only.
     *
     * @return the route count
     */
    int routeCount() {
        return routes.size();
    }

    /**
     * Sets a task to run on a route's event loop when an acquire finds no room under the total limit, before the
     * route joins the queue of routes waiting for room. For tests only.
     *
     * @param hook the task
     */
    void heldBackHook(final Runnable hook) {
        heldBackHook = hook;
    }

    // Releases a slot on a connection whose route's pool was removed: the connection closed, or stopped counting
    // against the limits after GOAWAY. The route may have a new pool on another event loop.
    private void releaseRemoved(final PooledConnection connection) {
        final Channel channel = connection.channel();
        final Runnable task = () -> {
            connection.releaseSlot();
            activeExchanges.decrementAndGet();
            // Other streams of a connection after GOAWAY can still be active
            if (connection.activeCount() == 0) {
                channel.close();
            }
        };
        if (channel.eventLoop().inEventLoop()) {
            task.run();
            return;
        }
        try {
            channel.eventLoop().execute(task);
        } catch (RejectedExecutionException e) {
            activeExchanges.decrementAndGet();
        }
    }

    private boolean pooled() {
        return maxConnections > 0;
    }

    private boolean reserveConnection() {
        int current;
        do {
            current = openConnections.get();
            if (current >= maxConnections) {
                return false;
            }
        } while (!openConnections.compareAndSet(current, current + 1));
        return true;
    }

    // Wakes the route that the total limit has held back the longest, if there is room. The room is reserved for
    // that route, so an acquire on another event loop cannot take it first.
    private void wakeWaitingForTotal() {
        while (!waitingForTotal.isEmpty() && reserveConnection()) {
            final RoutePool next = waitingForTotal.poll();
            if (next != null) {
                next.execute(next::retryForTotal, null);
                return;
            }
            // Another thread took the last route, so give the room back and look again
            openConnections.decrementAndGet();
        }
    }

    // Closes one idle connection, trying the routes in order, to make room under the total limit
    private void evictIdleConnection(final List<RoutePool> candidates, final int index) {
        if (index < candidates.size()) {
            final RoutePool candidate = candidates.get(index);
            candidate.execute(() -> {
                if (!candidate.closeIdleConnection()) {
                    evictIdleConnection(candidates, index + 1);
                }
            }, null);
        }
    }

    private int connectTimeoutMillis() {
        // Netty's own default
        return connectTimeout > 0 ? (int) Math.min(connectTimeout, Integer.MAX_VALUE) : 30_000;
    }

    private final class RoutePool {
        private final Route route;
        private final EventLoop eventLoop;
        private final Bootstrap bootstrap;
        // Changed only on the event loop. The concurrent set lets other threads count the connections.
        private final Set<PooledConnection> connections = ConcurrentHashMap.newKeySet();
        // Changed only on the event loop. The concurrent queue lets other threads count the waiters.
        private final Queue<Promise<PooledConnection>> waiters = new ConcurrentLinkedQueue<>();
        // Event loop only. The waiters that must not get a connection an exchange used before.
        private final Set<Promise<PooledConnection>> newConnectionWaiters = new HashSet<>();
        // Acquires that found this pool in the map and whose task has not run yet. Incremented inside a compute of
        // the map, and decremented on the event loop.
        private final AtomicInteger pendingAcquires = new AtomicInteger();
        // Event loop only
        private int open;
        private boolean heldBackByTotal;
        // Room under the total limit that a wake-up reserved for this route
        private boolean reserved;
        // Counts the times this route joined the queue, so a nested hold-back can be detected
        private int holdBacks;
        // Connects that have not yet produced a ready connection or failed
        private int pendingConnects;
        // Whether the route's last ready connection speaks HTTP/2, or null before the first one is ready
        private Boolean multiplexed;
        private boolean lastConnectFailed;

        private RoutePool(final Route route) {
            this.route = route;
            this.eventLoop = group.next();
            this.bootstrap = new Bootstrap()
                    .group(eventLoop)
                    .channel(NioSocketChannel.class)
                    .resolver(resolvers)
                    .option(ChannelOption.TCP_NODELAY, true)
                    .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, connectTimeoutMillis())
                    .handler(new ChannelInitializer<>() {
                        @Override
                        protected void initChannel(final Channel channel) {
                            try {
                                channelInitializer.accept(route, channel);
                            } catch (Throwable t) {
                                channel.attr(INITIALIZER_FAILURE).set(t);
                                channel.close();
                            }
                        }
                    });
        }

        Future<PooledConnection> acquire(final boolean newConnection) {
            final Promise<PooledConnection> promise = eventLoop.newPromise();
            final Runnable task = () -> {
                pendingAcquires.decrementAndGet();
                if (newConnection && !promise.isDone()) {
                    newConnectionWaiters.add(promise);
                    promise.addListener(ignored -> newConnectionWaiters.remove(promise));
                }
                acquire(promise);
                removeIfUnused();
            };
            if (eventLoop.inEventLoop()) {
                task.run();
                return promise;
            }
            try {
                eventLoop.execute(task);
            } catch (RejectedExecutionException e) {
                pendingAcquires.decrementAndGet();
                // The promise notifies its listeners on the event loop, which no longer runs tasks, so a failed
                // promise would never reach them. This future notifies them on the calling thread.
                return ImmediateEventExecutor.INSTANCE.newFailedFuture(e);
            }
            return promise;
        }

        void release(final PooledConnection connection) {
            execute(() -> {
                connection.releaseSlot();
                activeExchanges.decrementAndGet();
                if (closed || !connection.isReusable() || !connection.channel().isActive()) {
                    connections.remove(connection);
                    if (connection.activeCount() == 0) {
                        // The close listener makes room for the waiters
                        connection.channel().close();
                    }
                } else {
                    serveWaiters();
                    // Not needed on this route, while another route waits for room under the total limit
                    if (connection.activeCount() == 0 && connections.contains(connection)) {
                        if (waitingForTotal.stream().anyMatch(waiting -> waiting != this)) {
                            connections.remove(connection);
                            connection.channel().close();
                        } else {
                            connection.startIdleTimer(idleTimeout, () -> closeIdle(connection));
                        }
                    }
                }
            }, null);
        }

        void close() {
            // On the event loop, so a connect that completes at the same time sees the pool closed or is closed here
            execute(() -> {
                failWaiters();
                for (PooledConnection connection : connections) {
                    connection.channel().close();
                }
            }, null);
        }

        // Runs with room under the total limit reserved for this route
        void retryForTotal() {
            // An entry added while this task was pending would otherwise stay in the queue. serveWaiters() adds the
            // route again if it is still held back.
            waitingForTotal.remove(this);
            heldBackByTotal = false;
            reserved = true;
            serveWaiters();
            if (reserved) {
                // No waiter needed the room, so pass it on
                reserved = false;
                openConnections.decrementAndGet();
                wakeWaitingForTotal();
            }
            removeIfUnused();
        }

        void closeIdle(final PooledConnection connection) {
            if (connection.activeCount() == 0 && connections.remove(connection)) {
                connection.channel().close();
            }
        }

        boolean closeIdleConnection() {
            for (PooledConnection connection : connections) {
                if (connection.activeCount() == 0) {
                    connections.remove(connection);
                    connection.channel().close();
                    return true;
                }
            }
            return false;
        }

        void execute(final Runnable task, final Promise<?> promise) {
            if (eventLoop.inEventLoop()) {
                task.run();
                return;
            }
            try {
                eventLoop.execute(task);
            } catch (RejectedExecutionException e) {
                if (promise != null) {
                    promise.tryFailure(e);
                }
            }
        }

        private void acquire(final Promise<PooledConnection> promise) {
            if (promise.isDone()) {
                return;
            }
            if (closed) {
                promise.tryFailure(Messages.MESSAGES.clientClosed());
                return;
            }
            if (!pooled()) {
                connect(promise);
                return;
            }
            // Behind any acquire that is already waiting
            waiters.add(promise);
            if (checkoutTimeout > 0) {
                final ScheduledFuture<?> timer = eventLoop.schedule(() -> checkoutTimedOut(promise), checkoutTimeout,
                        TimeUnit.MILLISECONDS);
                promise.addListener(ignored -> timer.cancel(false));
            }
            promise.addListener(future -> {
                if (future.isCancelled()) {
                    execute(() -> {
                        if (waiters.remove(promise)) {
                            waiterRemoved();
                        }
                    }, null);
                }
            });
            serveWaiters();
        }

        private void serveWaiters() {
            if (closed) {
                failWaiters();
                return;
            }
            Promise<PooledConnection> waiter;
            while ((waiter = waiters.peek()) != null) {
                if (waiter.isDone()) {
                    // Cancelled while it waited, before the cancel listener removed it
                    waiters.poll();
                    waiterRemoved();
                    continue;
                }
                final boolean newConnection = newConnectionWaiters.contains(waiter);
                final PooledConnection free = newConnection ? null : freeConnection();
                if (free != null) {
                    waiters.poll();
                    lease(free, waiter);
                    continue;
                }
                if (!newConnection && waitForPendingConnect()) {
                    // The pending connection serves the waiter, or the next waiter connects if it fails
                    return;
                }
                if (open >= maxConnectionsPerRoute) {
                    // A release or close on this route serves the waiter. For a waiter that needs a new connection,
                    // closing an idle connection makes room, and its close serves the waiter.
                    if (newConnection) {
                        closeIdleConnection();
                    }
                    return;
                }
                if (newConnection && !reserved && openConnections.get() >= maxConnections && closeIdleConnection()) {
                    // The close makes room under the total limit and serves the waiter
                    return;
                }
                if (!takeRoom()) {
                    heldBackHook.run();
                    holdBackByTotal();
                    return;
                }
                waiters.poll();
                connect(waiter);
            }
        }

        // Runs on the event loop once a waiter has waited for the checkout timeout. The timeout limits the wait for room
        // under the limits. A waiter held back only by a pending TLS connect, which may select HTTP/2, has room for a
        // connection of its own, so it stops waiting for that connect and opens one.
        private void checkoutTimedOut(final Promise<PooledConnection> promise) {
            if (!waiters.remove(promise)) {
                return;
            }
            if (!newConnectionWaiters.contains(promise) && waitForPendingConnect() && open < maxConnectionsPerRoute
                    && takeRoom()) {
                connect(promise);
                return;
            }
            promise.tryFailure(Messages.MESSAGES.connectionCheckoutTimeout(checkoutTimeout));
            waiterRemoved();
        }

        private void failWaiters() {
            Promise<PooledConnection> waiter;
            while ((waiter = waiters.poll()) != null) {
                waiter.tryFailure(Messages.MESSAGES.clientClosed());
            }
        }

        private boolean takeRoom() {
            if (reserved) {
                reserved = false;
                return true;
            }
            return reserveConnection();
        }

        // Called when a waiter leaves the queue without a connection, by its checkout timeout or a cancel
        private void waiterRemoved() {
            if (heldBackByTotal && waiters.isEmpty()) {
                // Otherwise idle connections of other routes would be closed for a waiter that is gone
                waitingForTotal.remove(this);
                heldBackByTotal = false;
            }
            removeIfUnused();
        }

        // Runs on the event loop. Routes that are used once, such as routes with a new SSL context for each request,
        // would otherwise stay in the map for the life of the pool.
        private void removeIfUnused() {
            if (open == 0 && waiters.isEmpty() && !heldBackByTotal && !reserved) {
                // An acquire counts itself inside compute, so it either finds this pool counted or creates a new one
                routes.computeIfPresent(route,
                        (key, routePool) -> routePool == this && pendingAcquires.get() == 0 ? null : routePool);
            }
        }

        private void holdBackByTotal() {
            if (heldBackByTotal) {
                return;
            }
            heldBackByTotal = true;
            final int holdBack = ++holdBacks;
            waitingForTotal.add(this);
            // Room freed on another event loop before this route joined the queue would otherwise wake nobody
            wakeWaitingForTotal();
            if (!heldBackByTotal || holdBacks != holdBack) {
                // The wake-up found room for this route, or a nested hold-back already asked for an eviction
                return;
            }
            // Idle connections of other routes would otherwise keep the room until they are evicted
            final List<RoutePool> others = new ArrayList<>(routes.values());
            others.remove(this);
            evictIdleConnection(others, 0);
        }

        // A TLS connection that is still connecting may select HTTP/2 and carry the waiters as well, so another
        // connection would be opened for nothing. Not when the client offers only HTTP/1.1, not once the route is known
        // to use HTTP/1.1, and not after a failed connect, so the waiters for a host that cannot be reached do not fail
        // one at a time.
        private boolean waitForPendingConnect() {
            return !http1Only && pendingConnects > 0 && !lastConnectFailed && "https".equals(route.scheme())
                    && !Boolean.FALSE.equals(multiplexed);
        }

        private PooledConnection freeConnection() {
            for (PooledConnection connection : connections) {
                if (connection.hasCapacity()) {
                    return connection;
                }
            }
            return null;
        }

        // For a pooled connection, the caller has already reserved room under the total limit
        private void connect(final Promise<PooledConnection> promise) {
            open++;
            pendingConnects++;
            // The proxy when there is one, which resolves the target itself
            final String host = route.proxy() == null ? route.host() : ProxySupport.host(route.proxy());
            final int port = route.proxy() == null ? route.port() : route.proxy().getPort();
            // Every address, because Bootstrap.connect(host, port) resolves with resolve(), which returns the first
            resolvers.getResolver(eventLoop).resolveAll(InetSocketAddress.createUnresolved(host, port))
                    .addListener((Future<List<InetSocketAddress>> resolved) -> {
                        if (resolved.isSuccess()) {
                            connect(promise, host, port, resolved.getNow(), 0, new ArrayList<>());
                        } else {
                            connectFailed(null, promise, resolved.cause());
                        }
                    });
        }

        // Runs on the event loop. Tries the addresses in order, and moves on only when the TCP connect fails or times
        // out. A failure after the connect, such as the TLS handshake, fails the acquire at once.
        private void connect(final Promise<PooledConnection> promise, final String host, final int port,
                final List<InetSocketAddress> addresses, final int index, final List<Throwable> failures) {
            bootstrap.connect(addresses.get(index)).addListener((ChannelFuture future) -> {
                if (!future.isSuccess()) {
                    final Throwable initializerFailure = future.channel().attr(INITIALIZER_FAILURE).get();
                    if (initializerFailure != null) {
                        connectFailed(null, promise, initializerFailure);
                        return;
                    }
                    failures.add(future.cause());
                    if (closed) {
                        connectFailed(null, promise, Messages.MESSAGES.clientClosed());
                    } else if (index + 1 < addresses.size() && !promise.isDone()) {
                        connect(promise, host, port, addresses, index + 1, failures);
                    } else {
                        connectFailed(null, promise, allFailed(host, port, addresses, failures));
                    }
                    return;
                }
                final Channel channel = future.channel();
                final Future<Void> negotiated = negotiated(channel);
                if (negotiated == null) {
                    connected(channel, promise);
                    return;
                }
                // Handed out only after the tunnel, the handshake and the host name verification, so no request byte
                // is written before them, and a failure of any fails this acquire and is never pooled
                negotiated.addListener(ready -> {
                    if (ready.isSuccess()) {
                        connected(channel, promise);
                    } else {
                        connectFailed(channel, promise, ready.cause());
                    }
                });
            });
        }

        // Names each address with the reason it failed, and keeps each failure as a suppressed exception
        private ConnectException allFailed(final String host, final int port, final List<InetSocketAddress> addresses,
                final List<Throwable> failures) {
            final StringJoiner attempts = new StringJoiner(", ");
            for (int i = 0; i < failures.size(); i++) {
                attempts.add(addresses.get(i).getAddress().getHostAddress() + " (" + failures.get(i).getMessage() + ')');
            }
            final ConnectException failure = Messages.MESSAGES.connectFailed(host, port, attempts.toString());
            failures.forEach(failure::addSuppressed);
            return failure;
        }

        // Runs on the event loop once the channel is connected and, with TLS, verified
        private void connected(final Channel channel, final Promise<PooledConnection> promise) {
            final PooledConnection connection;
            try {
                connection = connectionFactory.apply(route, channel);
            } catch (Throwable t) {
                connectFailed(channel, promise, t);
                return;
            }
            // An HTTP/2 connection is ready once the server's settings arrive
            connection.ready().addListener(ready -> {
                if (ready.isSuccess()) {
                    handOut(connection, promise);
                } else {
                    connectFailed(channel, promise, ready.cause());
                }
            });
        }

        // Runs on the event loop when a connect, its TLS handshake or its protocol setup failed
        private void connectFailed(final Channel channel, final Promise<PooledConnection> promise,
                final Throwable cause) {
            pendingConnects--;
            lastConnectFailed = true;
            if (channel != null) {
                channel.close();
            }
            connectionClosed();
            promise.tryFailure(cause);
        }

        // Runs on the event loop once the connection is ready for requests
        private void handOut(final PooledConnection connection, final Promise<PooledConnection> promise) {
            pendingConnects--;
            lastConnectFailed = false;
            multiplexed = connection instanceof Http2Connection;
            final Channel channel = connection.channel();
            connections.add(connection);
            connection.onChanged(() -> connectionChanged(connection));
            channel.closeFuture().addListener(ignored -> {
                connections.remove(connection);
                if (connection.uncount()) {
                    connectionClosed();
                }
            });
            if (closed) {
                channel.close();
                promise.tryFailure(Messages.MESSAGES.clientClosed());
                return;
            }
            if (!pooled()) {
                // Closed when it is released
                connection.markNotReusable();
            }
            lease(connection, promise);
            if (pooled()) {
                // Waiters held back while it connected can share an HTTP/2 connection, or connect themselves
                serveWaiters();
            }
        }

        // Runs on the event loop when an HTTP/2 connection's capacity changes, or after GOAWAY. A connection that takes
        // no new exchanges keeps its channel until its open streams finish, but no longer counts against the limits,
        // so a new connection can take its place.
        private void connectionChanged(final PooledConnection connection) {
            if (!connection.isReusable()) {
                if (connection.uncount()) {
                    connections.remove(connection);
                    connectionClosed();
                }
                return;
            }
            if (pooled()) {
                serveWaiters();
            }
        }

        // Runs on the event loop when a connection closes, fails to connect, or stops counting against the limits
        private void connectionClosed() {
            open--;
            if (pooled()) {
                openConnections.decrementAndGet();
                serveWaiters();
                wakeWaitingForTotal();
            }
            removeIfUnused();
        }

        private void lease(final PooledConnection connection, final Promise<PooledConnection> promise) {
            connection.acquireSlot();
            activeExchanges.incrementAndGet();
            if (!promise.trySuccess(connection)) {
                release(connection);
            }
        }

        // The tunnel through a proxy completes after the TLS handshake with the target inside it
        private static Future<Void> negotiated(final Channel channel) {
            final TunnelHandler tunnel = channel.pipeline().get(TunnelHandler.class);
            if (tunnel != null) {
                return tunnel.ready();
            }
            final TlsHandshakeHandler tls = channel.pipeline().get(TlsHandshakeHandler.class);
            return tls == null ? null : tls.ready();
        }
    }
}
