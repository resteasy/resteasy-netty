/*
 * Copyright The RESTEasy Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.resteasy.netty.client;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import java.util.function.Function;

import javax.net.ServerSocketFactory;
import javax.net.ssl.SSLContext;

/**
 * A plain {@link java.net.ServerSocket} that answers each request with the raw HTTP response the test gives it, and
 * closes a connection only when the responder asks for it. It is not Netty, an embedded server or a Jakarta REST
 * server.
 * <p>
 * Tests use it for server behavior a real server does not produce on demand: malformed or partial responses, a close
 * at a chosen moment, exact header bytes, or listening on one address only. A real server would also close the
 * connection itself in some cases, which hides whether the client closes it. After a
 * {@code 101} response the server stops answering on that connection, because the connection no longer speaks
 * HTTP/1.1. Requests must not have an entity.
 * </p>
 *
 * @author <a href="mailto:jperkins@ibm.com">James R. Perkins</a>
 */
final class RawHttpServer implements AutoCloseable {
    /**
     * Appended to a response to close the connection after writing it. The marker itself is not written.
     */
    static final String THEN_CLOSE = "\u0000close";
    private final ServerSocket serverSocket;
    private final String scheme;
    private final ExecutorService executor = Executors.newCachedThreadPool();
    private final AtomicInteger acceptedConnections = new AtomicInteger();
    private final AtomicInteger openConnections = new AtomicInteger();
    private final BiFunction<Integer, String, String> responder;
    private volatile long firstConnectionDelayMillis;

    /**
     * Starts a server on a free loopback port.
     *
     * @param responder returns the raw response, including the status line and headers, for a request line such as
     *                  {@code GET /path HTTP/1.1}, or {@code null} to close the connection without a response
     */
    RawHttpServer(final Function<String, String> responder) throws IOException {
        this(null, responder);
    }

    /**
     * Starts a server on a free loopback port, with a responder that also gets the connection the request came in on.
     *
     * @param responder returns the raw response for the number of the connection, counted from 1 in the order the
     *                  server accepted them, and a request line such as {@code GET /path HTTP/1.1}, or {@code null} to
     *                  close the connection without a response
     */
    RawHttpServer(final BiFunction<Integer, String, String> responder) throws IOException {
        this(null, responder);
    }

    /**
     * Starts a server on a free loopback port, over TLS when an SSL context is given.
     *
     * @param sslContext the server's SSL context, or {@code null} for cleartext
     * @param responder  returns the raw response, including the status line and headers, for a request line such as
     *                   {@code GET /path HTTP/1.1}, or {@code null} to close the connection without a response
     */
    RawHttpServer(final SSLContext sslContext, final Function<String, String> responder) throws IOException {
        this(sslContext, (connection, requestLine) -> responder.apply(requestLine));
    }

    /**
     * Starts a server on the given address and port, over TLS when an SSL context is given.
     *
     * @param sslContext the server's SSL context, or {@code null} for cleartext
     * @param address    the address to listen on. The server does not accept connections on other addresses.
     * @param port       the port, or {@code 0} for a free one
     * @param responder  returns the raw response, including the status line and headers, for a request line such as
     *                   {@code GET /path HTTP/1.1}, or {@code null} to close the connection without a response
     *
     * @throws IOException if the address and port cannot be bound
     */
    RawHttpServer(final SSLContext sslContext, final InetAddress address, final int port,
            final Function<String, String> responder) throws IOException {
        this(sslContext, address, port, (connection, requestLine) -> responder.apply(requestLine));
    }

    private RawHttpServer(final SSLContext sslContext, final BiFunction<Integer, String, String> responder)
            throws IOException {
        this(sslContext, InetAddress.getLoopbackAddress(), 0, responder);
    }

    private RawHttpServer(final SSLContext sslContext, final InetAddress address, final int port,
            final BiFunction<Integer, String, String> responder) throws IOException {
        this.responder = responder;
        final ServerSocketFactory factory = sslContext == null ? ServerSocketFactory.getDefault()
                : sslContext.getServerSocketFactory();
        serverSocket = factory.createServerSocket(port, 50, address);
        scheme = sslContext == null ? "http" : "https";
        executor.execute(this::accept);
    }

    @Override
    public void close() throws IOException {
        serverSocket.close();
        executor.shutdownNow();
    }

    /**
     * Returns the URI of a path on this server.
     *
     * @param path the path, starting with {@code /}
     *
     * @return the absolute URI
     */
    String uri(final String path) {
        return scheme + "://127.0.0.1:" + serverSocket.getLocalPort() + path;
    }

    /**
     * Returns the port the server listens on.
     *
     * @return the port
     */
    int port() {
        return serverSocket.getLocalPort();
    }

    /**
     * Waits before reading from the first connection the server accepts. Over TLS, this holds back the handshake, so
     * the client's connect stays pending. Call it before the first connection.
     *
     * @param millis the wait in milliseconds
     *
     * @return this server
     */
    RawHttpServer delayFirstConnection(final long millis) {
        firstConnectionDelayMillis = millis;
        return this;
    }

    /**
     * Returns the number of connections the server accepted.
     *
     * @return the accepted connection count
     */
    int acceptedConnections() {
        return acceptedConnections.get();
    }

    /**
     * Returns the number of accepted connections that neither side has closed. A close by the client counts once the
     * server has written its response and reads from the connection again.
     *
     * @return the open connection count
     */
    int openConnections() {
        return openConnections.get();
    }

    private void accept() {
        while (!serverSocket.isClosed()) {
            try {
                final Socket socket = serverSocket.accept();
                final int connection = acceptedConnections.incrementAndGet();
                openConnections.incrementAndGet();
                executor.execute(() -> serve(socket, connection));
            } catch (IOException ignore) {
                return;
            }
        }
    }

    private void serve(final Socket socket, final int connection) {
        try (socket) {
            if (connection == 1 && firstConnectionDelayMillis > 0) {
                Thread.sleep(firstConnectionDelayMillis);
            }
            final BufferedReader in = new BufferedReader(
                    new InputStreamReader(socket.getInputStream(), StandardCharsets.ISO_8859_1));
            final OutputStream out = socket.getOutputStream();
            String requestLine;
            while ((requestLine = in.readLine()) != null) {
                String line;
                while ((line = in.readLine()) != null && !line.isEmpty()) {
                    // Skip the request headers
                }
                final String response = responder.apply(connection, requestLine);
                if (response == null) {
                    // Closes the connection without a response
                    return;
                }
                final boolean close = response.endsWith(THEN_CLOSE);
                out.write((close ? response.substring(0, response.length() - THEN_CLOSE.length()) : response)
                        .getBytes(StandardCharsets.ISO_8859_1));
                out.flush();
                if (close) {
                    return;
                }
                if (response.startsWith("HTTP/1.1 101 ")) {
                    // Read and discard until the client closes the connection
                    while (in.read() != -1) {
                    }
                    return;
                }
            }
        } catch (IOException ignore) {
            // The client closed the connection, or the TLS handshake failed
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            openConnections.decrementAndGet();
        }
    }
}
