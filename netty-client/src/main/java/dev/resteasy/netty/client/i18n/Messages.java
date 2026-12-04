/*
 * Copyright The RESTEasy Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.resteasy.netty.client.i18n;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.lang.invoke.MethodHandles;
import java.net.ConnectException;
import java.net.URI;
import java.util.concurrent.TimeoutException;

import javax.net.ssl.SSLPeerUnverifiedException;

import jakarta.ws.rs.ProcessingException;

import org.jboss.logging.annotations.Cause;
import org.jboss.logging.annotations.Message;
import org.jboss.logging.annotations.MessageBundle;
import org.jboss.logging.annotations.ValidIdRange;

/**
 * Messages of the Netty client engine. Ids range from 1 to 999.
 *
 * @author <a href="mailto:jperkins@ibm.com">James R. Perkins</a>
 */
@MessageBundle(projectCode = "RESTEASY-NETTY")
@ValidIdRange(max = 999)
public interface Messages {
    Messages MESSAGES = org.jboss.logging.Messages.getBundle(MethodHandles.lookup(), Messages.class);

    @Message(id = 1, value = "The client is closed")
    ProcessingException clientClosed();

    @Message(id = 2, value = "A synchronous request cannot be made from a client event loop thread")
    ProcessingException syncRequestOnEventLoop();

    @Message(id = 3, value = "Interrupted while waiting for the response")
    ProcessingException interruptedWaitingForResponse(@Cause InterruptedException cause);

    @Message(id = 4, value = "The response body stream is closed")
    IOException responseBodyClosed();

    @Message(id = 5, value = "The connection failed before the response body was complete")
    IOException connectionFailedBeforeBodyComplete(@Cause Throwable cause);

    @Message(id = 6, value = "Interrupted while waiting for the response body")
    InterruptedIOException interruptedWaitingForResponseBody();

    @Message(id = 7, value = "No response data was received within the read timeout of %d ms")
    TimeoutException readTimeout(long timeoutMillis);

    @Message(id = 8, value = "The connection closed before the response was complete")
    IOException connectionClosedBeforeResponse();

    @Message(id = 9, value = "The request entity was already deleted")
    IOException requestEntityDeleted();

    @Message(id = 10, value = "The URI must have a scheme and a host: %s")
    IllegalArgumentException uriWithoutSchemeOrHost(URI uri);

    @Message(id = 11, value = "A %s request cannot have an entity")
    ProcessingException entityNotAllowed(String method);

    @Message(id = 12, value = "Failed to write the request entity")
    ProcessingException failedToWriteEntity(@Cause IOException cause);

    @Message(id = 13, value = "The %d redirect response has no Location header")
    ProcessingException redirectWithoutLocation(int status);

    @Message(id = 14, value = "The redirect location is not a valid http or https URI: %s")
    ProcessingException invalidRedirectLocation(String location, @Cause Throwable cause);

    @Message(id = 15, value = "The redirect limit of %d was exceeded")
    ProcessingException tooManyRedirects(int maxRedirects);

    @Message(id = 16, value = "No connection became available within the checkout timeout of %d ms")
    TimeoutException connectionCheckoutTimeout(long timeoutMillis);

    @Message(id = 17, value = "The host name verifier rejected the host %s")
    SSLPeerUnverifiedException hostnameRejected(String host);

    @Message(id = 18, value = "The host name verifier failed for the host %s")
    SSLPeerUnverifiedException hostnameVerifierFailed(@Cause Throwable cause, String host);

    @Message(id = 19, value = "The server reset the HTTP/2 stream with error code %d")
    IOException streamReset(long errorCode);

    @Message(id = 20, value = "The server sent GOAWAY without processing the request")
    IOException streamNotProcessed();

    @Message(id = 21, value = "The server did not allow HTTP/2 streams within %d ms of the TLS handshake")
    TimeoutException http2SettingsTimeout(long timeoutMillis);

    @Message(id = 22, value = "The proxy %s answered CONNECT with %d %s")
    IOException proxyRejectedTunnel(String proxy, int status, String reason);

    @Message(id = 23, value = "The proxy %s did not answer CONNECT within %d ms")
    TimeoutException proxyTunnelTimeout(String proxy, long timeoutMillis);

    @Message(id = 24, value = "The proxy scheme %s is not supported, only http and https are")
    IllegalArgumentException unsupportedProxyScheme(String scheme);

    @Message(id = 25, value = "Could not connect to %s port %d at any of its addresses: %s")
    ConnectException connectFailed(String host, int port, String attempts);

    @Message(id = 26, value = "The response body cannot wait for data on the event loop thread of its connection")
    IOException bodyReadOnEventLoop();

    @Message(id = 27, value = "The event loop group of the client is shut down")
    IllegalStateException eventLoopGroupShutDown();

    @Message(id = 28, value = "The URI scheme %s is not supported, only http and https are: %s")
    IllegalArgumentException unsupportedScheme(String scheme, URI uri);
}
