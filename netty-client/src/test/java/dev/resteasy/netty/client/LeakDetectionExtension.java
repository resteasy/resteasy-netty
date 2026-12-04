/*
 * Copyright The RESTEasy Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.resteasy.netty.client;

import java.util.List;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.extension.AfterAllCallback;
import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.BeforeAllCallback;
import org.junit.jupiter.api.extension.ExtensionContext;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.buffer.UnpooledByteBufAllocator;
import io.netty.util.ResourceLeakDetector;

/**
 * Runs each test with Netty's leak detection at {@link ResourceLeakDetector.Level#PARANOID} and fails the test when a
 * leak is reported.
 * <p>
 * Netty reports a leak only after the leaked object is garbage collected, which can be after the test that leaked it
 * has finished. A leak reported before the first test of a class fails the class, and a leak reported after the last
 * test fails the class as well.
 * </p>
 * <p>
 * Requires {@link TrackingLeakDetector} to be installed with the {@code io.netty.customResourceLeakDetector} system
 * property.
 * </p>
 * <p>
 * When the {@code io.netty.leakDetection.level} system property is {@code disabled}, as the build sets it with
 * {@code -Dleak.detection.level=disabled}, the extension does not change the level and does not check for leaks.
 * </p>
 *
 * @author <a href="mailto:jperkins@ibm.com">James R. Perkins</a>
 */
public class LeakDetectionExtension implements BeforeAllCallback, AfterEachCallback, AfterAllCallback {
    private static final ExtensionContext.Namespace NAMESPACE = ExtensionContext.Namespace
            .create(LeakDetectionExtension.class);
    private static final String PREVIOUS_LEVEL = "previousLevel";

    @Override
    public void beforeAll(final ExtensionContext context) {
        if (disabled()) {
            return;
        }
        context.getStore(NAMESPACE).put(PREVIOUS_LEVEL, ResourceLeakDetector.getLevel());
        ResourceLeakDetector.setLevel(ResourceLeakDetector.Level.PARANOID);
        assertNoLeaks("before the tests in this class ran, so an earlier test class leaked them");
    }

    @Override
    public void afterEach(final ExtensionContext context) {
        if (disabled()) {
            return;
        }
        assertNoLeaks("after this test");
    }

    @Override
    public void afterAll(final ExtensionContext context) {
        if (disabled()) {
            return;
        }
        try {
            assertNoLeaks("after all tests in this class, so one of them leaked them");
        } finally {
            final ResourceLeakDetector.Level previous = context.getStore(NAMESPACE)
                    .remove(PREVIOUS_LEVEL, ResourceLeakDetector.Level.class);
            if (previous != null) {
                ResourceLeakDetector.setLevel(previous);
            }
        }
    }

    // The level stays DISABLED only when it started that way, because beforeAll otherwise raises it to PARANOID
    private static boolean disabled() {
        return ResourceLeakDetector.getLevel() == ResourceLeakDetector.Level.DISABLED;
    }

    private static void assertNoLeaks(final String when) {
        final List<String> leaks = collectLeaks();
        if (!leaks.isEmpty()) {
            Assertions.fail(String.format("%d Netty resource leak(s) reported %s:%n%s", leaks.size(), when,
                    String.join(System.lineSeparator(), leaks)));
        }
    }

    /**
     * Collects garbage, then allocates tracked buffers, and returns the leaks Netty reported.
     * <p>
     * Netty reports a leak only when it tracks a later allocation after the leaked object was collected.
     * </p>
     */
    private static List<String> collectLeaks() {
        for (int i = 0; i < 5; i++) {
            System.gc();
            allocateAndRelease();
            try {
                Thread.sleep(20L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        allocateAndRelease();
        return TrackingLeakDetector.drain();
    }

    private static void allocateAndRelease() {
        ByteBuf buffer = PooledByteBufAllocator.DEFAULT.buffer(1);
        buffer.release();
        buffer = UnpooledByteBufAllocator.DEFAULT.buffer(1);
        buffer.release();
    }
}
