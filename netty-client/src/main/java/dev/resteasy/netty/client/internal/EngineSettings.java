/*
 * Copyright The RESTEasy Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.resteasy.netty.client.internal;

import java.time.Duration;
import java.time.format.DateTimeParseException;
import java.util.Locale;

import jakarta.ws.rs.core.Configuration;

import io.netty.channel.EventLoopGroup;

import dev.resteasy.netty.client.NettyClientProperties;
import dev.resteasy.netty.client.i18n.LogMessages;

/**
 * The engine settings resolved from the {@link NettyClientProperties} of a client's configuration.
 *
 * @param maxInitialLineLength      the longest response status line in bytes
 * @param maxHeaderSize             the largest response header block in bytes
 * @param readHighWaterMark         the unread response bytes above which reading from the connection pauses
 * @param http2MaxConcurrentStreams the most concurrent streams on one HTTP/2 connection
 * @param http2StreamWindowSize     the initial HTTP/2 stream flow-control window in bytes
 * @param http2ConnectionWindowSize the initial HTTP/2 connection flow-control window in bytes
 * @param http1Only                 {@code true} if the client uses only HTTP/1.1
 * @param maxRedirects              the most redirects followed for one request
 * @param expectContinueTimeout     the wait for {@code 100 Continue} before the entity is sent anyway
 * @param eventLoopThreads          the number of threads in an engine-owned event loop group
 * @param eventLoopGroup            the caller-owned event loop group, or {@code null} for an engine-owned group
 * @param rejectPublicSuffixCookies {@code true} if a cookie for a public suffix is rejected
 * @author <a href="mailto:jperkins@ibm.com">James R. Perkins</a>
 */
public record EngineSettings(int maxInitialLineLength, int maxHeaderSize, int readHighWaterMark,
        int http2MaxConcurrentStreams, int http2StreamWindowSize, int http2ConnectionWindowSize, boolean http1Only,
        int maxRedirects, Duration expectContinueTimeout, int eventLoopThreads, EventLoopGroup eventLoopGroup,
        boolean rejectPublicSuffixCookies) {

    static final int DEFAULT_MAX_INITIAL_LINE_LENGTH = 4096;
    static final int DEFAULT_MAX_HEADER_SIZE = 393216;
    static final int DEFAULT_READ_HIGH_WATER_MARK = 64 * 1024;
    static final int DEFAULT_HTTP2_MAX_CONCURRENT_STREAMS = 100;
    static final int DEFAULT_HTTP2_WINDOW_SIZE = 65535;
    static final int DEFAULT_HTTP2_CONNECTION_WINDOW_SIZE = 16 * 1024 * 1024;
    static final boolean DEFAULT_HTTP1_ONLY = false;
    static final int DEFAULT_MAX_REDIRECTS = 5;
    static final Duration DEFAULT_EXPECT_CONTINUE_TIMEOUT = Duration.ofSeconds(1);
    static final int DEFAULT_EVENT_LOOP_THREADS = 1;
    static final boolean DEFAULT_REJECT_PUBLIC_SUFFIX_COOKIES = true;
    // The longest wait that can be scheduled in milliseconds
    private static final Duration MAX_DURATION = Duration.ofMillis(Long.MAX_VALUE);

    /**
     * Resolves the settings from a client's configuration. An invalid value is logged as a warning and the default
     * applies.
     *
     * @param configuration the client's configuration
     * @return the resolved settings
     */
    public static EngineSettings of(final Configuration configuration) {
        return of(configuration,
                (name, value, defaultValue) -> LogMessages.LOGGER.invalidPropertyValue(value, name, defaultValue));
    }

    /**
     * Resolves the settings from a client's configuration, reporting each invalid value to a listener.
     *
     * @param configuration the client's configuration
     * @param invalid       receives each property whose value is invalid, before its default applies
     * @return the resolved settings
     */
    static EngineSettings of(final Configuration configuration, final InvalidValueListener invalid) {
        final Reader reader = new Reader(configuration, invalid);
        return new EngineSettings(
                reader.positiveInt(NettyClientProperties.MAX_INITIAL_LINE_LENGTH, DEFAULT_MAX_INITIAL_LINE_LENGTH),
                reader.positiveInt(NettyClientProperties.MAX_HEADER_SIZE, DEFAULT_MAX_HEADER_SIZE),
                reader.positiveInt(NettyClientProperties.READ_HIGH_WATER_MARK, DEFAULT_READ_HIGH_WATER_MARK),
                reader.positiveInt(NettyClientProperties.HTTP2_MAX_CONCURRENT_STREAMS,
                        DEFAULT_HTTP2_MAX_CONCURRENT_STREAMS),
                reader.positiveInt(NettyClientProperties.HTTP2_STREAM_WINDOW_SIZE, DEFAULT_HTTP2_WINDOW_SIZE),
                // The connection window cannot start below the protocol default
                reader.intAtLeast(NettyClientProperties.HTTP2_CONNECTION_WINDOW_SIZE,
                        DEFAULT_HTTP2_CONNECTION_WINDOW_SIZE, DEFAULT_HTTP2_WINDOW_SIZE),
                reader.bool(NettyClientProperties.HTTP1_ONLY, DEFAULT_HTTP1_ONLY),
                reader.nonNegativeInt(NettyClientProperties.MAX_REDIRECTS, DEFAULT_MAX_REDIRECTS),
                reader.duration(NettyClientProperties.EXPECT_CONTINUE_TIMEOUT, DEFAULT_EXPECT_CONTINUE_TIMEOUT),
                reader.positiveInt(NettyClientProperties.EVENT_LOOP_THREADS, DEFAULT_EVENT_LOOP_THREADS),
                reader.eventLoopGroup(NettyClientProperties.EVENT_LOOP_GROUP),
                reader.bool(NettyClientProperties.REJECT_PUBLIC_SUFFIX_COOKIES,
                        DEFAULT_REJECT_PUBLIC_SUFFIX_COOKIES));
    }

    /**
     * Receives a property whose value is invalid.
     */
    @FunctionalInterface
    interface InvalidValueListener {

        /**
         * Called for a property whose value is invalid.
         *
         * @param name         the property name
         * @param value        the invalid value
         * @param defaultValue the default that applies instead
         */
        void invalid(String name, Object value, Object defaultValue);
    }

    private record Reader(Configuration configuration, InvalidValueListener invalid) {

        int positiveInt(final String name, final int defaultValue) {
            return intValue(name, defaultValue, 1);
        }

        int nonNegativeInt(final String name, final int defaultValue) {
            return intValue(name, defaultValue, 0);
        }

        int intAtLeast(final String name, final int defaultValue, final int min) {
            return intValue(name, defaultValue, min);
        }

        boolean bool(final String name, final boolean defaultValue) {
            final Object value = configuration.getProperty(name);
            if (value == null) {
                return defaultValue;
            }
            if (value instanceof Boolean b) {
                return b;
            }
            if (value instanceof String s) {
                final String trimmed = s.trim().toLowerCase(Locale.ROOT);
                if (trimmed.equals("true") || trimmed.equals("false")) {
                    return Boolean.parseBoolean(trimmed);
                }
            }
            invalid.invalid(name, value, defaultValue);
            return defaultValue;
        }

        Duration duration(final String name, final Duration defaultValue) {
            final Object value = configuration.getProperty(name);
            if (value == null) {
                return defaultValue;
            }
            final Duration duration = toDuration(value);
            if (duration == null || duration.isNegative()) {
                invalid.invalid(name, value, defaultValue);
                return defaultValue;
            }
            // Longer waits cannot be scheduled, and Duration.toMillis() fails above this
            return duration.compareTo(MAX_DURATION) > 0 ? MAX_DURATION : duration;
        }

        EventLoopGroup eventLoopGroup(final String name) {
            final Object value = configuration.getProperty(name);
            if (value == null || value instanceof EventLoopGroup) {
                return (EventLoopGroup) value;
            }
            invalid.invalid(name, value, "an engine-owned event loop group");
            return null;
        }

        private int intValue(final String name, final int defaultValue, final int min) {
            final Object value = configuration.getProperty(name);
            if (value == null) {
                return defaultValue;
            }
            final Long number = toLong(value);
            if (number == null || number < min || number > Integer.MAX_VALUE) {
                invalid.invalid(name, value, defaultValue);
                return defaultValue;
            }
            return number.intValue();
        }

        private static Duration toDuration(final Object value) {
            if (value instanceof Duration d) {
                return d;
            }
            if (value instanceof String s && s.trim().regionMatches(true, 0, "P", 0, 1)) {
                try {
                    return Duration.parse(s.trim());
                } catch (DateTimeParseException e) {
                    return null;
                }
            }
            final Long millis = toLong(value);
            return millis == null ? null : Duration.ofMillis(millis);
        }

        private static Long toLong(final Object value) {
            if (value instanceof Number n) {
                final long l = n.longValue();
                // Rejects fractions and values out of the range of a long
                return n.doubleValue() == l ? l : null;
            }
            if (value instanceof String s) {
                try {
                    return Long.parseLong(s.trim());
                } catch (NumberFormatException e) {
                    return null;
                }
            }
            return null;
        }
    }
}
