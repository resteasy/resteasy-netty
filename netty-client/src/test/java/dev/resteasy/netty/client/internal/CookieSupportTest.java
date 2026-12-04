/*
 * Copyright The RESTEasy Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.resteasy.netty.client.internal;

import java.net.URI;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import io.netty.handler.codec.http.DefaultHttpHeaders;
import io.netty.handler.codec.http.DefaultHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;

/**
 * Tests which stored cookies are sent, and their form.
 *
 * @author <a href="mailto:jperkins@ibm.com">James R. Perkins</a>
 */
public class CookieSupportTest {

    @Test
    public void version1CookieIsSentAsNameValue() {
        final CookieSupport cookies = new CookieSupport();
        cookies.store(URI.create("http://localhost:8080/set"), setCookie("session=abc;Version=1;Path=/"));
        Assertions.assertEquals("session=abc", cookieHeader(cookies, "http://localhost:8080/other"));
    }

    @Test
    public void pathMustMatchOnASegmentBoundary() {
        final CookieSupport cookies = new CookieSupport();
        cookies.store(URI.create("http://example.com/a"), setCookie("scoped=1; Path=/a"));
        Assertions.assertEquals("scoped=1", cookieHeader(cookies, "http://example.com/a"));
        Assertions.assertEquals("scoped=1", cookieHeader(cookies, "http://example.com/a/b"));
        Assertions.assertNull(cookieHeader(cookies, "http://example.com/ab"));
        Assertions.assertNull(cookieHeader(cookies, "http://example.com/"));
    }

    @Test
    public void cookieWithoutPathGetsTheRfc6265DefaultPath() {
        final CookieSupport cookies = new CookieSupport();
        cookies.store(URI.create("http://example.com/api/login"), setCookie("session=abc"));
        Assertions.assertEquals("session=abc", cookieHeader(cookies, "http://example.com/api"));
        Assertions.assertEquals("session=abc", cookieHeader(cookies, "http://example.com/api/items"));
        Assertions.assertNull(cookieHeader(cookies, "http://example.com/apis"));
        Assertions.assertNull(cookieHeader(cookies, "http://example.com/"));
    }

    @Test
    public void cookieSetAtTheRootWithoutPathIsSentEverywhere() {
        final CookieSupport cookies = new CookieSupport();
        cookies.store(URI.create("http://example.com/login"), setCookie("session=abc"));
        Assertions.assertEquals("session=abc", cookieHeader(cookies, "http://example.com/"));
        Assertions.assertEquals("session=abc", cookieHeader(cookies, "http://example.com/other/path"));
    }

    @Test
    public void mostSpecificPathIsSentFirst() {
        final CookieSupport cookies = new CookieSupport();
        cookies.store(URI.create("http://example.com/a/b"), setCookie("wide=1; Path=/"));
        cookies.store(URI.create("http://example.com/a/b"), setCookie("narrow=2; Path=/a/b"));
        Assertions.assertEquals("narrow=2; wide=1", cookieHeader(cookies, "http://example.com/a/b/c"));
    }

    @Test
    public void secureCookieIsSentOnlyOverHttps() {
        final CookieSupport cookies = new CookieSupport();
        cookies.store(URI.create("https://example.com/"), setCookie("token=1; Path=/; Secure"));
        Assertions.assertEquals("token=1", cookieHeader(cookies, "https://example.com/"));
        Assertions.assertNull(cookieHeader(cookies, "http://example.com/"));
    }

    @Test
    public void cookieIsNotSentToAnotherHost() {
        final CookieSupport cookies = new CookieSupport();
        cookies.store(URI.create("http://example.com/"), setCookie("session=abc; Path=/"));
        Assertions.assertNull(cookieHeader(cookies, "http://example.org/"));
    }

    @Test
    public void hostOnlyCookieIsNotSentToAHostEndingWithItsName() {
        final CookieSupport cookies = new CookieSupport();
        cookies.store(URI.create("http://example.com/"), setCookie("session=abc; Path=/"));
        Assertions.assertNull(cookieHeader(cookies, "http://evilexample.com/"));
    }

    @Test
    public void version1HostOnlyCookieIsNotSentToAHostEndingWithItsName() {
        final CookieSupport cookies = new CookieSupport();
        cookies.store(URI.create("http://example.com/"), setCookie("session=abc; Version=1; Path=/"));
        Assertions.assertNull(cookieHeader(cookies, "http://evilexample.com/"));
    }

    @Test
    public void hostOnlyCookieIsNotSentToASubdomain() {
        final CookieSupport cookies = new CookieSupport();
        cookies.store(URI.create("http://example.com/"), setCookie("session=abc; Path=/"));
        Assertions.assertNull(cookieHeader(cookies, "http://a.example.com/"));
    }

    @Test
    public void domainCookieIsSentToSubdomainsOnADotBoundary() {
        final CookieSupport cookies = new CookieSupport();
        cookies.store(URI.create("http://example.com/"), setCookie("session=abc; Domain=example.com; Path=/"));
        Assertions.assertEquals("session=abc", cookieHeader(cookies, "http://example.com/"));
        Assertions.assertEquals("session=abc", cookieHeader(cookies, "http://a.b.example.com/"));
        Assertions.assertNull(cookieHeader(cookies, "http://evilexample.com/"));
    }

    @Test
    public void version1DomainCookieIsSentToSubdomainsOnADotBoundary() {
        final CookieSupport cookies = new CookieSupport();
        cookies.store(URI.create("http://example.com/"),
                setCookie("session=abc; Version=1; Domain=.example.com; Path=/"));
        Assertions.assertEquals("session=abc", cookieHeader(cookies, "http://a.b.example.com/"));
        Assertions.assertNull(cookieHeader(cookies, "http://evilexample.com/"));
    }

    @Test
    public void subdomainCanSetACookieForItsParentDomain() {
        final CookieSupport cookies = new CookieSupport();
        cookies.store(URI.create("http://www.example.com/"), setCookie("session=abc; Domain=example.com; Path=/"));
        Assertions.assertEquals("session=abc", cookieHeader(cookies, "http://example.com/"));
    }

    @Test
    public void ipAddressCannotSetACookieForAnotherDomain() {
        final CookieSupport cookies = new CookieSupport();
        cookies.store(URI.create("http://127.0.0.1/"), setCookie("session=planted; Domain=0.0.1; Path=/"));
        Assertions.assertNull(cookieHeader(cookies, "http://127.0.0.1/"));
    }

    @Test
    public void expiredCookiesAreNotKept() {
        final CookieSupport cookies = new CookieSupport();
        final HttpResponse response = new DefaultHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK);
        for (int i = 0; i < 100; i++) {
            response.headers().add(HttpHeaderNames.SET_COOKIE, "c" + i + "=x; Max-Age=0; Path=/");
        }
        cookies.store(URI.create("http://example.com/"), response);
        Assertions.assertEquals(0, cookies.size());

        cookies.store(URI.create("http://example.com/"), setCookie("session=abc; Path=/"));
        Assertions.assertEquals(1, cookies.size());
        // Expiring the cookie removes it
        cookies.store(URI.create("http://example.com/"), setCookie("session=abc; Max-Age=0; Path=/"));
        Assertions.assertEquals(0, cookies.size());
        Assertions.assertNull(cookieHeader(cookies, "http://example.com/"));
    }

    @Test
    public void cookieForAPublicSuffixIsRejected() {
        final CookieSupport cookies = new CookieSupport();
        cookies.store(URI.create("http://evil.co.uk/"), setCookie("session=planted; Domain=co.uk; Path=/"));
        Assertions.assertNull(cookieHeader(cookies, "http://victim.co.uk/"));
        Assertions.assertNull(cookieHeader(cookies, "http://evil.co.uk/"));
    }

    @Test
    public void cookieForAPrivatePublicSuffixIsRejected() {
        final CookieSupport cookies = new CookieSupport();
        cookies.store(URI.create("http://evil.github.io/"), setCookie("session=planted; Domain=github.io; Path=/"));
        Assertions.assertNull(cookieHeader(cookies, "http://victim.github.io/"));
    }

    @Test
    public void cookieForAPublicSuffixThatIsTheHostIsHostOnly() {
        final CookieSupport cookies = new CookieSupport();
        cookies.store(URI.create("http://github.io/"), setCookie("session=abc; Domain=github.io; Path=/"));
        Assertions.assertEquals("session=abc", cookieHeader(cookies, "http://github.io/"));
        Assertions.assertNull(cookieHeader(cookies, "http://user.github.io/"));
    }

    @Test
    public void cookieForARegistrableDomainUnderASuffixIsAccepted() {
        final CookieSupport cookies = new CookieSupport();
        cookies.store(URI.create("http://www.example.co.uk/"),
                setCookie("session=abc; Domain=example.co.uk; Path=/"));
        Assertions.assertEquals("session=abc", cookieHeader(cookies, "http://a.example.co.uk/"));
        Assertions.assertNull(cookieHeader(cookies, "http://other.co.uk/"));
    }

    @Test
    public void cookieForAWildcardPublicSuffixIsRejected() {
        // *.ck in the list
        final CookieSupport cookies = new CookieSupport();
        cookies.store(URI.create("http://evil.foo.ck/"), setCookie("session=planted; Domain=foo.ck; Path=/"));
        Assertions.assertNull(cookieHeader(cookies, "http://victim.foo.ck/"));
    }

    @Test
    public void cookieForAnExceptionToAWildcardIsAccepted() {
        // !www.ck in the list
        final CookieSupport cookies = new CookieSupport();
        cookies.store(URI.create("http://a.www.ck/"), setCookie("session=abc; Domain=www.ck; Path=/"));
        Assertions.assertEquals("session=abc", cookieHeader(cookies, "http://b.www.ck/"));
    }

    @Test
    public void cookieForAPublicSuffixListedInUnicodeIsRejected() {
        // 公司.cn in the list, xn--55qx5d.cn in punycode
        final CookieSupport cookies = new CookieSupport();
        cookies.store(URI.create("http://evil.xn--55qx5d.cn/"),
                setCookie("session=planted; Domain=xn--55qx5d.cn; Path=/"));
        Assertions.assertNull(cookieHeader(cookies, "http://victim.xn--55qx5d.cn/"));
    }

    @Test
    public void cookieForAnUnlistedTopLevelDomainIsRejected() {
        // Not in the list, so the default rule makes the single label a public suffix
        final CookieSupport cookies = new CookieSupport();
        cookies.store(URI.create("http://evil.internal/"), setCookie("session=planted; Domain=internal; Path=/"));
        Assertions.assertNull(cookieHeader(cookies, "http://victim.internal/"));
    }

    @Test
    public void publicSuffixCheckCanBeTurnedOff() {
        final CookieSupport cookies = new CookieSupport(false);
        cookies.store(URI.create("http://evil.co.uk/"), setCookie("session=planted; Domain=co.uk; Path=/"));
        Assertions.assertEquals("session=planted", cookieHeader(cookies, "http://victim.co.uk/"));
    }

    @Test
    public void oversizedSetCookieIsIgnored() {
        final CookieSupport cookies = new CookieSupport();
        cookies.store(URI.create("http://example.com/"), setCookie("big=" + "x".repeat(4096) + "; Path=/"));
        Assertions.assertNull(cookieHeader(cookies, "http://example.com/"));
    }

    @Test
    public void oldestCookieOfADomainIsRemovedPastFifty() {
        final CookieSupport cookies = new CookieSupport();
        cookies.store(URI.create("http://example.com/"), setCookies(0, 51));
        final List<String> sent = sentNames(cookies, "http://example.com/");
        Assertions.assertEquals(50, sent.size());
        Assertions.assertFalse(sent.contains("c0"), () -> "The oldest cookie must be removed: " + sent);
        Assertions.assertTrue(sent.contains("c50"));
    }

    @Test
    public void replacedCookieKeepsItsAge() {
        final CookieSupport cookies = new CookieSupport();
        cookies.store(URI.create("http://example.com/"), setCookies(0, 50));
        // Replacing c0 does not make it the newest, so it is still the first one removed
        cookies.store(URI.create("http://example.com/"), setCookie("c0=replaced; Path=/"));
        cookies.store(URI.create("http://example.com/"), setCookies(50, 51));
        final List<String> sent = sentNames(cookies, "http://example.com/");
        Assertions.assertFalse(sent.contains("c0"), () -> "The oldest cookie must be removed: " + sent);
        Assertions.assertTrue(sent.contains("c1"));
    }

    @Test
    public void oldestCookiesAreRemovedPastThreeThousand() {
        final CookieSupport cookies = new CookieSupport();
        for (int host = 0; host <= 60; host++) {
            cookies.store(URI.create("http://h" + host + ".example.com/"), setCookies(0, 50));
        }
        Assertions.assertEquals(3000, cookies.size());
        Assertions.assertNull(cookieHeader(cookies, "http://h0.example.com/"));
        Assertions.assertEquals(50, sentNames(cookies, "http://h1.example.com/").size());
        Assertions.assertEquals(50, sentNames(cookies, "http://h60.example.com/").size());
    }

    @Test
    public void cookieNamesAreCaseSensitive() {
        final CookieSupport cookies = new CookieSupport();
        cookies.store(URI.create("http://example.com/"), setCookie("session=lower; Path=/"));
        cookies.store(URI.create("http://example.com/"), setCookie("Session=upper; Path=/"));
        Assertions.assertEquals("session=lower; Session=upper", cookieHeader(cookies, "http://example.com/"));
    }

    @Test
    public void secureFollowedByASpaceIsNotMissed() {
        final CookieSupport cookies = new CookieSupport();
        cookies.store(URI.create("https://example.com/"), setCookie("token=1; Secure ; Path=/"));
        Assertions.assertNull(cookieHeader(cookies, "http://example.com/"));
        Assertions.assertEquals("token=1", cookieHeader(cookies, "https://example.com/"));
    }

    @Test
    public void quotedDomainIsAccepted() {
        final CookieSupport cookies = new CookieSupport();
        cookies.store(URI.create("http://www.example.com/"),
                setCookie("session=abc;Version=1;Domain=\"example.com\";Path=/"));
        Assertions.assertEquals("session=abc", cookieHeader(cookies, "http://example.com/"));
    }

    @Test
    public void quotedValueIsSentAsReceived() {
        final CookieSupport cookies = new CookieSupport();
        cookies.store(URI.create("http://example.com/"), setCookie("session=\"a b\"; Path=/"));
        Assertions.assertEquals("session=\"a b\"", cookieHeader(cookies, "http://example.com/"));
    }

    @Test
    public void pastExpiresRemovesTheCookie() {
        final CookieSupport cookies = new CookieSupport();
        cookies.store(URI.create("http://example.com/"), setCookie("session=abc; Path=/"));
        cookies.store(URI.create("http://example.com/"),
                setCookie("session=; Path=/; Expires=Thu, 01 Jan 1970 00:00:00 GMT"));
        Assertions.assertNull(cookieHeader(cookies, "http://example.com/"));
    }

    @Test
    public void maxAgeHasPrecedenceOverExpires() {
        final CookieSupport cookies = new CookieSupport();
        cookies.store(URI.create("http://example.com/"),
                setCookie("session=abc; Path=/; Max-Age=3600; Expires=Thu, 01 Jan 1970 00:00:00 GMT"));
        Assertions.assertEquals("session=abc", cookieHeader(cookies, "http://example.com/"));
    }

    @Test
    public void invalidExpiresIsIgnored() {
        final CookieSupport cookies = new CookieSupport();
        cookies.store(URI.create("http://example.com/"), setCookie("session=abc; Path=/; Expires=never"));
        Assertions.assertEquals("session=abc", cookieHeader(cookies, "http://example.com/"));
    }

    @Test
    public void cookieForADomainTheHostIsNotInIsRejected() {
        final CookieSupport cookies = new CookieSupport();
        cookies.store(URI.create("http://evilexample.com/"), setCookie("session=planted; Domain=example.com; Path=/"));
        Assertions.assertNull(cookieHeader(cookies, "http://example.com/"));
    }

    @Test
    public void callerCookieComesFirst() {
        final CookieSupport cookies = new CookieSupport();
        cookies.store(URI.create("http://example.com/"), setCookie("session=abc; Path=/"));
        final RequestEncoder.EncodedRequest request = new RequestEncoder.EncodedRequest(HttpMethod.GET, "/",
                new DefaultHttpHeaders().add(HttpHeaderNames.COOKIE, "a=1").add(HttpHeaderNames.COOKIE, "b=2"), null);
        Assertions.assertEquals("a=1; b=2; session=abc", cookies.addTo(URI.create("http://example.com/"), request)
                .headers().get(HttpHeaderNames.COOKIE));
    }

    @Test
    public void requestWithoutMatchingCookiesIsUnchanged() {
        final RequestEncoder.EncodedRequest request = new RequestEncoder.EncodedRequest(HttpMethod.GET, "/",
                new DefaultHttpHeaders(), null);
        Assertions.assertSame(request, new CookieSupport().addTo(URI.create("http://example.com/"), request));
    }

    private static String cookieHeader(final CookieSupport cookies, final String uri) {
        final RequestEncoder.EncodedRequest request = new RequestEncoder.EncodedRequest(HttpMethod.GET, "/",
                new DefaultHttpHeaders(), null);
        return cookies.addTo(URI.create(uri), request).headers().get(HttpHeaderNames.COOKIE);
    }

    // The cookie names sent to the URI, or an empty list
    private static List<String> sentNames(final CookieSupport cookies, final String uri) {
        final String header = cookieHeader(cookies, uri);
        if (header == null) {
            return List.of();
        }
        return Arrays.stream(header.split("; "))
                .map(cookie -> cookie.substring(0, cookie.indexOf('=')))
                .collect(Collectors.toList());
    }

    // Cookies c<from> to c<to - 1>, set in that order, at the root path
    private static HttpResponse setCookies(final int from, final int to) {
        final HttpResponse response = new DefaultHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK);
        for (int i = from; i < to; i++) {
            response.headers().add(HttpHeaderNames.SET_COOKIE, "c" + i + "=x; Path=/");
        }
        return response;
    }

    private static HttpResponse setCookie(final String value) {
        final HttpResponse response = new DefaultHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK);
        response.headers().add(HttpHeaderNames.SET_COOKIE, value);
        return response;
    }
}
