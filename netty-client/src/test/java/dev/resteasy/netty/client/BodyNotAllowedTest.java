/*
 * Copyright The RESTEasy Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.resteasy.netty.client;

import java.util.concurrent.atomic.AtomicInteger;

import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.ProcessingException;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.client.Client;
import jakarta.ws.rs.client.Entity;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.UriBuilder;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import dev.resteasy.junit.extension.annotations.RestBootstrap;

/**
 * Tests that a request method which cannot have a body fails when an entity is set.
 *
 * @author <a href="mailto:jperkins@ibm.com">James R. Perkins</a>
 */
@RestBootstrap(BodyNotAllowedTest.GetResource.class)
@ExtendWith(LeakDetectionExtension.class)
public class BodyNotAllowedTest {

    @BeforeEach
    public void resetInvocations() {
        GetResource.INVOCATIONS.set(0);
    }

    /**
     * Checks that a {@code GET} request with an entity fails without being sent, instead of being sent without the
     * entity.
     */
    @Test
    public void getWithEntity(final UriBuilder uriBuilder) {
        assertNotSent("GET", uriBuilder);
    }

    /**
     * Checks that a {@code HEAD} request with an entity fails without being sent.
     */
    @Test
    public void headWithEntity(final UriBuilder uriBuilder) {
        assertNotSent("HEAD", uriBuilder);
    }

    private static void assertNotSent(final String method, final UriBuilder uriBuilder) {
        try (Client client = EngineTestSupport.newClient()) {
            Assertions.assertThrows(ProcessingException.class,
                    () -> client.target(uriBuilder.path("get")).request().method(method, Entity.text("body")));
            Assertions.assertEquals(0, GetResource.INVOCATIONS.get(), "The request was sent to the server");
            Assertions.assertEquals(0, EngineTestSupport.pool(client).openConnections(),
                    "A connection was opened for a request that cannot be sent");
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Path("/get")
    public static class GetResource {
        static final AtomicInteger INVOCATIONS = new AtomicInteger();

        @GET
        @Produces(MediaType.TEXT_PLAIN)
        public String get() {
            INVOCATIONS.incrementAndGet();
            return "get";
        }
    }
}
