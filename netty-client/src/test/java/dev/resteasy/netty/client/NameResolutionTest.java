/*
 * Copyright The RESTEasy Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.resteasy.netty.client;

import java.io.IOException;
import java.net.BindException;
import java.net.ConnectException;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.Arrays;
import java.util.function.Function;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;

import jakarta.ws.rs.ProcessingException;
import jakarta.ws.rs.client.Client;
import jakarta.ws.rs.client.ClientBuilder;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import dev.resteasy.junit.extension.annotations.SelfSignedCert;
import dev.resteasy.junit.extension.annotations.SslCert;
import dev.resteasy.junit.extension.api.SelfSignedCertificate;

/**
 * Tests that the engine tries every address a host name resolves to, and that TLS identity stays bound to the host
 * name. The tests use the JDK's own resolution of {@code localhost}, which returns {@code 127.0.0.1} first and
 * {@code ::1} second, so a server that listens on {@code ::1} only is reachable only through the second address. On a
 * host where {@code localhost} does not resolve that way, or {@code ::1} cannot be bound, the tests are skipped.
 * <p>
 * The {@code localhost} certificate comes from {@link SelfSignedCert}, and {@link WrongHostnameCertificate} is a
 * trusted certificate for another name.
 * </p>
 *
 * @author <a href="mailto:jperkins@ibm.com">James R. Perkins</a>
 */
@SelfSignedCert
@ExtendWith(LeakDetectionExtension.class)
public class NameResolutionTest {
    private static final String OK = "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: 2\r\n\r\nok";
    private static final Function<String, String> RESPOND_OK = requestLine -> OK;
    private static InetAddress ipv4;
    private static InetAddress ipv6;

    @SslCert
    private SelfSignedCertificate certificate;

    @BeforeAll
    public static void localhostResolvesToIpv4ThenIpv6() throws IOException {
        final InetAddress[] addresses = InetAddress.getAllByName("localhost");
        Assumptions.assumeTrue(addresses.length == 2 && addresses[0] instanceof Inet4Address
                && addresses[1] instanceof Inet6Address,
                () -> "localhost must resolve to an IPv4 address and then an IPv6 address, but resolves to "
                        + Arrays.toString(addresses));
        ipv4 = addresses[0];
        ipv6 = addresses[1];
        try (ServerSocket ignored = new ServerSocket(0, 1, ipv6)) {
            // The IPv6 loopback address can be bound
        } catch (IOException e) {
            Assumptions.assumeTrue(false, () -> "Cannot listen on " + ipv6 + ": " + e);
        }
    }

    @Test
    public void secondAddressIsTriedWhenTheFirstRefuses() throws Exception {
        try (RawHttpServer server = new RawHttpServer(certificate.serverSslContext(), ipv6, 0, RESPOND_OK);
                Client client = EngineTestSupport.newClient(ClientBuilder.newBuilder()
                        .sslContext(certificate.clientSslContext()))) {
            Assertions.assertEquals("ok",
                    client.target("https://localhost:" + server.port() + "/").request().get(String.class));
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void nameIsCheckedOnTheSecondAddress() throws Exception {
        try (RawHttpServer server = new RawHttpServer(WrongHostnameCertificate.serverContext(), ipv6, 0, RESPOND_OK);
                Client client = EngineTestSupport.newClient(ClientBuilder.newBuilder()
                        .sslContext(WrongHostnameCertificate.trustingContext()))) {
            final ProcessingException e = Assertions.assertThrows(ProcessingException.class,
                    () -> client.target("https://localhost:" + server.port() + "/").request().get(String.class));
            Assertions.assertInstanceOf(SSLException.class, e.getCause());
            Assertions.assertEquals(1, server.acceptedConnections(), "The engine must have reached " + ipv6);
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void tlsFailureOnTheFirstAddressIsNotRetried() throws Exception {
        try (RawHttpServer second = new RawHttpServer(certificate.serverSslContext(), ipv6, 0, RESPOND_OK);
                RawHttpServer first = onPort(WrongHostnameCertificate.serverContext(), ipv4, second.port());
                Client client = EngineTestSupport.newClient(ClientBuilder.newBuilder()
                        .sslContext(WrongHostnameCertificate.trustingContext()))) {
            final ProcessingException e = Assertions.assertThrows(ProcessingException.class,
                    () -> client.target("https://localhost:" + first.port() + "/").request().get(String.class));
            Assertions.assertInstanceOf(SSLException.class, e.getCause());
            Assertions.assertEquals(1, first.acceptedConnections());
            Assertions.assertEquals(0, second.acceptedConnections(), "A TLS failure must not move on to " + ipv6);
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void failureNamesEveryAddress() throws Exception {
        final int port = unusedPort();
        try (Client client = EngineTestSupport.newClient()) {
            final ProcessingException e = Assertions.assertThrows(ProcessingException.class,
                    () -> client.target("http://localhost:" + port + "/").request().get(String.class));
            final ConnectException cause = Assertions.assertInstanceOf(ConnectException.class, e.getCause());
            final String message = cause.getMessage();
            Assertions.assertTrue(message.contains("localhost"), message);
            Assertions.assertTrue(message.contains(Integer.toString(port)), message);
            Assertions.assertTrue(message.contains(ipv4.getHostAddress()), message);
            Assertions.assertTrue(message.contains(ipv6.getHostAddress()), message);
            Assertions.assertEquals(2, cause.getSuppressed().length, () -> Arrays.toString(cause.getSuppressed()));
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    // A free port on the IPv6 address is not always free on the IPv4 address. Then the test is skipped, not failed.
    private static RawHttpServer onPort(final SSLContext sslContext, final InetAddress address, final int port)
            throws IOException {
        try {
            return new RawHttpServer(sslContext, address, port, RESPOND_OK);
        } catch (BindException e) {
            Assumptions.assumeTrue(false, () -> "Port " + port + " is in use on " + address);
            throw e;
        }
    }

    // A port with no listener on either address
    private static int unusedPort() throws IOException {
        for (int i = 0; i < 10; i++) {
            final int port;
            try (ServerSocket socket = new ServerSocket(0, 1, ipv6)) {
                port = socket.getLocalPort();
            }
            try (ServerSocket socket = new ServerSocket(port, 1, ipv4)) {
                return port;
            } catch (BindException ignore) {
                // In use on the IPv4 address, try another
            }
        }
        throw new IOException("No port is free on both " + ipv4 + " and " + ipv6);
    }
}
