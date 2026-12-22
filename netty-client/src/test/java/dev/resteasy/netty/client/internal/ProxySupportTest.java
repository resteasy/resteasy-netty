/*
 * Copyright The RESTEasy Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.resteasy.netty.client.internal;

import java.lang.reflect.Proxy;
import java.net.URI;

import org.jboss.resteasy.client.jaxrs.api.ClientBuilderConfiguration;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

/**
 * Tests how the proxy is read from the client configuration.
 *
 * @author <a href="mailto:jperkins@ibm.com">James R. Perkins</a>
 */
public class ProxySupportTest {

    @Test
    public void portMinusOneUsesTheSchemeDefault() {
        Assertions.assertEquals(URI.create("http://proxy.example:80"), ProxySupport.proxy(proxy("proxy.example", -1,
                null)));
        Assertions.assertEquals(URI.create("http://proxy.example:80"), ProxySupport.proxy(proxy("proxy.example", -1,
                "http")));
        Assertions.assertEquals(URI.create("https://proxy.example:443"), ProxySupport.proxy(proxy("proxy.example", -1,
                "HTTPS")));
        Assertions.assertEquals(URI.create("http://proxy.example:3128"), ProxySupport.proxy(proxy("proxy.example",
                3128, null)));
    }

    @Test
    public void noHostMeansNoProxy() {
        Assertions.assertNull(ProxySupport.proxy(proxy(null, 3128, null)));
    }

    @Test
    public void socksIsNotSupported() {
        Assertions.assertThrows(IllegalArgumentException.class,
                () -> ProxySupport.proxy(proxy("proxy.example", 1080, "socks")));
    }

    @Test
    public void ipv6ProxyHostHasNoBrackets() {
        final URI proxy = ProxySupport.proxy(proxy("::1", 3128, null));
        Assertions.assertEquals("::1", ProxySupport.host(proxy));
        Assertions.assertEquals("[::1]:8443", ProxySupport.authority(new Route("https", "::1", 8443, null, null, null)));
    }

    @Test
    public void routeDoesNotShowTheProxyAuthorization() {
        final Route route = new Route("https", "target.example", 443, URI.create("http://proxy.example:3128"),
                "Basic c2VjcmV0OnNlY3JldA==", null);
        Assertions.assertFalse(route.toString().contains("c2VjcmV0"), route::toString);
        Assertions.assertNotEquals(route, route.withProxy(route.proxy(), "Basic b3RoZXI6b3RoZXI="));
    }

    // Answers only the proxy methods, which are all ProxySupport reads
    private static ClientBuilderConfiguration proxy(final String host, final int port, final String scheme) {
        return (ClientBuilderConfiguration) Proxy.newProxyInstance(ProxySupportTest.class.getClassLoader(),
                new Class<?>[] { ClientBuilderConfiguration.class }, (instance, method, args) -> switch (method
                        .getName()) {
                    case "defaultProxyHostname" -> host;
                    case "defaultProxyPort" -> port;
                    case "defaultProxyScheme" -> scheme;
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }
}
