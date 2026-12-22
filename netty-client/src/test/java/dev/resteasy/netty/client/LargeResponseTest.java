/*
 * Copyright The RESTEasy Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.resteasy.netty.client;

import java.io.InputStream;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.client.Client;
import jakarta.ws.rs.client.ClientBuilder;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.StreamingOutput;
import jakarta.ws.rs.core.UriBuilder;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import dev.resteasy.junit.extension.annotations.RestBootstrap;

/**
 * Tests that a large response read as an {@link InputStream} is not buffered by the engine. While the caller does not
 * read, the engine stops reading from the connection, so the server cannot write much more than the socket buffers
 * hold.
 *
 * @author <a href="mailto:jperkins@ibm.com">James R. Perkins</a>
 */
@RestBootstrap(LargeResponseTest.LargeResource.class)
@ExtendWith(LeakDetectionExtension.class)
public class LargeResponseTest {
    private static final long SIZE = 50L * 1024 * 1024;
    // Covers the loopback socket buffers and the server's own buffers, and is far below the response size
    private static final long MAX_WRITTEN_WHILE_NOT_READING = 20L * 1024 * 1024;
    // The most unread data the engine may hold for one exchange
    private static final long MAX_HELD_BY_ENGINE = 1024 * 1024;
    private static final AtomicLong WRITTEN = new AtomicLong();

    @Test
    public void largeResponseIsStreamed(final UriBuilder uriBuilder) throws Exception {
        WRITTEN.set(0);
        try (Client client = EngineTestSupport.newClient()) {
            try (Response response = client.target(uriBuilder.path("large")).request().get()) {
                Assertions.assertEquals(200, response.getStatus());
                final InputStream in = response.readEntity(InputStream.class);
                Assertions.assertNotEquals(-1, in.read());
                final long written = awaitServerStalled();
                Assertions.assertTrue(written < MAX_WRITTEN_WHILE_NOT_READING,
                        () -> "Expected the server to stall while the client is not reading, but it wrote " + written
                                + " bytes");
                final int held = in.available();
                Assertions.assertTrue(held <= MAX_HELD_BY_ENGINE,
                        () -> "Expected the engine to hold at most " + MAX_HELD_BY_ENGINE + " unread bytes, held " + held);

                long total = 1;
                final byte[] buffer = new byte[16 * 1024];
                int read;
                while ((read = in.read(buffer)) != -1) {
                    total += read;
                }
                Assertions.assertEquals(SIZE, total);
            }
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    @Test
    public void configuredHighWaterMarkIsUsed(final UriBuilder uriBuilder) throws Exception {
        WRITTEN.set(0);
        final int highWaterMark = 8 * 1024 * 1024;
        try (Client client = EngineTestSupport.newClient(ClientBuilder.newBuilder()
                .property(NettyClientProperties.READ_HIGH_WATER_MARK, highWaterMark))) {
            try (Response response = client.target(uriBuilder.path("large")).request().get()) {
                final InputStream in = response.readEntity(InputStream.class);
                Assertions.assertNotEquals(-1, in.read());
                awaitServerStalled();
                // Reading pauses only once the unread data goes above the configured mark
                final int held = in.available();
                Assertions.assertTrue(held > highWaterMark,
                        () -> "Expected the engine to hold more than " + highWaterMark + " unread bytes, held " + held);
            }
            EngineTestSupport.assertNoActiveExchanges(client);
        }
    }

    /**
     * Waits until the server has not written anything for half a second, and returns the bytes it wrote.
     */
    private static long awaitServerStalled() throws InterruptedException {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        long previous = -1;
        long stableSince = System.nanoTime();
        while (System.nanoTime() < deadline) {
            final long current = WRITTEN.get();
            if (current != previous) {
                previous = current;
                stableSince = System.nanoTime();
            } else if (System.nanoTime() - stableSince > TimeUnit.MILLISECONDS.toNanos(500)) {
                return current;
            }
            Thread.sleep(50L);
        }
        return WRITTEN.get();
    }

    @Path("/large")
    public static class LargeResource {

        @GET
        @Produces(MediaType.APPLICATION_OCTET_STREAM)
        public StreamingOutput get() {
            return out -> {
                final byte[] chunk = new byte[64 * 1024];
                long remaining = SIZE;
                while (remaining > 0) {
                    final int len = (int) Math.min(chunk.length, remaining);
                    out.write(chunk, 0, len);
                    remaining -= len;
                    WRITTEN.addAndGet(len);
                }
                out.flush();
            };
        }
    }
}
