/*
 * Copyright The RESTEasy Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.resteasy.netty.client;

import java.net.Socket;
import java.security.GeneralSecurityException;
import java.security.Principal;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import javax.net.ssl.ExtendedSSLSession;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SNIServerName;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509ExtendedKeyManager;
import javax.net.ssl.X509ExtendedTrustManager;
import javax.net.ssl.X509KeyManager;

import jakarta.ws.rs.client.Client;
import jakarta.ws.rs.client.ClientBuilder;

import org.jboss.resteasy.client.jaxrs.ResteasyClientBuilder;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import dev.resteasy.junit.extension.annotations.SelfSignedCert;
import dev.resteasy.junit.extension.annotations.SslCert;
import dev.resteasy.junit.extension.api.SelfSignedCertificate;

/**
 * Tests the SNI host names the server receives. The client trusts any certificate, because the JDK checks the
 * certificate against the SNI host name, and the configured names are not in the test certificate.
 *
 * @author <a href="mailto:jperkins@ibm.com">James R. Perkins</a>
 */
@SelfSignedCert
@ExtendWith(LeakDetectionExtension.class)
public class SniTest {
    private static final String OK = "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: 2\r\n\r\nok";

    @SslCert
    private SelfSignedCertificate certificate;

    @Test
    public void configuredNameIsSentToAnAddress() throws Exception {
        Assertions.assertEquals(List.of(new SNIHostName("a.example")), requested("127.0.0.1", "a.example"));
    }

    @Test
    public void configuredNameReplacesTheHostName() throws Exception {
        Assertions.assertEquals(List.of(new SNIHostName("a.example")), requested("localhost", "a.example"));
    }

    @Test
    public void hostNameIsSent() throws Exception {
        Assertions.assertEquals(List.of(new SNIHostName("localhost")), requested("localhost"));
    }

    @Test
    public void noNameIsSentToAnAddress() throws Exception {
        Assertions.assertEquals(List.of(), requested("127.0.0.1"));
    }

    // Sends a request to the host and returns the SNI host names the server received
    private List<SNIServerName> requested(final String host, final String... sniHostNames) throws Exception {
        final RecordingKeyManager keyManager = new RecordingKeyManager(certificate);
        final SSLContext serverContext = SSLContext.getInstance("TLS");
        serverContext.init(new X509KeyManager[] { keyManager }, null, null);
        final SSLContext clientContext = SSLContext.getInstance("TLS");
        clientContext.init(null, new TrustManager[] { new TrustAllManager() }, null);
        try (RawHttpServer server = new RawHttpServer(serverContext, requestLine -> OK);
                Client client = EngineTestSupport.newClient(((ResteasyClientBuilder) ClientBuilder.newBuilder())
                        .sniHostNames(sniHostNames)
                        .sslContext(clientContext))) {
            final String uri = server.uri("/").replace("127.0.0.1", host);
            Assertions.assertEquals("ok", client.target(uri).request().get(String.class));
            EngineTestSupport.assertNoActiveExchanges(client);
        }
        Assertions.assertNotNull(keyManager.requested.get(), "The server did not choose a certificate");
        return keyManager.requested.get();
    }

    /**
     * Records the SNI host names of the handshake in which the server chooses its certificate.
     */
    private static final class RecordingKeyManager extends X509ExtendedKeyManager {
        private final AtomicReference<List<SNIServerName>> requested = new AtomicReference<>();
        private final X509KeyManager delegate;

        private RecordingKeyManager(final SelfSignedCertificate certificate) throws GeneralSecurityException {
            final KeyManagerFactory factory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            factory.init(certificate.serverKeyStore(), certificate.keyStorePassword().toCharArray());
            this.delegate = (X509KeyManager) factory.getKeyManagers()[0];
        }

        @Override
        public String chooseServerAlias(final String keyType, final Principal[] issuers, final Socket socket) {
            final ExtendedSSLSession session = (ExtendedSSLSession) ((SSLSocket) socket).getHandshakeSession();
            requested.set(session.getRequestedServerNames());
            return delegate.chooseServerAlias(keyType, issuers, socket);
        }

        @Override
        public String[] getClientAliases(final String keyType, final Principal[] issuers) {
            return delegate.getClientAliases(keyType, issuers);
        }

        @Override
        public String chooseClientAlias(final String[] keyType, final Principal[] issuers, final Socket socket) {
            return delegate.chooseClientAlias(keyType, issuers, socket);
        }

        @Override
        public String[] getServerAliases(final String keyType, final Principal[] issuers) {
            return delegate.getServerAliases(keyType, issuers);
        }

        @Override
        public X509Certificate[] getCertificateChain(final String alias) {
            return delegate.getCertificateChain(alias);
        }

        @Override
        public PrivateKey getPrivateKey(final String alias) {
            return delegate.getPrivateKey(alias);
        }
    }

    /**
     * Trusts any server, and does not check the certificate against the host or SNI name.
     */
    private static final class TrustAllManager extends X509ExtendedTrustManager {
        @Override
        public void checkClientTrusted(final X509Certificate[] chain, final String authType, final Socket socket) {
        }

        @Override
        public void checkServerTrusted(final X509Certificate[] chain, final String authType, final Socket socket) {
        }

        @Override
        public void checkClientTrusted(final X509Certificate[] chain, final String authType, final SSLEngine engine) {
        }

        @Override
        public void checkServerTrusted(final X509Certificate[] chain, final String authType, final SSLEngine engine) {
        }

        @Override
        public void checkClientTrusted(final X509Certificate[] chain, final String authType) {
        }

        @Override
        public void checkServerTrusted(final X509Certificate[] chain, final String authType) {
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return new X509Certificate[0];
        }
    }
}
