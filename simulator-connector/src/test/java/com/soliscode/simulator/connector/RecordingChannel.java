/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.ByteChannel;
import java.util.concurrent.locks.ReentrantLock;

import org.jspecify.annotations.Nullable;

/**
 * A channel for a {@link FixpConnection} with no socket under it: each
 * write takes at most what its budget allows, and records whether the
 * connection's write lock was held. It allocates nothing on a write.
 */
final class RecordingChannel implements ByteChannel {

    private @Nullable ReentrantLock lock;
    private long budget = Long.MAX_VALUE;
    private long written;
    private int writes;
    private int writesWithoutLock;
    private boolean fails;
    private boolean open = true;
    private java.io.@Nullable ByteArrayOutputStream captured;
    private final java.util.ArrayDeque<byte[]> incoming = new java.util.ArrayDeque<>();
    private boolean readFails;
    private boolean endOfStream;

    void lock(final ReentrantLock lockArg) {
        this.lock = lockArg;
    }

    /** How many more bytes the channel takes; then each write takes none. */
    void budget(final long bytes) {
        this.budget = bytes;
    }

    /** Keeps every byte written, from now on; a capturing channel allocates as it writes. */
    void capture() {
        captured = new java.io.ByteArrayOutputStream();
    }

    synchronized byte[] captured() {
        final java.io.ByteArrayOutputStream bytes = captured;
        return bytes == null ? new byte[0] : bytes.toByteArray();
    }

    void fails(final boolean failsArg) {
        this.fails = failsArg;
    }

    long written() {
        return written;
    }

    int writes() {
        return writes;
    }

    int writesWithoutLock() {
        return writesWithoutLock;
    }

    @Override
    public int write(final ByteBuffer src) throws IOException {
        if (fails) {
            throw new IOException("broken pipe");
        }
        writes++;
        final ReentrantLock held = lock;
        if (held == null || !held.isHeldByCurrentThread()) {
            writesWithoutLock++;
        }
        final int taken = (int) Math.min(src.remaining(), budget);
        final java.io.ByteArrayOutputStream bytes = captured;
        if (bytes != null) {
            synchronized (this) {
                for (int i = 0; i < taken; i++) {
                    bytes.write(src.get(src.position() + i));
                }
            }
        }
        src.position(src.position() + taken);
        budget -= taken;
        written += taken;
        return taken;
    }

    /** Bytes the next read returns. */
    void incoming(final byte[] bytes) {
        incoming.add(bytes);
    }

    void readFails(final boolean failsArg) {
        this.readFails = failsArg;
    }

    void endOfStream(final boolean endArg) {
        this.endOfStream = endArg;
    }

    @Override
    public int read(final ByteBuffer dst) throws IOException {
        if (readFails) {
            throw new IOException("connection reset");
        }
        if (endOfStream) {
            return -1;
        }
        final byte[] next = incoming.poll();
        if (next == null) {
            return 0;
        }
        dst.put(next);
        return next.length;
    }

    @Override
    public boolean isOpen() {
        return open;
    }

    @Override
    public void close() {
        open = false;
    }
}
