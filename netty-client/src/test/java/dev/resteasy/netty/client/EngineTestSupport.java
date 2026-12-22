/*
 * Copyright The RESTEasy Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.resteasy.netty.client;

import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import jakarta.ws.rs.client.Client;
import jakarta.ws.rs.client.ClientBuilder;

import org.jboss.resteasy.client.jaxrs.ResteasyClient;
import org.junit.jupiter.api.Assertions;

import dev.resteasy.netty.client.internal.ConnectionPool;

/**
 * Creates clients that use the {@link NettyClientHttpEngine} and checks the state of their connection pools.
 *
 * @author <a href="mailto:jperkins@ibm.com">James R. Perkins</a>
 */
final class EngineTestSupport {

    private EngineTestSupport() {
    }

    /**
     * Creates a client and checks that RESTEasy selected the {@link NettyClientHttpEngine} for it.
     *
     * @return a new client, which the caller closes
     */
    static Client newClient() {
        return newClient(ClientBuilder.newBuilder());
    }

    /**
     * Builds a client and checks that RESTEasy selected the {@link NettyClientHttpEngine} for it.
     *
     * @param builder the configured builder
     *
     * @return a new client, which the caller closes
     */
    static Client newClient(final ClientBuilder builder) {
        final Client client = builder.build();
        Assertions.assertInstanceOf(NettyClientHttpEngine.class, ((ResteasyClient) client).httpEngine());
        return client;
    }

    /**
     * Returns the engine of a client created by {@link #newClient()}.
     *
     * @param client the client
     *
     * @return the client's engine
     */
    static NettyClientHttpEngine engine(final Client client) {
        return (NettyClientHttpEngine) ((ResteasyClient) client).httpEngine();
    }

    /**
     * Returns the connection pool of a client created by {@link #newClient()}.
     *
     * @param client the client
     *
     * @return the engine's connection pool
     */
    static ConnectionPool pool(final Client client) {
        return engine(client).pool();
    }

    /**
     * Fails if the client's connection pool still has active exchanges after 10 seconds. Exchange slots are
     * released on the event loop, so they can stay active briefly after a response is closed.
     *
     * @param client a client created by {@link #newClient()}
     */
    static void assertNoActiveExchanges(final Client client) {
        final ConnectionPool pool = pool(client);
        assertEventually(() -> pool.activeExchanges() == 0,
                () -> "Expected no active exchanges, found " + pool.activeExchanges());
    }

    /**
     * Fails if the condition is not met within 10 seconds.
     *
     * @param condition the condition to wait for
     * @param message   supplies the failure message
     */
    static void assertEventually(final BooleanSupplier condition, final Supplier<String> message) {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                Assertions.fail(message.get());
            }
            try {
                Thread.sleep(10L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                Assertions.fail("Interrupted while waiting: " + message.get());
            }
        }
    }
}
