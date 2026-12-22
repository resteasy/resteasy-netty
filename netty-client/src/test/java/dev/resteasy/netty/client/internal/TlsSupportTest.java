/*
 * Copyright The RESTEasy Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.resteasy.netty.client.internal;

import java.util.List;

import javax.net.ssl.SNIHostName;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

/**
 * Tests the SNI host names sent when none are configured.
 *
 * @author <a href="mailto:jperkins@ibm.com">James R. Perkins</a>
 */
public class TlsSupportTest {

    @Test
    public void trailingDotIsRemoved() {
        Assertions.assertEquals(List.of(new SNIHostName("a.example")), TlsSupport.serverNames("a.example."));
    }

    @Test
    public void noNameIsSentToAnIpv6Address() {
        Assertions.assertEquals(List.of(), TlsSupport.serverNames("::1"));
    }
}
