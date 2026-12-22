/*
 * Copyright The RESTEasy Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.resteasy.netty.client;

import java.net.URL;
import java.net.URLClassLoader;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;

import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.SSLContext;

import jakarta.annotation.Priority;
import jakarta.ws.rs.client.Client;
import jakarta.ws.rs.client.ClientBuilder;
import jakarta.ws.rs.client.Invocation;
import jakarta.ws.rs.client.InvocationCallback;
import jakarta.ws.rs.core.Response;

import org.jboss.resteasy.client.jaxrs.ResteasyClient;
import org.jboss.resteasy.client.jaxrs.ResteasyClientBuilder;
import org.jboss.resteasy.client.jaxrs.api.ClientBuilderConfiguration;
import org.jboss.resteasy.client.jaxrs.engine.ClientHttpEngineFactory;
import org.jboss.resteasy.client.jaxrs.engines.AsyncClientHttpEngine;
import org.jboss.resteasy.client.jaxrs.internal.ClientInvocation;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Tests how RESTEasy selects the client engine when this module is on the class path.
 *
 * @author <a href="mailto:jperkins@ibm.com">James R. Perkins</a>
 */
@ExtendWith(LeakDetectionExtension.class)
public class DiscoveryTest {

    @Test
    public void defaultEngine() {
        try (Client client = ClientBuilder.newClient()) {
            Assertions.assertInstanceOf(NettyClientHttpEngine.class, ((ResteasyClient) client).httpEngine());
        }
    }

    @Test
    public void explicitEngine() {
        final StubEngine engine = new StubEngine();
        try (ResteasyClient client = ((ResteasyClientBuilder) ClientBuilder.newBuilder()).httpEngine(engine).build()) {
            Assertions.assertSame(engine, client.httpEngine());
        }
    }

    @Test
    public void priorityFactoryWins() throws Exception {
        final Thread thread = Thread.currentThread();
        final ClassLoader previous = thread.getContextClassLoader();
        final URL services = DiscoveryTest.class.getResource("/priority-factory/");
        Assertions.assertNotNull(services, "Missing test resource directory priority-factory");
        try (URLClassLoader loader = new URLClassLoader(new URL[] { services }, previous)) {
            thread.setContextClassLoader(loader);
            try (Client client = ClientBuilder.newClient()) {
                Assertions.assertInstanceOf(StubEngine.class, ((ResteasyClient) client).httpEngine());
            }
        } finally {
            thread.setContextClassLoader(previous);
        }
    }

    /**
     * A factory registered only in the {@code priority-factory} test resource directory.
     */
    @Priority(1)
    public static class PriorityFactory implements ClientHttpEngineFactory {

        @Override
        public AsyncClientHttpEngine asyncHttpClientEngine(final ClientBuilderConfiguration configuration) {
            return new StubEngine();
        }
    }

    private static class StubEngine implements AsyncClientHttpEngine {

        @Override
        public <T> Future<T> submit(final ClientInvocation request, final boolean buffered,
                final InvocationCallback<T> callback, final ResultExtractor<T> extractor) {
            throw new UnsupportedOperationException();
        }

        @Override
        public <T> CompletableFuture<T> submit(final ClientInvocation request, final boolean buffered,
                final ResultExtractor<T> extractor, final ExecutorService executorService) {
            throw new UnsupportedOperationException();
        }

        @Override
        public SSLContext getSslContext() {
            return null;
        }

        @Override
        public HostnameVerifier getHostnameVerifier() {
            return null;
        }

        @Override
        public Response invoke(final Invocation request) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void close() {
        }
    }
}
