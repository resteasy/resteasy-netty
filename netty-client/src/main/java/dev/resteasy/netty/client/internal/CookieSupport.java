/*
 * Copyright The RESTEasy Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.resteasy.netty.client.internal;

import java.net.URI;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;

import io.netty.handler.codec.DateFormatter;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.util.NetUtil;

/**
 * An in-memory cookie store that follows RFC 6265. Cookies are sent in the form {@code name=value}, whatever the
 * version of the {@code Set-Cookie} header that set them.
 * <p>
 * The store keeps at most 50 cookies per domain and 3000 in total, the minimums of RFC 6265 section 6.1. Past either
 * limit the oldest cookies are removed, after any expired ones. A {@code Set-Cookie} header longer than 4096
 * characters is ignored.
 * </p>
 * <p>
 * Instances are safe to share between threads.
 * </p>
 *
 * @author <a href="mailto:jperkins@ibm.com">James R. Perkins</a>
 */
public final class CookieSupport {
    // The minimums RFC 6265 section 6.1 asks a user agent to support, used here as the limits
    private static final int MAX_COOKIE_SIZE = 4096;
    private static final int MAX_COOKIES_PER_DOMAIN = 50;
    private static final int MAX_COOKIES = 3000;
    // The most specific path first, as RFC 6265 asks
    private static final Comparator<CookieKey> LONGEST_PATH_FIRST = Comparator
            .comparingInt((CookieKey key) -> key.path().length()).reversed();

    // Null when cookies for a public suffix are not rejected
    private final PublicSuffixes publicSuffixes;
    // The oldest cookie first. A replaced cookie keeps its place, as RFC 6265 section 5.3 keeps its creation time.
    private final Map<CookieKey, StoredCookie> cookies = new LinkedHashMap<>();

    /**
     * Creates a cookie store that rejects cookies for a public suffix.
     */
    public CookieSupport() {
        this(true);
    }

    /**
     * Creates a cookie store.
     *
     * @param rejectPublicSuffixes {@code true} to reject a cookie whose {@code Domain} attribute is a public suffix,
     *                             unless the suffix is the request host
     */
    public CookieSupport(final boolean rejectPublicSuffixes) {
        this.publicSuffixes = rejectPublicSuffixes ? PublicSuffixes.bundled() : null;
    }

    /**
     * Stores the cookies that a response sets. A {@code Set-Cookie} header whose {@code Domain} attribute the host of
     * the URI does not domain-match is ignored, as RFC 6265 section 5.3 requires. When public suffixes are rejected, a
     * {@code Domain} attribute that is a public suffix is ignored too, unless it is the host of the URI. Then the
     * cookie is kept for that host only.
     *
     * @param uri  the URI the request was sent to
     * @param head the response head, whose {@code Set-Cookie} headers are stored
     */
    public synchronized void store(final URI uri, final HttpResponse head) {
        final List<String> setCookies = head.headers().getAll(HttpHeaderNames.SET_COOKIE);
        if (setCookies.isEmpty()) {
            return;
        }
        final long now = System.currentTimeMillis();
        for (String setCookie : setCookies) {
            if (setCookie.length() <= MAX_COOKIE_SIZE) {
                store(uri, setCookie, now);
            }
        }
        removeExpired(now);
        evict();
    }

    /**
     * Returns the request with the stored cookies that match the URI added to its {@code Cookie} header. A stored
     * cookie matches if its domain matches the host, its path matches the path of the URI, it has not expired, and it
     * is not secure or the URI is {@code https}. A cookie set without a {@code Domain} attribute matches only the host
     * that set it. A cookie with a {@code Domain} attribute matches that host name and its subdomains, as RFC 6265
     * section 5.1.3 defines, and matches an IP address only when the domain is that address. A {@code Cookie} header
     * the request already has is kept, and the stored cookies follow it.
     *
     * @param uri     the URI the request is sent to
     * @param request the request
     *
     * @return the request with the cookies added, or {@code request} itself if no stored cookie matches. The returned
     *         request shares the entity of {@code request}, so only one of the two is closed.
     */
    public RequestEncoder.EncodedRequest addTo(final URI uri, final RequestEncoder.EncodedRequest request) {
        final String stored = matching(uri);
        if (stored.isEmpty()) {
            return request;
        }
        final HttpHeaders headers = request.headers().copy();
        // HTTP/1.1 sends one Cookie header, so the headers the request has are joined
        final List<String> existing = headers.getAll(HttpHeaderNames.COOKIE);
        headers.set(HttpHeaderNames.COOKIE, existing.isEmpty() ? stored : String.join("; ", existing) + "; " + stored);
        return new RequestEncoder.EncodedRequest(request.method(), request.target(), headers, request.entity());
    }

    // For tests: the number of cookies held
    synchronized int size() {
        return cookies.size();
    }

    // The value of a Cookie header with the stored cookies that match the URI, or an empty string
    private synchronized String matching(final URI uri) {
        removeExpired(System.currentTimeMillis());
        final String host = host(uri);
        final boolean https = "https".equalsIgnoreCase(uri.getScheme());
        final List<CookieKey> keys = new ArrayList<>();
        cookies.forEach((key, cookie) -> {
            if ((cookie.hostOnly() ? host.equals(key.domain()) : domainMatches(host, key.domain()))
                    && pathMatches(uri.getRawPath(), key.path())
                    && (https || !cookie.secure())) {
                keys.add(key);
            }
        });
        // The sort is stable, so the oldest of the cookies with equally long paths stays first
        keys.sort(LONGEST_PATH_FIRST);
        return keys.stream()
                .map(key -> key.name() + '=' + cookies.get(key).value())
                .collect(Collectors.joining("; "));
    }

    // Parses the header as RFC 6265 section 5.2 defines, and stores the cookie as section 5.3 does. Netty's
    // ClientCookieDecoder is not used, because it misses an attribute followed by a space. A missed Secure would send
    // the cookie over http.
    private void store(final URI uri, final String setCookie, final long now) {
        final String[] parts = setCookie.split(";");
        final int equals = parts.length == 0 ? -1 : parts[0].indexOf('=');
        final String name = equals == -1 ? "" : parts[0].substring(0, equals).strip();
        if (name.isEmpty()) {
            return;
        }
        final String host = host(uri);
        String domain = host;
        boolean hostOnly = true;
        String path = defaultPath(uri.getRawPath());
        boolean secure = false;
        long expires = Long.MAX_VALUE;
        // Max-Age has precedence over Expires, whatever their order
        Long maxAgeExpires = null;
        for (int i = 1; i < parts.length; i++) {
            final String[] attribute = parts[i].split("=", 2);
            final String value = attribute.length == 1 ? "" : attribute[1].strip();
            switch (attribute[0].strip().toLowerCase(Locale.ROOT)) {
                case "domain" -> {
                    final String attributeDomain = domain(value);
                    if (!attributeDomain.isEmpty()) {
                        domain = attributeDomain;
                        hostOnly = false;
                    }
                }
                case "path" -> {
                    final String attributePath = unquote(value);
                    path = attributePath.startsWith("/") ? attributePath : defaultPath(uri.getRawPath());
                }
                case "secure" -> secure = true;
                case "expires" -> {
                    final Date date = value.isEmpty() ? null : DateFormatter.parseHttpDate(unquote(value));
                    if (date != null) {
                        expires = date.getTime();
                    }
                }
                case "max-age" -> {
                    final String maxAge = unquote(value);
                    if (maxAge.matches("-?[0-9]+")) {
                        maxAgeExpires = expires(maxAge, now);
                    }
                }
                default -> {
                    // HttpOnly and SameSite are for browsers, and the attributes of RFC 2965 are ignored
                }
            }
        }
        if (!hostOnly) {
            if (!domainMatches(host, domain)) {
                return;
            }
            if (publicSuffixes != null && publicSuffixes.isPublicSuffix(domain)) {
                if (!domain.equals(host)) {
                    return;
                }
                hostOnly = true;
            }
        }
        // An expired cookie replaces the stored one too, which is how a server deletes a cookie
        cookies.put(new CookieKey(name, domain, path), new StoredCookie(parts[0].substring(equals + 1).strip(), hostOnly,
                secure, maxAgeExpires == null ? expires : maxAgeExpires));
    }

    private void removeExpired(final long now) {
        cookies.values().removeIf(cookie -> cookie.expires() <= now);
    }

    // Removes the oldest cookies of each domain over its limit, then the oldest cookies over the total limit
    private void evict() {
        final Map<String, Integer> perDomain = new HashMap<>();
        cookies.keySet().forEach(key -> perDomain.merge(key.domain(), 1, Integer::sum));
        final Iterator<CookieKey> oldest = cookies.keySet().iterator();
        while (oldest.hasNext()) {
            final String domain = oldest.next().domain();
            final int count = perDomain.get(domain);
            if (count > MAX_COOKIES_PER_DOMAIN) {
                oldest.remove();
                perDomain.put(domain, count - 1);
            }
        }
        final Iterator<CookieKey> oldestOverall = cookies.keySet().iterator();
        while (cookies.size() > MAX_COOKIES) {
            oldestOverall.next();
            oldestOverall.remove();
        }
    }

    // The time a cookie with the Max-Age expires. An age too large for the clock never expires.
    private static long expires(final String maxAge, final long now) {
        if (maxAge.startsWith("-")) {
            return Long.MIN_VALUE;
        }
        try {
            final long seconds = Long.parseLong(maxAge);
            return seconds == 0 ? Long.MIN_VALUE : Math.addExact(now, Math.multiplyExact(seconds, 1000L));
        } catch (NumberFormatException | ArithmeticException e) {
            return Long.MAX_VALUE;
        }
    }

    // The domain-match of RFC 6265 section 5.1.3. Both are in lower case, without a leading dot or brackets.
    private static boolean domainMatches(final String host, final String domain) {
        return host.equals(domain)
                || host.endsWith("." + domain) && !NetUtil.isValidIpV4Address(host) && !NetUtil.isValidIpV6Address(host);
    }

    // The path-match of RFC 6265 section 5.1.4
    private static boolean pathMatches(final String requestPath, final String cookiePath) {
        final String path = requestPath == null || requestPath.isEmpty() ? "/" : requestPath;
        if (path.equals(cookiePath)) {
            return true;
        }
        return path.startsWith(cookiePath)
                && (cookiePath.endsWith("/") || path.charAt(cookiePath.length()) == '/');
    }

    // The default-path of RFC 6265 section 5.1.4
    private static String defaultPath(final String uriPath) {
        if (uriPath == null || !uriPath.startsWith("/")) {
            return "/";
        }
        final int last = uriPath.lastIndexOf('/');
        return last == 0 ? "/" : uriPath.substring(0, last);
    }

    // The host of the URI in lower case, without the brackets of an IPv6 address
    private static String host(final URI uri) {
        final String host = uri.getHost().toLowerCase(Locale.ROOT);
        return host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
    }

    // A Domain attribute in lower case, without the leading dot RFC 6265 section 5.2.3 ignores
    private static String domain(final String value) {
        final String domain = unquote(value).toLowerCase(Locale.ROOT);
        return domain.startsWith(".") ? domain.substring(1) : domain;
    }

    // RFC 6265 has no quoted attributes, but servers that write Version=1 cookies, such as RESTEasy, can quote them
    private static String unquote(final String value) {
        return value.length() > 1 && value.startsWith("\"") && value.endsWith("\"")
                ? value.substring(1, value.length() - 1)
                : value;
    }

    // What identifies a cookie. A new cookie with the same key replaces the stored one.
    private record CookieKey(String name, String domain, String path) {
    }

    // A host-only cookie was set without a Domain attribute, and is sent only to the host that set it
    private record StoredCookie(String value, boolean hostOnly, boolean secure, long expires) {
    }
}
