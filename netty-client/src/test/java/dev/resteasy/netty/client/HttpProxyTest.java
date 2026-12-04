/*
 * Copyright The RESTEasy Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.resteasy.netty.client;

import java.net.URI;

import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.ProcessingException;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.client.Client;
import jakarta.ws.rs.client.ClientBuilder;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriBuilder;

import org.jboss.resteasy.client.jaxrs.ResteasyClientBuilder;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import dev.resteasy.junit.extension.annotations.RestBootstrap;
import dev.resteasy.netty.client.proxy.TestProxyServer;

/**
 * Tests requests to {@code http} targets through an HTTP proxy. Some tests use the server as the proxy: the request is
 * sent to a host which does not resolve, so it only reaches the server through the proxy.
 *
 * @author <a href="mailto:jperkins@ibm.com">James R. Perkins</a>
 */
@RestBootstrap(HttpProxyTest.HostResource.class)
@ExtendWith(LeakDetectionExtension.class)
public class HttpProxyTest {
    // The .invalid top-level domain never resolves (RFC 2606)
    private static final String PROXIED_HOST = "proxied.invalid";

    @Test
    public void proxyFromProperties(final UriBuilder uriBuilder) {
        final URI uri = uriBuilder.build();
        try (Client client = EngineTestSupport.newClient(ClientBuilder.newBuilder()
                .property(ResteasyClientBuilder.PROPERTY_PROXY_HOST, uri.getHost())
                .property(ResteasyClientBuilder.PROPERTY_PROXY_PORT, uri.getPort()))) {
            assertProxied(client, uri);
        }
    }

    @Test
    public void defaultProxyOverridesProperties(final UriBuilder uriBuilder) {
        final URI uri = uriBuilder.build();
        final ResteasyClientBuilder builder = (ResteasyClientBuilder) ClientBuilder.newBuilder()
                .property(ResteasyClientBuilder.PROPERTY_PROXY_HOST, "127.0.0.1")
                .property(ResteasyClientBuilder.PROPERTY_PROXY_PORT, 1);
        try (Client client = EngineTestSupport.newClient(builder.defaultProxy(uri.getHost(), uri.getPort()))) {
            assertProxied(client, uri);
        }
    }

    @Test
    public void defaultProxyWithoutPort() {
        final ResteasyClientBuilder builder = ((ResteasyClientBuilder) ClientBuilder.newBuilder())
                .defaultProxy("myproxy.example");
        try (Client client = Assertions.assertDoesNotThrow(() -> EngineTestSupport.newClient(builder))) {
            Assertions.assertNotNull(client);
            Assertions.assertEquals(-1, builder.getDefaultProxyPort());
        }
    }

    @Test
    public void removedPropertiesUseNoProxy(final UriBuilder uriBuilder) {
        final URI uri = uriBuilder.build();
        final ClientBuilder builder = ClientBuilder.newBuilder()
                .property(ResteasyClientBuilder.PROPERTY_PROXY_HOST, uri.getHost())
                .property(ResteasyClientBuilder.PROPERTY_PROXY_PORT, uri.getPort());
        try (Client client = EngineTestSupport.newClient(builder)) {
            assertProxied(client, uri);
        }
        builder.property(ResteasyClientBuilder.PROPERTY_PROXY_HOST, null)
                .property(ResteasyClientBuilder.PROPERTY_PROXY_PORT, null);
        try (Client client = EngineTestSupport.newClient(builder)) {
            Assertions.assertThrows(ProcessingException.class,
                    () -> client.target(proxiedUri(uri)).request().get(),
                    "The request was sent without a proxy, so the host should not resolve");
        }
    }

    @Test
    public void requestIsSentInAbsoluteForm(final UriBuilder uriBuilder) throws Exception {
        final URI uri = uriBuilder.path("proxy/host").queryParam("q", "1").build();
        try (TestProxyServer proxy = new TestProxyServer(null, TestProxyServer.ConnectMode.TUNNEL);
                Client client = EngineTestSupport.newClient(((ResteasyClientBuilder) ClientBuilder.newBuilder())
                        .defaultProxy("127.0.0.1", proxy.port()))) {
            try (Response response = client.target(uri).request()
                    .header("Proxy-Authorization", "Basic dGVzdDp0ZXN0")
                    .get()) {
                Assertions.assertEquals(200, response.getStatus());
                Assertions.assertEquals(uri.getHost() + ':' + uri.getPort(), response.readEntity(String.class));
            }
            final TestProxyServer.Received received = proxy.received().get(0);
            Assertions.assertEquals("GET " + uri + " HTTP/1.1", received.requestLine());
            Assertions.assertEquals("Basic dGVzdDp0ZXN0", received.headers().get("Proxy-Authorization"));
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void callerHostDoesNotChangeTheTarget(final UriBuilder uriBuilder) throws Exception {
        final URI uri = uriBuilder.path("proxy/host").build();
        try (TestProxyServer proxy = new TestProxyServer(null, TestProxyServer.ConnectMode.TUNNEL);
                Client client = EngineTestSupport.newClient(((ResteasyClientBuilder) ClientBuilder.newBuilder())
                        .defaultProxy("127.0.0.1", proxy.port()))) {
            try (Response response = client.target(uri).request().header(HttpHeaders.HOST, "vhost.example").get()) {
                Assertions.assertEquals(200, response.getStatus());
                Assertions.assertEquals("vhost.example", response.readEntity(String.class));
            }
            Assertions.assertEquals("GET " + uri + " HTTP/1.1", proxy.received().get(0).requestLine());
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    private static void assertProxied(final Client client, final URI uri) {
        try (Response response = client.target(proxiedUri(uri)).request().get()) {
            Assertions.assertEquals(Response.Status.OK, response.getStatusInfo().toEnum());
            Assertions.assertEquals(PROXIED_HOST, response.readEntity(String.class));
        }
    }

    // The same request URI with a host which only the proxy can reach
    private static URI proxiedUri(final URI uri) {
        return UriBuilder.fromUri(uri)
                .host(PROXIED_HOST)
                .port(-1)
                .path("proxy/host")
                .build();
    }

    @Path("/proxy")
    public static class HostResource {

        @GET
        @Path("host")
        @Produces(MediaType.TEXT_PLAIN)
        public String host(@HeaderParam(HttpHeaders.HOST) final String host) {
            return host;
        }
    }
}
