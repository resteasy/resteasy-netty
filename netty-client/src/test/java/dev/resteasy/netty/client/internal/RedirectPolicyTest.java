/*
 * Copyright The RESTEasy Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.resteasy.netty.client.internal;

import java.net.URI;
import java.util.Map;

import jakarta.ws.rs.ProcessingException;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import io.netty.handler.codec.http.DefaultHttpHeaders;
import io.netty.handler.codec.http.DefaultHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;

/**
 * Tests the redirect decisions that the engine tests cannot reach without TLS.
 *
 * @author <a href="mailto:jperkins@ibm.com">James R. Perkins</a>
 */
public class RedirectPolicyTest {

    @Test
    public void httpsToHttpIsNotFollowed() {
        Assertions.assertNull(RedirectPolicy.next(URI.create("https://example.com/a"), get(),
                redirect(302, "http://example.com/b"), 0, 5, false));
    }

    @Test
    public void httpToHttpsIsFollowedAsCrossOrigin() {
        final RedirectPolicy.Redirect redirect = RedirectPolicy.next(URI.create("http://example.com/a"), get(),
                redirect(302, "https://example.com/b"), 0, 5, false);
        Assertions.assertNotNull(redirect);
        Assertions.assertEquals(URI.create("https://example.com/b"), redirect.uri());
        final HttpHeaders headers = redirect.request().headers();
        Assertions.assertFalse(headers.contains(HttpHeaderNames.AUTHORIZATION));
        Assertions.assertEquals("example.com", headers.get(HttpHeaderNames.HOST));
        Assertions.assertEquals("kept", headers.get("Custom"));
    }

    @Test
    public void httpsToHttpsIsFollowed() {
        final RedirectPolicy.Redirect redirect = RedirectPolicy.next(URI.create("https://example.com/a"), get(),
                redirect(307, "/b"), 0, 5, false);
        Assertions.assertNotNull(redirect);
        Assertions.assertEquals(URI.create("https://example.com/b"), redirect.uri());
        Assertions.assertEquals("secret", redirect.request().headers().get(HttpHeaderNames.AUTHORIZATION));
    }

    @Test
    public void locationIsResolvedAsRfc3986Does() {
        final URI base = URI.create("http://example.com/a/b?q=1#frag");
        final Map<String, String> expected = Map.of(
                "?x=2", "http://example.com/a/b?x=2",
                "", "http://example.com/a/b?q=1",
                "c", "http://example.com/a/c",
                "/c?y=3", "http://example.com/c?y=3",
                "//other.example.com/d", "http://other.example.com/d",
                "../../../c", "http://example.com/c",
                "../..", "http://example.com/",
                "http://example.com/x/./y/../z", "http://example.com/x/z");
        expected.forEach((location, target) -> Assertions.assertEquals(URI.create(target),
                RedirectPolicy.next(base, get(), redirect(302, location), 0, 5, false).uri(),
                () -> "Location: " + location));
    }

    @Test
    public void locationWithoutHostFails() {
        Assertions.assertThrows(ProcessingException.class, () -> RedirectPolicy.next(URI.create("http://example.com/a"),
                get(), redirect(302, "http:/../x"), 0, 5, false));
    }

    @Test
    public void otherStatusesAreNotRedirects() {
        for (int status : new int[] { 200, 300, 304, 305 }) {
            Assertions.assertNull(RedirectPolicy.next(URI.create("http://example.com/a"), get(),
                    redirect(status, "/b"), 0, 5, false), () -> "Status " + status);
        }
    }

    @Test
    public void crossOriginRedirectWithoutAProxyRemovesProxyAuthorization() {
        final RedirectPolicy.Redirect redirect = RedirectPolicy.next(URI.create("http://example.com/a"),
                withProxyAuthorization(), redirect(302, "http://other.example/b"), 0, 5, false);
        Assertions.assertNull(redirect.request().headers().get(HttpHeaderNames.PROXY_AUTHORIZATION));
    }

    @Test
    public void crossOriginRedirectThroughAProxyKeepsProxyAuthorization() {
        final RedirectPolicy.Redirect redirect = RedirectPolicy.next(URI.create("http://example.com/a"),
                withProxyAuthorization(), redirect(302, "http://other.example/b"), 0, 5, true);
        Assertions.assertEquals("proxy-secret",
                redirect.request().headers().get(HttpHeaderNames.PROXY_AUTHORIZATION));
    }

    @Test
    public void sameOriginRedirectKeepsProxyAuthorization() {
        final RedirectPolicy.Redirect redirect = RedirectPolicy.next(URI.create("http://example.com/a"),
                withProxyAuthorization(), redirect(302, "/b"), 0, 5, false);
        Assertions.assertEquals("proxy-secret",
                redirect.request().headers().get(HttpHeaderNames.PROXY_AUTHORIZATION));
    }

    private static RequestEncoder.EncodedRequest withProxyAuthorization() {
        final RequestEncoder.EncodedRequest request = get();
        request.headers().set(HttpHeaderNames.PROXY_AUTHORIZATION, "proxy-secret");
        return request;
    }

    private static RequestEncoder.EncodedRequest get() {
        final HttpHeaders headers = new DefaultHttpHeaders()
                .set(HttpHeaderNames.HOST, "example.com")
                .set(HttpHeaderNames.AUTHORIZATION, "secret")
                .set("Custom", "kept");
        return new RequestEncoder.EncodedRequest(HttpMethod.GET, "/a", headers, null);
    }

    private static HttpResponse redirect(final int status, final String location) {
        final HttpResponse response = new DefaultHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.valueOf(status));
        response.headers().set(HttpHeaderNames.LOCATION, location);
        return response;
    }
}
