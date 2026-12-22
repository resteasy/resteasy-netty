/*
 * Copyright The RESTEasy Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.resteasy.netty.client;

import org.jboss.resteasy.client.jaxrs.api.ClientBuilderConfiguration;
import org.jboss.resteasy.client.jaxrs.engine.ClientHttpEngineFactory;
import org.jboss.resteasy.client.jaxrs.engines.AsyncClientHttpEngine;

import dev.resteasy.netty.client.internal.EngineSettings;

/**
 * Creates a {@link NettyClientHttpEngine} for each RESTEasy client.
 * <p>
 * The factory is registered as a service and has no {@code @Priority}, so a factory with a priority takes precedence
 * over it.
 * </p>
 *
 * @author <a href="mailto:jperkins@ibm.com">James R. Perkins</a>
 */
public class NettyClientHttpEngineFactory implements ClientHttpEngineFactory {

    @Override
    public AsyncClientHttpEngine asyncHttpClientEngine(final ClientBuilderConfiguration configuration) {
        return new NettyClientHttpEngine(configuration, EngineSettings.of(configuration.configuration()));
    }
}
