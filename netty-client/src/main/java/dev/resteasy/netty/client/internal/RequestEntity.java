/*
 * Copyright The RESTEasy Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.resteasy.netty.client.internal;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.atomic.AtomicBoolean;

import org.jboss.resteasy.client.jaxrs.internal.ClientInvocation;
import org.jboss.resteasy.spi.EntityOutputStream;
import org.jboss.resteasy.spi.config.Options;

import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.handler.codec.http.DefaultLastHttpContent;
import io.netty.handler.codec.http.HttpChunkedInput;
import io.netty.handler.stream.ChunkedNioFile;

import dev.resteasy.netty.client.i18n.Messages;

/**
 * A request entity written once by the entity writers and buffered: in memory up to the RESTEasy entity memory
 * threshold, then in a temp file.
 * <p>
 * The buffer can be sent more than once, and {@link #share()} gives another request its own handle to the same
 * buffer. A temp file is read in slices while it is sent, so it is never loaded into memory whole. The temp file is
 * deleted once every handle is closed and every send that is reading it has finished. Instances are safe to share
 * between threads.
 * </p>
 *
 * @author <a href="mailto:jperkins@ibm.com">James R. Perkins</a>
 */
final class RequestEntity implements AutoCloseable {
    private static final String FILE_PREFIX = "resteasy-netty-client-entity-";
    private static final int SLICE_SIZE = 8192;

    private final Content content;
    private final AtomicBoolean closed = new AtomicBoolean();

    private RequestEntity(final Content content) {
        this.content = content;
    }

    /**
     * Closes this handle. The temp file, if there is one, is deleted once no other handle is open and no send is
     * reading it. Calling this more than once has no further effect.
     */
    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            content.release();
        }
    }

    /**
     * Writes the invocation's entity into a new buffer, on the calling thread.
     *
     * @param invocation the invocation whose entity to write
     *
     * @return the buffered entity
     *
     * @throws IOException if writing the entity fails. A temp file created for the entity is deleted.
     */
    static RequestEntity write(final ClientInvocation invocation) throws IOException {
        final Buffer buffer = new Buffer();
        try {
            invocation.getDelegatingOutputStream().setDelegate(buffer);
            invocation.writeRequestBody(invocation.getEntityStream());
            return new RequestEntity(buffer.export());
        } catch (IOException | RuntimeException | Error e) {
            buffer.discard();
            throw e;
        }
    }

    /**
     * Returns a new handle to the same buffer. The buffer is kept until both handles are closed.
     *
     * @return the new handle, which the caller closes
     *
     * @throws IOException if this handle is closed, or the buffer was already deleted
     */
    RequestEntity share() throws IOException {
        if (closed.get() || !content.retain()) {
            throw Messages.MESSAGES.requestEntityDeleted();
        }
        return new RequestEntity(content);
    }

    /**
     * Returns the number of bytes in the entity.
     *
     * @return the entity length
     */
    long length() {
        return content.length;
    }

    /**
     * Writes the entity to the channel as the request body, ending with the last content. A temp file is read in
     * slices, and the next slice is written only while the channel is writable, so the channel must have a
     * {@link io.netty.handler.stream.ChunkedWriteHandler}.
     *
     * @param channel the channel to write to
     *
     * @return the future of the last write, which fails if this handle or the buffer was already closed
     */
    ChannelFuture writeTo(final Channel channel) {
        if (closed.get()) {
            return channel.newFailedFuture(Messages.MESSAGES.requestEntityDeleted());
        }
        return content.writeTo(channel);
    }

    private static void delete(final Path file) {
        if (file == null) {
            return;
        }
        try {
            Files.deleteIfExists(file);
        } catch (IOException ignore) {
            // The file is in the temp directory, so the operating system cleans it up eventually
        }
    }

    /**
     * The buffered bytes, shared by every handle. The temp file is deleted once no handle is open and no send is
     * reading it.
     */
    private static final class Content {
        private final byte[] memory;
        private final Path file;
        private final long length;
        // Guarded by this
        private int handles = 1;
        private int openReaders;

        private Content(final byte[] memory, final Path file, final long length) {
            this.memory = memory;
            this.file = file;
            this.length = length;
        }

        private synchronized boolean retain() {
            if (handles == 0) {
                return false;
            }
            handles++;
            return true;
        }

        private void release() {
            final boolean delete;
            synchronized (this) {
                handles--;
                delete = handles == 0 && openReaders == 0;
            }
            if (delete) {
                delete(file);
            }
        }

        private ChannelFuture writeTo(final Channel channel) {
            if (file == null) {
                return channel.writeAndFlush(new DefaultLastHttpContent(Unpooled.wrappedBuffer(memory)));
            }
            synchronized (this) {
                if (handles == 0) {
                    return channel.newFailedFuture(Messages.MESSAGES.requestEntityDeleted());
                }
                openReaders++;
            }
            final FileInput input;
            try {
                input = new FileInput(this, FileChannel.open(file, StandardOpenOption.READ));
            } catch (IOException e) {
                readerClosed();
                return channel.newFailedFuture(e);
            }
            final ChannelFuture future = channel.writeAndFlush(new HttpChunkedInput(input));
            // The chunked write handler closes the input when it finishes or fails. A write that never reached the
            // handler, for example on a channel that was already closed, leaves the input open.
            future.addListener((ChannelFutureListener) f -> {
                if (!f.isSuccess()) {
                    input.close();
                }
            });
            return future;
        }

        private void readerClosed() {
            final boolean delete;
            synchronized (this) {
                openReaders--;
                delete = handles == 0 && openReaders == 0;
            }
            if (delete) {
                delete(file);
            }
        }
    }

    private static final class Buffer extends EntityOutputStream {

        private Buffer() {
            super(Options.ENTITY_MEMORY_THRESHOLD.getValue(), () -> FILE_PREFIX);
        }

        private Content export() throws IOException {
            close();
            checkExported(() -> new IllegalStateException("The request entity was already exported"));
            contentLock.lock();
            try {
                final Path file = getFile();
                if (file != null) {
                    return new Content(null, file, Files.size(file));
                }
                final byte[] memory = getAndClearMemory();
                return new Content(memory, null, memory.length);
            } finally {
                contentLock.unlock();
            }
        }

        private void discard() {
            try {
                close();
            } catch (IOException ignore) {
                // The file is deleted next
            }
            contentLock.lock();
            try {
                delete(getFile());
            } finally {
                contentLock.unlock();
            }
        }
    }

    private static final class FileInput extends ChunkedNioFile {
        private final Content content;
        private final AtomicBoolean inputClosed = new AtomicBoolean();

        private FileInput(final Content content, final FileChannel channel) throws IOException {
            super(channel, SLICE_SIZE);
            this.content = content;
        }

        @Override
        public void close() throws Exception {
            if (inputClosed.compareAndSet(false, true)) {
                try {
                    super.close();
                } finally {
                    content.readerClosed();
                }
            }
        }
    }
}
