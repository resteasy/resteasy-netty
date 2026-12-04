/*
 * Copyright The RESTEasy Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.resteasy.netty.client;

import java.net.URI;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;

import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.ProcessingException;
import jakarta.ws.rs.client.Client;
import jakarta.ws.rs.client.ClientBuilder;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriBuilder;

import org.jboss.resteasy.client.jaxrs.ResteasyClientBuilder;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import dev.resteasy.junit.extension.annotations.RestBootstrap;
import dev.resteasy.junit.extension.annotations.SelfSignedCert;
import dev.resteasy.junit.extension.annotations.SslCert;
import dev.resteasy.junit.extension.api.SelfSignedCertificate;
import dev.resteasy.netty.client.proxy.TestProxyServer;

/**
 * Tests requests to {@code https} targets through an HTTP proxy, which tunnels them with {@code CONNECT}, and requests
 * through a proxy with the {@code https} scheme.
 *
 * @author <a href="mailto:jperkins@ibm.com">James R. Perkins</a>
 */
@SelfSignedCert
@RestBootstrap({ HttpsProxyTest.TunnelledResource.class, Http2ServerSupport.ProtocolFilter.class })
@ExtendWith(LeakDetectionExtension.class)
public class HttpsProxyTest {

    private static final String OK = "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: 2\r\n\r\nok";

    @SslCert
    private SelfSignedCertificate certificate;

    @Test
    public void requestIsTunnelled(final UriBuilder uriBuilder) throws Exception {
        final URI uri = uriBuilder.path("tunnelled").build();
        final List<String> verifiedHosts = new CopyOnWriteArrayList<>();
        try (TestProxyServer proxy = new TestProxyServer(null, TestProxyServer.ConnectMode.TUNNEL);
                Client client = EngineTestSupport.newClient(((ResteasyClientBuilder) ClientBuilder.newBuilder()
                        .sslContext(certificate.clientSslContext())
                        .hostnameVerifier((host, session) -> verifiedHosts.add(host)))
                                .defaultProxy("127.0.0.1", proxy.port()))) {
            try (Response response = client.target(uri).request()
                    .header("Proxy-Authorization", "Basic dGVzdDp0ZXN0")
                    .get()) {
                Assertions.assertEquals(200, response.getStatus());
                Assertions.assertEquals("none", response.readEntity(String.class),
                        "Proxy-Authorization was sent to the target through the tunnel");
                Assertions.assertEquals("HTTP/2.0", response.getHeaderString(Http2ServerSupport.PROTOCOL_HEADER));
            }
            Assertions.assertEquals(List.of("CONNECT " + uri.getHost() + ':' + uri.getPort() + " HTTP/1.1"),
                    proxy.received().stream().map(TestProxyServer.Received::requestLine).toList());
            Assertions.assertEquals("Basic dGVzdDp0ZXN0",
                    proxy.received().get(0).headers().get("Proxy-Authorization"),
                    "The CONNECT did not carry the caller's Proxy-Authorization");
            // The certificate is verified against the target, not the proxy
            Assertions.assertEquals(List.of(uri.getHost()), verifiedHosts);
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void differentCredentialsUseDifferentTunnels(final UriBuilder uriBuilder) throws Exception {
        final URI uri = uriBuilder.path("tunnelled").build();
        try (TestProxyServer proxy = new TestProxyServer(null, TestProxyServer.ConnectMode.TUNNEL);
                Client client = EngineTestSupport.newClient(((ResteasyClientBuilder) ClientBuilder.newBuilder()
                        .sslContext(certificate.clientSslContext()))
                                .defaultProxy("127.0.0.1", proxy.port()))) {
            for (String credentials : List.of("Basic YTph", "Basic Yjpi", "Basic YTph")) {
                Assertions.assertEquals("none", client.target(uri).request()
                        .header("Proxy-Authorization", credentials)
                        .get(String.class));
            }
            // The third request reuses the first tunnel
            Assertions.assertEquals(List.of("Basic YTph", "Basic Yjpi"), proxy.received().stream()
                    .map(received -> received.headers().get("Proxy-Authorization"))
                    .toList());
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void rejectedTunnelFailsWithTheStatus(final UriBuilder uriBuilder) throws Exception {
        final URI uri = uriBuilder.path("tunnelled").build();
        try (TestProxyServer proxy = new TestProxyServer(null, TestProxyServer.ConnectMode.REJECT);
                Client client = EngineTestSupport.newClient(((ResteasyClientBuilder) ClientBuilder.newBuilder()
                        .sslContext(certificate.clientSslContext()))
                                .defaultProxy("127.0.0.1", proxy.port()))) {
            final ProcessingException e = Assertions.assertThrows(ProcessingException.class,
                    () -> client.target(uri).request().get(String.class));
            Assertions.assertTrue(e.getMessage().contains("407"), () -> "The status is not in the message: " + e);
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void httpsProxyTunnelsAnHttpsTarget(final UriBuilder uriBuilder) throws Exception {
        final URI uri = uriBuilder.path("tunnelled").build();
        try (TestProxyServer proxy = new TestProxyServer(certificate.serverSslContext(), TestProxyServer.ConnectMode.TUNNEL);
                Client client = httpsProxyClient(uri.getHost(), proxy, certificate.clientSslContext())) {
            Assertions.assertEquals("none", client.target(uri).request().get(String.class));
            Assertions.assertEquals(List.of("CONNECT " + uri.getHost() + ':' + uri.getPort() + " HTTP/1.1"),
                    proxy.received().stream().map(TestProxyServer.Received::requestLine).toList());
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void httpsProxyForwardsAnHttpTarget(final UriBuilder uriBuilder) throws Exception {
        try (RawHttpServer target = new RawHttpServer(requestLine -> OK);
                TestProxyServer proxy = new TestProxyServer(certificate.serverSslContext(), TestProxyServer.ConnectMode.TUNNEL);
                Client client = httpsProxyClient(uriBuilder.build().getHost(), proxy,
                        certificate.clientSslContext())) {
            final String uri = target.uri("/plain");
            Assertions.assertEquals("ok", client.target(uri).request().get(String.class));
            Assertions.assertEquals(List.of("GET " + uri + " HTTP/1.1"),
                    proxy.received().stream().map(TestProxyServer.Received::requestLine).toList());
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void httpsProxyIsVerifiedAgainstItsHost(final UriBuilder uriBuilder) throws Exception {
        final URI httpsTarget = uriBuilder.path("tunnelled").build();
        try (RawHttpServer httpTarget = new RawHttpServer(requestLine -> OK);
                TestProxyServer proxy = new TestProxyServer(WrongHostnameCertificate.serverContext(),
                        TestProxyServer.ConnectMode.TUNNEL);
                // The verifier accepts every host, and still does not apply to the proxy
                Client client = EngineTestSupport.newClient(((ResteasyClientBuilder) ClientBuilder.newBuilder()
                        .sslContext(WrongHostnameCertificate.trustingContext())
                        .hostnameVerifier((host, session) -> true))
                                .defaultProxy(httpsTarget.getHost(), proxy.port(), "https"))) {
            for (String uri : List.of(httpTarget.uri("/plain"), httpsTarget.toString())) {
                final ProcessingException e = Assertions.assertThrows(ProcessingException.class,
                        () -> client.target(uri).request().get(String.class));
                Assertions.assertInstanceOf(SSLException.class, rootCause(e), () -> uri + " failed with " + e);
            }
            Assertions.assertEquals(List.of(), proxy.received());
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void tunnelOpensOnAnyTwoHundredHead(final UriBuilder uriBuilder) throws Exception {
        final URI uri = uriBuilder.path("tunnelled").build();
        try (TestProxyServer proxy = new TestProxyServer(null, TestProxyServer.ConnectMode.TUNNEL_WITH_202);
                Client client = tunnelClient(proxy, 5_000)) {
            Assertions.assertEquals("none", client.target(uri).request().get(String.class));
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void unansweredTunnelTimesOut(final UriBuilder uriBuilder) throws Exception {
        final URI uri = uriBuilder.path("tunnelled").build();
        try (TestProxyServer proxy = new TestProxyServer(null, TestProxyServer.ConnectMode.IGNORE);
                Client client = tunnelClient(proxy, 500)) {
            final ProcessingException e = Assertions.assertThrows(ProcessingException.class,
                    () -> client.target(uri).request().get(String.class));
            Assertions.assertTrue(hasCause(e, TimeoutException.class), () -> "Expected a tunnel timeout: " + e);
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void tunnelClosedByTheProxyFails(final UriBuilder uriBuilder) throws Exception {
        final URI uri = uriBuilder.path("tunnelled").build();
        try (TestProxyServer proxy = new TestProxyServer(null, TestProxyServer.ConnectMode.CLOSE);
                Client client = tunnelClient(proxy, 5_000)) {
            Assertions.assertThrows(ProcessingException.class, () -> client.target(uri).request().get(String.class));
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void malformedTunnelAnswerFailsWithTheDecoderCause(final UriBuilder uriBuilder) throws Exception {
        final URI uri = uriBuilder.path("tunnelled").build();
        try (TestProxyServer proxy = new TestProxyServer(null, TestProxyServer.ConnectMode.MALFORMED);
                Client client = tunnelClient(proxy, 5_000)) {
            final ProcessingException e = Assertions.assertThrows(ProcessingException.class,
                    () -> client.target(uri).request().get(String.class));
            Assertions.assertFalse(String.valueOf(e.getMessage()).contains("answered CONNECT with"),
                    () -> "A malformed answer was reported as a status: " + e);
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    // The connect timeout also limits the wait for the proxy's answer to CONNECT
    private Client tunnelClient(final TestProxyServer proxy, final long connectTimeoutMillis) {
        return EngineTestSupport.newClient(((ResteasyClientBuilder) ClientBuilder.newBuilder()
                .sslContext(certificate.clientSslContext())
                .connectTimeout(connectTimeoutMillis, TimeUnit.MILLISECONDS))
                        .defaultProxy("127.0.0.1", proxy.port()));
    }

    private static boolean hasCause(final Throwable error, final Class<? extends Throwable> type) {
        Throwable current = error;
        while (current != null) {
            if (type.isInstance(current)) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private static Client httpsProxyClient(final String proxyHost, final TestProxyServer proxy,
            final SSLContext sslContext) {
        return EngineTestSupport.newClient(((ResteasyClientBuilder) ClientBuilder.newBuilder()
                .sslContext(sslContext))
                        .defaultProxy(proxyHost, proxy.port(), "https"));
    }

    private static Throwable rootCause(final Throwable error) {
        Throwable current = error;
        while (current.getCause() != null && !(current instanceof SSLException)) {
            current = current.getCause();
        }
        return current;
    }

    @Path("/tunnelled")
    public static class TunnelledResource {

        @GET
        public String proxyAuthorization(@HeaderParam("Proxy-Authorization") final String proxyAuthorization) {
            return proxyAuthorization == null ? "none" : proxyAuthorization;
        }
    }
}
