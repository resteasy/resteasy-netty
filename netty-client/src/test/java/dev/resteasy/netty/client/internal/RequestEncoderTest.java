/*
 * Copyright The RESTEasy Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.resteasy.netty.client.internal;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import io.netty.handler.codec.http.DefaultHttpHeaders;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpRequest;

/**
 * Tests the request heads an encoded request writes.
 *
 * @author <a href="mailto:jperkins@ibm.com">James R. Perkins</a>
 */
public class RequestEncoderTest {

    @Test
    public void headHasItsOwnHeaders() {
        final HttpHeaders headers = new DefaultHttpHeaders().add("Test", "value");
        final RequestEncoder.EncodedRequest request = new RequestEncoder.EncodedRequest(HttpMethod.GET, "/", headers,
                null);
        final HttpRequest head = request.head();
        // As the HTTP/2 codec does before it converts the head
        head.headers().add("x-http2-scheme", "https");
        Assertions.assertFalse(request.headers().contains("x-http2-scheme"),
                "A change to the written head reached the request, so a redirect or retry would send it");
        Assertions.assertEquals("value", request.head().headers().get("Test"));
    }
}
