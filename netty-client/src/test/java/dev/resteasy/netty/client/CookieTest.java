/*
 * Copyright The RESTEasy Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.resteasy.netty.client;

import java.net.URI;

import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.client.Client;
import jakarta.ws.rs.client.ClientBuilder;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.NewCookie;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriBuilder;
import jakarta.ws.rs.core.UriInfo;

import org.jboss.resteasy.client.jaxrs.ResteasyClientBuilder;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import dev.resteasy.junit.extension.annotations.RestBootstrap;

/**
 * Tests the per-client cookie store.
 *
 * @author <a href="mailto:jperkins@ibm.com">James R. Perkins</a>
 */
@RestBootstrap(CookieTest.CookieResource.class)
@ExtendWith(LeakDetectionExtension.class)
public class CookieTest {

    @Test
    public void cookieIsSentOnTheNextRequest(final UriBuilder uriBuilder) {
        try (Client client = cookieClient()) {
            setCookie(client, uriBuilder, "session", "abc");
            Assertions.assertEquals("session=abc", cookieHeader(client, uriBuilder));
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void callerCookieIsKept(final UriBuilder uriBuilder) {
        try (Client client = cookieClient()) {
            setCookie(client, uriBuilder, "session", "abc");
            Assertions.assertEquals("mine=1; session=abc", client.target(uriBuilder.clone().path("cookies")).request()
                    .header(HttpHeaders.COOKIE, "mine=1").get(String.class));
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void cookieSetOnARedirectIsSentOnTheRedirectedRequest(final UriBuilder uriBuilder) {
        try (Client client = EngineTestSupport.newClient(((ResteasyClientBuilder) ClientBuilder.newBuilder())
                .enableCookieManagement().setFollowRedirects(true))) {
            Assertions.assertEquals("redirected=yes", client.target(uriBuilder.clone().path("redirect")).request()
                    .get(String.class));
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void crossOriginRedirectSendsTheCookiesOfTheNewOrigin(final UriBuilder uriBuilder) {
        final URI base = uriBuilder.build();
        final String otherHost = "localhost".equals(base.getHost()) ? "127.0.0.1" : "localhost";
        final UriBuilder other = UriBuilder.fromUri(base).host(otherHost);
        try (Client client = EngineTestSupport.newClient(((ResteasyClientBuilder) ClientBuilder.newBuilder())
                .enableCookieManagement().setFollowRedirects(true))) {
            setCookie(client, other, "other", "1");
            // The caller's cookie is for the first origin, so it is removed, and the stored cookie is added
            Assertions.assertEquals("other=1", client.target(base).path("to")
                    .queryParam("location", other.clone().path("cookies").build()).request()
                    .header(HttpHeaders.COOKIE, "mine=1").get(String.class));
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void nothingIsStoredWhenCookieManagementIsOff(final UriBuilder uriBuilder) {
        try (Client client = EngineTestSupport.newClient()) {
            final Response response = client.target(uriBuilder.clone().path("set/session/abc")).request().get();
            try (response) {
                // The caller still sees the cookie the response sets
                Assertions.assertEquals("abc", response.getCookies().get("session").getValue());
            }
            Assertions.assertEquals("none", cookieHeader(client, uriBuilder));
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void clientsDoNotShareCookies(final UriBuilder uriBuilder) {
        try (Client first = cookieClient(); Client second = cookieClient()) {
            setCookie(first, uriBuilder, "session", "first");
            Assertions.assertEquals("session=first", cookieHeader(first, uriBuilder));
            Assertions.assertEquals("none", cookieHeader(second, uriBuilder));
            EngineTestSupport.assertNoActiveExchanges(first);
            EngineTestSupport.assertNoActiveExchanges(second);
        }
    }

    private static Client cookieClient() {
        return EngineTestSupport.newClient(((ResteasyClientBuilder) ClientBuilder.newBuilder())
                .enableCookieManagement());
    }

    private static void setCookie(final Client client, final UriBuilder uriBuilder, final String name,
            final String value) {
        final URI uri = uriBuilder.clone().path("set/{name}/{value}").build(name, value);
        try (Response response = client.target(uri).request().get()) {
            Assertions.assertEquals(204, response.getStatus());
        }
    }

    private static String cookieHeader(final Client client, final UriBuilder uriBuilder) {
        return client.target(uriBuilder.clone().path("cookies")).request().get(String.class);
    }

    @Path("/")
    public static class CookieResource {

        @GET
        @Path("set/{name}/{value}")
        public Response set(@PathParam("name") final String name, @PathParam("value") final String value) {
            return Response.noContent().cookie(new NewCookie.Builder(name).value(value).path("/").build()).build();
        }

        @GET
        @Path("redirect")
        public Response redirect(@Context final UriInfo uriInfo) {
            return Response.status(302).location(uriInfo.getBaseUriBuilder().path("cookies").build())
                    .cookie(new NewCookie.Builder("redirected").value("yes").path("/").build()).build();
        }

        @GET
        @Path("to")
        public Response to(@QueryParam("location") final URI location) {
            return Response.status(302).location(location).build();
        }

        @GET
        @Path("cookies")
        public Response cookies(@Context final HttpHeaders headers) {
            final String cookie = headers.getHeaderString(HttpHeaders.COOKIE);
            return Response.ok(cookie == null ? "none" : cookie, MediaType.TEXT_PLAIN).build();
        }
    }
}
