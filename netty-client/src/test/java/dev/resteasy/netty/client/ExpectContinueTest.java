/*
 * Copyright The RESTEasy Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.resteasy.netty.client;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;

import jakarta.ws.rs.client.Client;
import jakarta.ws.rs.client.ClientBuilder;
import jakarta.ws.rs.client.Entity;
import jakarta.ws.rs.core.Response;

import org.jboss.resteasy.client.jaxrs.ResteasyClientBuilder;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Tests {@code Expect: 100-continue}. The server is a socket that decides when to send {@code 100 Continue} and sees
 * every byte the client sends.
 *
 * @author <a href="mailto:jperkins@ibm.com">James R. Perkins</a>
 */
@ExtendWith(LeakDetectionExtension.class)
public class ExpectContinueTest {

    @Test
    public void entityIsSentAfter100Continue() throws Exception {
        try (ServerSocket server = newServer(); Client client = EngineTestSupport.newClient()) {
            final CompletableFuture<String> early = serve(server, (socket, in, out, head) -> {
                // Shorter than the wait for 100 Continue, so the client must still be waiting
                final int earlyBytes = available(socket, in, 300);
                out.write("HTTP/1.1 100 Continue\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                out.flush();
                final String body = readBody(in, 5);
                respond(out, 200, body);
                return Integer.toString(earlyBytes);
            });
            // The value is compared without case
            Assertions.assertEquals("hello", client.target(uri(server)).request().header("Expect", "100-Continue")
                    .post(Entity.text("hello"), String.class));
            Assertions.assertEquals("0", early.get(10, TimeUnit.SECONDS),
                    "The server received entity bytes before it sent 100 Continue");
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void entityIsNotSentAfterAnEarlyFinalResponse() throws Exception {
        try (ServerSocket server = newServer(); Client client = EngineTestSupport.newClient()) {
            final CompletableFuture<String> bodyBytes = serve(server, (socket, in, out, head) -> {
                respond(out, 417, "");
                // Longer than the wait for 100 Continue, so a timer that still fires would send the entity
                return Integer.toString(available(socket, in, 2000));
            });
            try (Response response = client.target(uri(server)).request().header("Expect", "100-continue")
                    .post(Entity.text("hello"))) {
                Assertions.assertEquals(417, response.getStatus());
            }
            Assertions.assertEquals("0", bodyBytes.get(10, TimeUnit.SECONDS));
            EngineTestSupport.assertNoActiveExchanges(client);
            // The connection is in the middle of the request, so it is closed instead of pooled
            EngineTestSupport.assertEventually(() -> EngineTestSupport.pool(client).openConnections() == 0,
                    () -> "Expected the connection to be closed");
        }
    }

    @Test
    public void entityIsSentAfterTheWaitWhenTheServerIgnoresExpect() throws Exception {
        try (ServerSocket server = newServer(); Client client = EngineTestSupport.newClient()) {
            final CompletableFuture<String> waited = serve(server, (socket, in, out, head) -> {
                final long start = System.nanoTime();
                final String body = readBody(in, 5);
                final long waitedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
                respond(out, 200, body);
                return Long.toString(waitedMillis);
            });
            Assertions.assertEquals("hello", client.target(uri(server)).request().header("Expect", "100-continue")
                    .post(Entity.text("hello"), String.class));
            // The default wait is 1 second
            final long waitedMillis = Long.parseLong(waited.get(10, TimeUnit.SECONDS));
            Assertions.assertTrue(waitedMillis >= 800, () -> "The entity arrived after " + waitedMillis + " ms");
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void waitIsConfigurable() throws Exception {
        try (ServerSocket server = newServer();
                Client client = EngineTestSupport.newClient(ClientBuilder.newBuilder()
                        .property(NettyClientProperties.EXPECT_CONTINUE_TIMEOUT, 200))) {
            final CompletableFuture<String> waited = serve(server, (socket, in, out, head) -> {
                final long start = System.nanoTime();
                final String body = readBody(in, 5);
                final long waitedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
                respond(out, 200, body);
                return Long.toString(waitedMillis);
            });
            Assertions.assertEquals("hello", client.target(uri(server)).request().header("Expect", "100-continue")
                    .post(Entity.text("hello"), String.class));
            final long waitedMillis = Long.parseLong(waited.get(10, TimeUnit.SECONDS));
            Assertions.assertTrue(waitedMillis >= 100 && waitedMillis < 800,
                    () -> "The entity arrived after " + waitedMillis + " ms");
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void redirectBeforeTheEntityResendsItOnANewConnection() throws Exception {
        try (ServerSocket server = newServer();
                Client client = EngineTestSupport.newClient(((ResteasyClientBuilder) ClientBuilder.newBuilder())
                        .setFollowRedirects(true))) {
            final CompletableFuture<String> conversation = serve(server, (socket, in, out, head) -> {
                out.write(("HTTP/1.1 307 Temporary Redirect\r\nLocation: /next\r\nContent-Length: 0\r\n\r\n")
                        .getBytes(StandardCharsets.US_ASCII));
                out.flush();
                // The entity was not sent, so the client closes the connection
                socket.setSoTimeout(2000);
                final String first = in.read() == -1 ? "closed" : "entity sent";
                try (Socket second = server.accept()) {
                    second.setSoTimeout(10_000);
                    final InputStream secondIn = second.getInputStream();
                    final OutputStream secondOut = second.getOutputStream();
                    final String secondHead = readHead(secondIn).toLowerCase(Locale.ROOT);
                    secondOut.write("HTTP/1.1 100 Continue\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                    secondOut.flush();
                    respond(secondOut, 200, readBody(secondIn, 5));
                    return first + '|' + secondHead.contains("expect: 100-continue");
                }
            });
            Assertions.assertEquals("hello", client.target(uri(server)).request().header("Expect", "100-continue")
                    .post(Entity.text("hello"), String.class));
            Assertions.assertEquals("closed|true", conversation.get(10, TimeUnit.SECONDS));
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void otherExpectValueIsSentWithTheEntityAtOnce() throws Exception {
        try (ServerSocket server = newServer(); Client client = EngineTestSupport.newClient()) {
            final CompletableFuture<String> conversation = serve(server, (socket, in, out, head) -> {
                final long start = System.nanoTime();
                final String body = readBody(in, 5);
                final long waitedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
                respond(out, 200, body);
                return head.toLowerCase(Locale.ROOT).contains("expect: other") + "|" + (waitedMillis < 800);
            });
            Assertions.assertEquals("hello", client.target(uri(server)).request().header("Expect", "other")
                    .post(Entity.text("hello"), String.class));
            Assertions.assertEquals("true|true", conversation.get(10, TimeUnit.SECONDS));
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void expectContinueIsNotSentWithoutAnEntity() throws Exception {
        try (ServerSocket server = newServer(); Client client = EngineTestSupport.newClient()) {
            final CompletableFuture<String> headers = serve(server, (socket, in, out, head) -> {
                respond(out, 200, "");
                return head.toLowerCase(Locale.ROOT);
            });
            try (Response response = client.target(uri(server)).request().header("Expect", "100-continue")
                    .header("Expect", "other").get()) {
                Assertions.assertEquals(200, response.getStatus());
            }
            final String head = headers.get(10, TimeUnit.SECONDS);
            Assertions.assertFalse(head.contains("100-continue"), head);
            // Other values are sent as given
            Assertions.assertTrue(head.contains("expect: other"), head);
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    private static ServerSocket newServer() throws IOException {
        return new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
    }

    private static String uri(final ServerSocket server) {
        return "http://127.0.0.1:" + server.getLocalPort() + "/";
    }

    /**
     * Accepts one connection, reads the request head and runs the conversation on its own thread.
     */
    private static CompletableFuture<String> serve(final ServerSocket server, final Conversation conversation) {
        return CompletableFuture.supplyAsync(() -> {
            try (Socket socket = server.accept()) {
                socket.setSoTimeout(10_000);
                final InputStream in = socket.getInputStream();
                return conversation.run(socket, in, socket.getOutputStream(), readHead(in));
            } catch (IOException e) {
                throw new CompletionException(e);
            }
        }, task -> {
            final Thread thread = new Thread(task, "expect-continue-server");
            thread.setDaemon(true);
            thread.start();
        });
    }

    private static String readHead(final InputStream in) throws IOException {
        final ByteArrayOutputStream head = new ByteArrayOutputStream();
        int matched = 0;
        while (matched < 4) {
            final int b = in.read();
            if (b == -1) {
                throw new IOException("The connection closed before the request head ended");
            }
            head.write(b);
            matched = b == "\r\n\r\n".charAt(matched) ? matched + 1 : (b == '\r' ? 1 : 0);
        }
        return head.toString(StandardCharsets.US_ASCII);
    }

    private static String readBody(final InputStream in, final int length) throws IOException {
        return new String(in.readNBytes(length), StandardCharsets.US_ASCII);
    }

    /**
     * Returns the number of bytes that arrive within the wait, stopping early if the client closes the connection.
     */
    private static int available(final Socket socket, final InputStream in, final int waitMillis) throws IOException {
        final int previous = socket.getSoTimeout();
        socket.setSoTimeout(waitMillis);
        int count = 0;
        try {
            while (in.read() != -1) {
                count++;
            }
        } catch (SocketTimeoutException ignore) {
            // Nothing more arrived within the wait
        } finally {
            if (!socket.isClosed()) {
                socket.setSoTimeout(previous);
            }
        }
        return count;
    }

    private static void respond(final OutputStream out, final int status, final String body) throws IOException {
        out.write(("HTTP/1.1 " + status + " Status\r\nContent-Type: text/plain\r\nContent-Length: " + body.length()
                + "\r\n\r\n" + body).getBytes(StandardCharsets.US_ASCII));
        out.flush();
    }

    @FunctionalInterface
    private interface Conversation {
        String run(Socket socket, InputStream in, OutputStream out, String head) throws IOException;
    }
}
