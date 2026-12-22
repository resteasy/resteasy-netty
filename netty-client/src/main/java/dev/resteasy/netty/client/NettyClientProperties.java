/*
 * Copyright The RESTEasy Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.resteasy.netty.client;

/**
 * Names of the client properties that configure settings specific to the Netty client engine.
 * <p>
 * Set a property on the client builder, for example
 * {@code ClientBuilder.newBuilder().property(NettyClientProperties.MAX_HEADER_SIZE, 16384)}. The engine reads the
 * properties when the client is built, so a property set on the built client has no effect. A numeric value can be a
 * {@link Number} or a {@link String}. A duration can also be a {@link java.time.Duration}, and a number or string
 * without units is in milliseconds. An invalid value is logged as a warning and the default applies.
 * </p>
 *
 * @author <a href="mailto:jperkins@ibm.com">James R. Perkins</a>
 */
public final class NettyClientProperties {

    /**
     * The longest response status line in bytes. A longer status line fails the request. The default is 4096.
     */
    public static final String MAX_INITIAL_LINE_LENGTH = "dev.resteasy.netty.client.max-initial-line-length";

    /**
     * The largest response header block in bytes. A larger header block fails the request. The default is 393216.
     */
    public static final String MAX_HEADER_SIZE = "dev.resteasy.netty.client.max-header-size";

    /**
     * The number of unread response body bytes above which the engine stops reading from the connection until the
     * caller reads. The default is 65536.
     */
    public static final String READ_HIGH_WATER_MARK = "dev.resteasy.netty.client.read-high-water-mark";

    /**
     * The most concurrent streams on one HTTP/2 connection. The default is 100.
     */
    public static final String HTTP2_MAX_CONCURRENT_STREAMS = "dev.resteasy.netty.client.http2.max-concurrent-streams";

    /**
     * The initial HTTP/2 flow-control window of each stream, in bytes. The default is the protocol default, 65535.
     */
    public static final String HTTP2_STREAM_WINDOW_SIZE = "dev.resteasy.netty.client.http2.stream-window-size";

    /**
     * The initial HTTP/2 flow-control window of each connection, in bytes, at least the protocol default of 65535.
     * The default is 16 MiB. Keep it well above {@link #HTTP2_STREAM_WINDOW_SIZE}: data received for a stream whose
     * body is not read counts against this window, and once the window is full no stream on the connection receives
     * data.
     */
    public static final String HTTP2_CONNECTION_WINDOW_SIZE = "dev.resteasy.netty.client.http2.connection-window-size";

    /**
     * Whether the client uses only HTTP/1.1, so TLS offers only {@code http/1.1} during ALPN. The value is a
     * {@link Boolean} or the string {@code true} or {@code false}. The default is {@code false}.
     */
    public static final String HTTP1_ONLY = "dev.resteasy.netty.client.http1-only";

    /**
     * The most redirects followed for one request. Going past it fails the request. The default is 5.
     */
    public static final String MAX_REDIRECTS = "dev.resteasy.netty.client.max-redirects";

    /**
     * Whether a cookie whose {@code Domain} attribute is a public suffix, such as {@code co.uk} or {@code github.io},
     * is rejected, as RFC 6265 section 5.3 recommends. Such a cookie set by the suffix's own host is kept for that host
     * only. The suffixes come from a copy of the <a href="https://publicsuffix.org/">Public Suffix List</a> in the
     * engine. The value is a {@link Boolean} or the string {@code true} or {@code false}. The default is
     * {@code true}.
     */
    public static final String REJECT_PUBLIC_SUFFIX_COOKIES = "dev.resteasy.netty.client.cookie.reject-public-suffixes";

    /**
     * How long a request with {@code Expect: 100-continue} waits for {@code 100 Continue} before it sends the entity
     * anyway. The default is 1 second.
     */
    public static final String EXPECT_CONTINUE_TIMEOUT = "dev.resteasy.netty.client.expect-continue-timeout";

    /**
     * The number of threads in the event loop group the engine creates. Ignored when {@link #EVENT_LOOP_GROUP} is
     * set. The default is 1.
     */
    public static final String EVENT_LOOP_THREADS = "dev.resteasy.netty.client.event-loop-threads";

    /**
     * An {@link io.netty.channel.EventLoopGroup} for the engine to use instead of creating its own. The group must
     * support NIO channels, as a {@link io.netty.channel.MultiThreadIoEventLoopGroup} with a
     * {@link io.netty.channel.nio.NioIoHandler} does. The engine does not shut down a
     * group set here. By default the engine creates its own group.
     */
    public static final String EVENT_LOOP_GROUP = "dev.resteasy.netty.client.event-loop-group";

    private NettyClientProperties() {
    }
}
