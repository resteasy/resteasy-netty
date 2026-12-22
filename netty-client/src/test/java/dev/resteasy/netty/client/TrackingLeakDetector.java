/*
 * Copyright The RESTEasy Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.resteasy.netty.client;

import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;

import io.netty.util.ResourceLeakDetector;

/**
 * Records each leak a {@link ResourceLeakDetector} reports, so tests can fail on it.
 * <p>
 * Netty creates its leak detectors when the buffer classes are initialized. Install this class with the
 * {@code io.netty.customResourceLeakDetector} system property, not at runtime.
 * </p>
 *
 * @param <T> the type of the tracked resource
 * @author <a href="mailto:jperkins@ibm.com">James R. Perkins</a>
 */
public class TrackingLeakDetector<T> extends ResourceLeakDetector<T> {
    private static final Queue<String> LEAKS = new ConcurrentLinkedQueue<>();

    public TrackingLeakDetector(final Class<?> resourceType, final int samplingInterval) {
        super(resourceType, samplingInterval);
    }

    @SuppressWarnings("deprecation")
    public TrackingLeakDetector(final Class<?> resourceType, final int samplingInterval, final long maxActive) {
        super(resourceType, samplingInterval, maxActive);
    }

    @Override
    protected void reportTracedLeak(final String resourceType, final String records) {
        LEAKS.add(resourceType + " leaked:" + records);
        super.reportTracedLeak(resourceType, records);
    }

    @Override
    protected void reportUntracedLeak(final String resourceType) {
        LEAKS.add(resourceType + " leaked (no records)");
        super.reportUntracedLeak(resourceType);
    }

    /**
     * Returns the leaks reported since the last call and clears them.
     *
     * @return the reported leaks, empty if there were none
     */
    static List<String> drain() {
        final List<String> result = new ArrayList<>();
        String leak;
        while ((leak = LEAKS.poll()) != null) {
            result.add(leak);
        }
        return result;
    }
}
