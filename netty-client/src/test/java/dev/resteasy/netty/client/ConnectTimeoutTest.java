/*
 * Copyright The RESTEasy Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.resteasy.netty.client;

import java.io.IOException;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import jakarta.ws.rs.ProcessingException;
import jakarta.ws.rs.client.Client;
import jakarta.ws.rs.client.ClientBuilder;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Tests the connect timeout against an address that does not answer connection attempts.
 *
 * @author <a href="mailto:jperkins@ibm.com">James R. Perkins</a>
 */
@ExtendWith(LeakDetectionExtension.class)
public class ConnectTimeoutTest {
    private static final int CONNECT_TIMEOUT = 200;
    // A non-routable address, which drops connection attempts on most networks
    private static final InetSocketAddress NON_ROUTABLE = new InetSocketAddress("10.255.255.1", 81);

    private final List<AutoCloseable> resources = new ArrayList<>();

    @AfterEach
    public void closeResources() throws Exception {
        for (AutoCloseable resource : resources) {
            resource.close();
        }
        resources.clear();
    }

    @Test
    public void connectTimesOut() throws IOException {
        final InetSocketAddress address = unresponsiveAddress();
        try (Client client = EngineTestSupport.newClient(ClientBuilder.newBuilder()
                .connectTimeout(CONNECT_TIMEOUT, TimeUnit.MILLISECONDS))) {
            final long start = System.nanoTime();
            final ProcessingException e = Assertions.assertThrows(ProcessingException.class,
                    () -> client.target("http://" + address.getHostString() + ":" + address.getPort() + "/")
                            .request().get(String.class));
            final long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            Assertions.assertInstanceOf(ConnectException.class, e.getCause());
            // Netty's default is 30 seconds, so a failure this early came from the configured timeout
            Assertions.assertTrue(elapsed >= CONNECT_TIMEOUT - 50 && elapsed < 5000,
                    () -> "Expected the connect timeout after about " + CONNECT_TIMEOUT + " ms, took " + elapsed + " ms");
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    /**
     * Returns an address where a connection attempt times out. The non-routable address is preferred. Where the
     * network rejects it at once, a loopback server whose accept backlog is full is used instead.
     */
    private InetSocketAddress unresponsiveAddress() throws IOException {
        if (timesOut(NON_ROUTABLE)) {
            return NON_ROUTABLE;
        }
        final ServerSocket server = new ServerSocket(0, 0, InetAddress.getLoopbackAddress());
        resources.add(server);
        final InetSocketAddress address = new InetSocketAddress(InetAddress.getLoopbackAddress(),
                server.getLocalPort());
        // The server never accepts, so connections fill its backlog until the next one is not answered
        for (int i = 0; i < 16; i++) {
            if (timesOut(address)) {
                return address;
            }
        }
        Assumptions.abort("No address was found where a connection attempt times out");
        return null;
    }

    private boolean timesOut(final InetSocketAddress address) {
        final Socket socket = new Socket();
        try {
            socket.connect(address, CONNECT_TIMEOUT);
            // The connection was made, and it stays open to fill the backlog
            resources.add(socket);
            return false;
        } catch (SocketTimeoutException e) {
            closeQuietly(socket);
            return true;
        } catch (IOException e) {
            closeQuietly(socket);
            return false;
        }
    }

    private static void closeQuietly(final Socket socket) {
        try {
            socket.close();
        } catch (IOException ignore) {
        }
    }
}
