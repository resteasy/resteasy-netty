/*
 * Copyright The RESTEasy Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.resteasy.netty.client.internal;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import jakarta.ws.rs.client.ClientBuilder;
import jakarta.ws.rs.core.Configuration;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import io.netty.channel.DefaultEventLoopGroup;
import io.netty.channel.EventLoopGroup;

import dev.resteasy.netty.client.NettyClientProperties;

/**
 * Tests resolving {@link EngineSettings} from client properties.
 *
 * @author <a href="mailto:jperkins@ibm.com">James R. Perkins</a>
 */
public class EngineSettingsTest {

    @Test
    public void defaults() {
        final List<String> invalid = new ArrayList<>();
        final EngineSettings settings = EngineSettings.of(configuration(Map.of()), recordTo(invalid));
        Assertions.assertEquals(4096, settings.maxInitialLineLength());
        Assertions.assertEquals(393216, settings.maxHeaderSize());
        Assertions.assertEquals(65536, settings.readHighWaterMark());
        Assertions.assertEquals(100, settings.http2MaxConcurrentStreams());
        Assertions.assertEquals(65535, settings.http2StreamWindowSize());
        Assertions.assertEquals(16 * 1024 * 1024, settings.http2ConnectionWindowSize());
        Assertions.assertFalse(settings.http1Only());
        Assertions.assertEquals(5, settings.maxRedirects());
        Assertions.assertEquals(Duration.ofSeconds(1), settings.expectContinueTimeout());
        Assertions.assertEquals(1, settings.eventLoopThreads());
        Assertions.assertNull(settings.eventLoopGroup());
        Assertions.assertTrue(settings.rejectPublicSuffixCookies());
        Assertions.assertEquals(List.of(), invalid);
    }

    @Test
    public void numberValues() {
        final List<String> invalid = new ArrayList<>();
        final EngineSettings settings = EngineSettings.of(configuration(Map.of(
                NettyClientProperties.MAX_HEADER_SIZE, 1024,
                NettyClientProperties.MAX_REDIRECTS, 0L,
                NettyClientProperties.HTTP2_STREAM_WINDOW_SIZE, (short) 1000,
                NettyClientProperties.EXPECT_CONTINUE_TIMEOUT, 250)), recordTo(invalid));
        Assertions.assertEquals(1024, settings.maxHeaderSize());
        Assertions.assertEquals(0, settings.maxRedirects());
        Assertions.assertEquals(1000, settings.http2StreamWindowSize());
        Assertions.assertEquals(Duration.ofMillis(250), settings.expectContinueTimeout());
        Assertions.assertEquals(List.of(), invalid);
    }

    @Test
    public void stringValues() {
        final List<String> invalid = new ArrayList<>();
        final EngineSettings settings = EngineSettings.of(configuration(Map.of(
                NettyClientProperties.MAX_INITIAL_LINE_LENGTH, " 8192 ",
                NettyClientProperties.EVENT_LOOP_THREADS, "2",
                NettyClientProperties.HTTP1_ONLY, "TRUE",
                NettyClientProperties.REJECT_PUBLIC_SUFFIX_COOKIES, "false",
                NettyClientProperties.EXPECT_CONTINUE_TIMEOUT, "500")), recordTo(invalid));
        Assertions.assertEquals(8192, settings.maxInitialLineLength());
        Assertions.assertEquals(2, settings.eventLoopThreads());
        Assertions.assertTrue(settings.http1Only());
        Assertions.assertFalse(settings.rejectPublicSuffixCookies());
        Assertions.assertEquals(Duration.ofMillis(500), settings.expectContinueTimeout());
        Assertions.assertEquals(List.of(), invalid);
    }

    @Test
    public void durationValues() {
        final List<String> invalid = new ArrayList<>();
        Assertions.assertEquals(Duration.ofSeconds(2), EngineSettings.of(configuration(Map.of(
                NettyClientProperties.EXPECT_CONTINUE_TIMEOUT, Duration.ofSeconds(2))), recordTo(invalid))
                .expectContinueTimeout());
        Assertions.assertEquals(Duration.ofMillis(1500), EngineSettings.of(configuration(Map.of(
                NettyClientProperties.EXPECT_CONTINUE_TIMEOUT, "PT1.5S")), recordTo(invalid))
                .expectContinueTimeout());
        // A wait too long to schedule is shortened to the longest one in milliseconds
        Assertions.assertEquals(Long.MAX_VALUE, EngineSettings.of(configuration(Map.of(
                NettyClientProperties.EXPECT_CONTINUE_TIMEOUT, Duration.ofSeconds(Long.MAX_VALUE))), recordTo(invalid))
                .expectContinueTimeout().toMillis());
        Assertions.assertEquals(List.of(), invalid);
    }

    @Test
    public void eventLoopGroupValue() {
        final EventLoopGroup group = new DefaultEventLoopGroup(1);
        try {
            final List<String> invalid = new ArrayList<>();
            Assertions.assertSame(group, EngineSettings.of(configuration(Map.of(
                    NettyClientProperties.EVENT_LOOP_GROUP, group)), recordTo(invalid)).eventLoopGroup());
            Assertions.assertEquals(List.of(), invalid);
        } finally {
            group.shutdownGracefully(0, 0, TimeUnit.SECONDS);
        }
    }

    @Test
    public void invalidValuesUseTheDefault() {
        final List<String> invalid = new ArrayList<>();
        final EngineSettings settings = EngineSettings.of(configuration(Map.of(
                NettyClientProperties.MAX_HEADER_SIZE, "big",
                NettyClientProperties.MAX_INITIAL_LINE_LENGTH, 0,
                NettyClientProperties.READ_HIGH_WATER_MARK, 1.5,
                NettyClientProperties.EVENT_LOOP_THREADS, 1L + Integer.MAX_VALUE,
                NettyClientProperties.MAX_REDIRECTS, -1,
                NettyClientProperties.HTTP1_ONLY, "yes",
                NettyClientProperties.EXPECT_CONTINUE_TIMEOUT, Duration.ofSeconds(-1),
                NettyClientProperties.EVENT_LOOP_GROUP, "group")), recordTo(invalid));
        Assertions.assertEquals(393216, settings.maxHeaderSize());
        Assertions.assertEquals(4096, settings.maxInitialLineLength());
        Assertions.assertEquals(65536, settings.readHighWaterMark());
        Assertions.assertEquals(1, settings.eventLoopThreads());
        Assertions.assertEquals(5, settings.maxRedirects());
        Assertions.assertFalse(settings.http1Only());
        Assertions.assertEquals(Duration.ofSeconds(1), settings.expectContinueTimeout());
        Assertions.assertNull(settings.eventLoopGroup());
        Assertions.assertEquals(List.of(
                NettyClientProperties.MAX_INITIAL_LINE_LENGTH + "=0",
                NettyClientProperties.MAX_HEADER_SIZE + "=big",
                NettyClientProperties.READ_HIGH_WATER_MARK + "=1.5",
                NettyClientProperties.HTTP1_ONLY + "=yes",
                NettyClientProperties.MAX_REDIRECTS + "=-1",
                NettyClientProperties.EXPECT_CONTINUE_TIMEOUT + "=PT-1S",
                NettyClientProperties.EVENT_LOOP_THREADS + "=2147483648",
                NettyClientProperties.EVENT_LOOP_GROUP + "=group"), invalid);
    }

    @Test
    public void invalidValueIsLoggedAsWarning() {
        // The tests log through java.util.logging, so a handler on the message logger's category sees the record
        final Logger logger = Logger.getLogger("dev.resteasy.netty.client");
        final List<LogRecord> records = new CopyOnWriteArrayList<>();
        final Handler handler = new Handler() {
            @Override
            public void publish(final LogRecord record) {
                records.add(record);
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        logger.addHandler(handler);
        try {
            final EngineSettings settings = EngineSettings.of(configuration(Map.of(
                    NettyClientProperties.MAX_HEADER_SIZE, "big")));
            Assertions.assertEquals(393216, settings.maxHeaderSize());
        } finally {
            logger.removeHandler(handler);
        }
        Assertions.assertEquals(1, records.size(), () -> "Expected one log record, got " + records.size());
        final LogRecord record = records.get(0);
        Assertions.assertEquals(Level.WARNING.intValue(), record.getLevel().intValue());
        final String message = record.getParameters() == null ? record.getMessage()
                : String.format(record.getMessage(), record.getParameters());
        Assertions.assertTrue(message.startsWith("RESTEASY-NETTY001000:"), message);
        Assertions.assertTrue(message.contains("\"big\""), message);
        Assertions.assertTrue(message.contains(NettyClientProperties.MAX_HEADER_SIZE), message);
        Assertions.assertTrue(message.contains("393216"), message);
    }

    @Test
    public void connectionWindowBelowTheProtocolDefaultIsInvalid() {
        final List<String> invalid = new ArrayList<>();
        Assertions.assertEquals((16 * 1024 * 1024), EngineSettings.of(configuration(Map.of(
                NettyClientProperties.HTTP2_CONNECTION_WINDOW_SIZE, 1000)), recordTo(invalid))
                .http2ConnectionWindowSize());
        Assertions.assertEquals(List.of(NettyClientProperties.HTTP2_CONNECTION_WINDOW_SIZE + "=1000"), invalid);
        Assertions.assertEquals(1 << 20, EngineSettings.of(configuration(Map.of(
                NettyClientProperties.HTTP2_CONNECTION_WINDOW_SIZE, 1 << 20)), recordTo(invalid))
                .http2ConnectionWindowSize());
        Assertions.assertEquals(1, invalid.size());
    }

    private static Configuration configuration(final Map<String, Object> properties) {
        final ClientBuilder builder = ClientBuilder.newBuilder();
        properties.forEach(builder::property);
        return builder.getConfiguration();
    }

    private static EngineSettings.InvalidValueListener recordTo(final List<String> invalid) {
        return (name, value, defaultValue) -> invalid.add(name + "=" + value);
    }
}
