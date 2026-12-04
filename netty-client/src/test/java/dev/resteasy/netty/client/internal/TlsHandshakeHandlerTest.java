/*
 * Copyright The RESTEasy Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.resteasy.netty.client.internal;

import javax.net.ssl.SSLHandshakeException;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.concurrent.Promise;

/**
 * Tests where {@link TlsHandshakeHandler} sends the exceptions of a connection.
 *
 * @author <a href="mailto:jperkins@ibm.com">James R. Perkins</a>
 */
public class TlsHandshakeHandlerTest {

    @Test
    public void handshakeFailureDoesNotReachTheEndOfThePipeline() {
        final TlsHandshakeHandler handler = new TlsHandshakeHandler(null, "localhost", null);
        final EmbeddedChannel channel = new EmbeddedChannel(handler);
        final SSLHandshakeException failure = new SSLHandshakeException("untrusted");
        channel.pipeline().fireExceptionCaught(failure);
        // Throws an exception that reached the end of the pipeline, where Netty logs it
        channel.checkException();
        Assertions.assertSame(failure, handler.ready().cause());
        Assertions.assertFalse(channel.isOpen());
    }

    @Test
    public void exceptionAfterTheHandshakeIsPassedOn() {
        final TlsHandshakeHandler handler = new TlsHandshakeHandler(null, "localhost", null);
        final EmbeddedChannel channel = new EmbeddedChannel(handler);
        ((Promise<Void>) handler.ready()).setSuccess(null);
        final IllegalStateException failure = new IllegalStateException("after the handshake");
        channel.pipeline().fireExceptionCaught(failure);
        Assertions.assertSame(failure, Assertions.assertThrows(IllegalStateException.class, channel::checkException));
        channel.finishAndReleaseAll();
    }
}
