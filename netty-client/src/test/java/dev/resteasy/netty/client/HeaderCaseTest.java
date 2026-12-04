/*
 * Copyright The RESTEasy Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.resteasy.netty.client;

import java.util.List;
import java.util.Set;

import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.client.Client;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriBuilder;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import dev.resteasy.junit.extension.annotations.RestBootstrap;

/**
 * Tests that HTTP/1.1 response header names keep the case the server sent, and that repeated headers arrive as
 * separate values.
 *
 * @author <a href="mailto:jperkins@ibm.com">James R. Perkins</a>
 */
@RestBootstrap(HeaderCaseTest.HeaderResource.class)
@ExtendWith(LeakDetectionExtension.class)
public class HeaderCaseTest {

    @Test
    public void headerNameKeepsCase(final UriBuilder uriBuilder) {
        try (Client client = EngineTestSupport.newClient()) {
            try (Response response = client.target(uriBuilder.path("headers")).request().get()) {
                final Set<String> names = response.getStringHeaders().keySet();
                Assertions.assertTrue(names.stream().anyMatch("Custom-Header"::equals),
                        () -> "Expected Custom-Header in " + names);
                Assertions.assertEquals("custom", response.getHeaderString("Custom-Header"));
                Assertions.assertEquals("ok", response.readEntity(String.class));
            }
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void repeatedHeadersAreSeparateValues(final UriBuilder uriBuilder) {
        try (Client client = EngineTestSupport.newClient()) {
            try (Response response = client.target(uriBuilder.path("headers")).request().get()) {
                Assertions.assertEquals(List.of("a=1", "b=2"), response.getStringHeaders().get("Set-Cookie"));
                Assertions.assertEquals("ok", response.readEntity(String.class));
            }
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void surroundingWhitespaceIsNotSent(final UriBuilder uriBuilder) {
        try (Client client = EngineTestSupport.newClient()) {
            Assertions.assertEquals("[Basic dGVzdA==]", client.target(uriBuilder.path("headers/authorization"))
                    .request().header("Authorization", " Basic dGVzdA==\t").get(String.class));
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Path("/headers")
    public static class HeaderResource {

        @GET
        @Path("authorization")
        @Produces(MediaType.TEXT_PLAIN)
        public String authorization(@HeaderParam("Authorization") final String authorization) {
            return "[" + authorization + "]";
        }

        @GET
        @Produces(MediaType.TEXT_PLAIN)
        public Response get() {
            return Response.ok("ok")
                    .header("Custom-Header", "custom")
                    .header("Set-Cookie", "a=1")
                    .header("Set-Cookie", "b=2")
                    .build();
        }
    }
}
