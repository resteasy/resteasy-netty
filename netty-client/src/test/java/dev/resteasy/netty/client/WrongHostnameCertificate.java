/*
 * Copyright The RESTEasy Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.resteasy.netty.client;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.security.GeneralSecurityException;
import java.security.KeyStore;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

/**
 * Loads the test certificate issued for {@code wrong.example}, so the standard {@code HTTPS} host name verification
 * fails for {@code localhost} and {@code 127.0.0.1}.
 *
 * @author <a href="mailto:jperkins@ibm.com">James R. Perkins</a>
 */
final class WrongHostnameCertificate {
    private static final char[] PASSWORD = "changeit".toCharArray();

    private WrongHostnameCertificate() {
    }

    /**
     * Returns the key store holding the certificate and its private key.
     *
     * @return the key store, which also works as a trust store for the certificate
     */
    static KeyStore keyStore() {
        try (InputStream in = WrongHostnameCertificate.class.getResourceAsStream("/wrong-hostname.p12")) {
            // KeyStore.load() creates an empty key store for a null stream
            if (in == null) {
                throw new IllegalStateException("Could not find wrong-hostname.p12");
            }
            final KeyStore result = KeyStore.getInstance("PKCS12");
            result.load(in, PASSWORD);
            return result;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Returns a server SSL context that presents the certificate.
     *
     * @return the server SSL context
     */
    static SSLContext serverContext() {
        try {
            final KeyManagerFactory keyManagers = KeyManagerFactory
                    .getInstance(KeyManagerFactory.getDefaultAlgorithm());
            keyManagers.init(keyStore(), PASSWORD);
            final SSLContext context = SSLContext.getInstance("TLS");
            context.init(keyManagers.getKeyManagers(), null, null);
            return context;
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Returns a client SSL context that trusts the certificate.
     *
     * @return the client SSL context
     */
    static SSLContext trustingContext() {
        try {
            final TrustManagerFactory trustManagers = TrustManagerFactory
                    .getInstance(TrustManagerFactory.getDefaultAlgorithm());
            trustManagers.init(keyStore());
            final SSLContext context = SSLContext.getInstance("TLS");
            context.init(null, trustManagers.getTrustManagers(), null);
            return context;
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
