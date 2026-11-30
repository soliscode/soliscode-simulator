/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.ByteChannel;
import java.nio.channels.SelectionKey;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;

import com.soliscode.simulator.connector.fixp.sbe.session.generated.TerminationCode;

/**
 * One TCP connection of a FIXP session (F-003 design, "FIXP 1.1 order
 * entry"): its channel, a direct read buffer, the encode buffer and the
 * pending-write buffer, the write lock, the encoders, the times last sent
 * and last heard, and the timers of its session's steps.
 *
 * <p><b>The write lock</b>, not fair, is held to encode and write one frame
 * and guards the encoders, the encode buffers, the pending buffer, the
 * session's next number out, and the time last sent. It is the last lock
 * taken: nothing is taken, sent elsewhere or enqueued while it is held.
 * Sends take room for the whole frame before anything is written, so
 * back-pressure is never reported after part of a frame is on the wire;
 * what the socket does not take goes to the pending buffer, which the I/O
 * thread flushes. Control frames may use a reserve that application frames
 * leave free.
 *
 * <p>The read side, the timers and the state's changes belong to the I/O
 * thread; a sending thread changes the state only to mark the connection
 * broken.
 */
final class FixpConnection {

    /** The encode buffer's size, more than any application message of the first schema. */
    static final int ENCODE_BUFFER_BYTES = 4_096;

    /** What an application frame leaves free in the pending buffer, for control frames. */
    static final int CONTROL_RESERVE_BYTES = 16 * 1_024;

    /** The smallest pending buffer: more than the largest frame and the reserve. */
    static final int MIN_SEND_BUFFER_BYTES = 64 * 1_024;

    /** The read buffer's size: the longest frame. */
    static final int READ_BUFFER_BYTES = FixpFraming.MAX_FRAME_LENGTH + FixpFraming.SOFH_LENGTH;

    private static final int CONTROL_BUFFER_BYTES = 1_024;

    // The I/O thread's timers and the step in progress.
    long lastHeardNanos;
    long logonDeadline;
    long recoveryDeadline;
    long finishDeadline;
    long closeDeadline;
    long requestMark;
    long negotiateTimestamp;
    long establishTimestamp;
    long pendingMsb;
    long pendingLsb;
    long ackedKeepaliveNanos;
    boolean loggedOn;
    boolean terminateSent;
    boolean abandonId;

    private final FixpSession session;
    private final int generation;
    private final ByteChannel channel;
    private final Runnable wakeup;
    private final ReentrantLock writeLock = new ReentrantLock();
    private final ByteBuffer encodeBytes = ByteBuffer.allocateDirect(ENCODE_BUFFER_BYTES);
    private final UnsafeBuffer encode = new UnsafeBuffer(encodeBytes);
    private final ByteBuffer controlBytes = ByteBuffer.allocateDirect(CONTROL_BUFFER_BYTES);
    private final UnsafeBuffer control = new UnsafeBuffer(controlBytes);
    private final ByteBuffer sequenceBytes = ByteBuffer.allocateDirect(FixpSessionCodec.SEQUENCE_FRAME_LENGTH);
    private final UnsafeBuffer sequence = new UnsafeBuffer(sequenceBytes);
    private final ByteBuffer pending;
    private final FixpSessionCodec sessionCodec = new FixpSessionCodec();
    private final FixpApplication.Codec codec;
    private final AtomicBoolean writeRequested = new AtomicBoolean();
    private final ByteBuffer readBytes = ByteBuffer.allocateDirect(READ_BUFFER_BYTES);
    private final UnsafeBuffer read = new UnsafeBuffer(readBytes);

    private volatile FixpState state = FixpState.CONNECTING;
    private volatile boolean broken;
    private volatile long lastSentNanos;
    private long flushedTotal;
    private long queuedTotal;
    private boolean sequenceRequired;
    private @Nullable SelectionKey key;

    FixpConnection(final FixpSession sessionArg, final int generationArg, final ByteChannel channelArg,
                   final FixpApplication.Codec codecArg, final int sendBufferBytes, final Runnable wakeupArg) {
        this.session = sessionArg;
        this.generation = generationArg;
        this.channel = channelArg;
        this.codec = codecArg;
        this.pending = ByteBuffer.allocateDirect(sendBufferBytes);
        this.wakeup = wakeupArg;
        final long now = System.nanoTime();
        this.lastSentNanos = now;
        this.lastHeardNanos = now;
    }

    FixpSession session() {
        return session;
    }

    int generation() {
        return generation;
    }

    ByteChannel channel() {
        return channel;
    }

    FixpState state() {
        return state;
    }

    void state(final FixpState next) {
        state = next;
    }

    boolean isBroken() {
        return broken;
    }

    long lastSentNanos() {
        return lastSentNanos;
    }

    @Nullable SelectionKey key() {
        return key;
    }

    void key(final SelectionKey keyArg) {
        this.key = keyArg;
    }

    /** Sets the interest the I/O thread has in the channel, if it is registered. */
    void interest(final int ops) {
        final SelectionKey selectionKey = key;
        if (selectionKey != null && selectionKey.isValid()) {
            selectionKey.interestOps(ops);
        }
    }

    ReentrantLock writeLock() {
        return writeLock;
    }

    // ---- Application sends: any thread -----------------------------------------

    /**
     * Encodes and writes one application message, under the write lock.
     *
     * @return true if it was taken, false if the session does not carry orders or the pending buffer has no
     *         room for it (back-pressure)
     * @throws UncheckedIOException if the write failed: the connection is then broken and closed
     */
    boolean sendApplication(final FixOutboundMessage message) {
        final IOException failure;
        writeLock.lock();
        try {
            if (!state.isLoggedOn() || broken) {
                return false;
            }
            final int frame = FixpFraming.SOFH_LENGTH + codec.encode(message, encode, FixpFraming.SOFH_LENGTH);
            FixpFraming.writeSofh(encode, 0, frame);
            final int sequenceLength = sequenceRequired ? FixpSessionCodec.SEQUENCE_FRAME_LENGTH : 0;
            if (free() < frame + sequenceLength + CONTROL_RESERVE_BYTES) {
                return false;
            }
            try {
                if (sequenceRequired) {
                    write(sequenceBytes, sessionCodec.sequence(sequence, session.nextOut()));
                    sequenceRequired = false;
                }
                write(encodeBytes, frame);
                session.takeNextOut();
                lastSentNanos = System.nanoTime();
                return true;
            } catch (final IOException e) {
                broken = true;
                failure = e;
            }
        } finally {
            writeLock.unlock();
        }
        session.onBroken(this);
        throw new UncheckedIOException("FIXP session " + session.name() + ": the write failed", failure);
    }

    // ---- Control frames: the I/O thread, or a logout -----------------------------

    /** {@code Negotiate}; false if it could not be written. */
    boolean sendNegotiate(final long msb, final long lsb, final long timestamp, final byte[] credentials) {
        writeLock.lock();
        try {
            return writeControl(sessionCodec.negotiate(control, msb, lsb, timestamp, credentials), false);
        } finally {
            writeLock.unlock();
        }
    }

    /** {@code Establish}, with the session's next number out; false if it could not be written. */
    boolean sendEstablish(final long msb, final long lsb, final long timestamp, final long keepaliveMillis,
                          final byte[] credentials) {
        writeLock.lock();
        try {
            return writeControl(sessionCodec.establish(control, msb, lsb, timestamp, keepaliveMillis,
                    session.nextOut(), credentials), false);
        } finally {
            writeLock.unlock();
        }
    }

    /** A keepalive {@code Sequence}, with the next number out; false if it could not be written. */
    boolean sendSequence() {
        writeLock.lock();
        try {
            final boolean sent = writeControl(sessionCodec.sequence(control, session.nextOut()), false);
            if (sent) {
                sequenceRequired = false;
            }
            return sent;
        } finally {
            writeLock.unlock();
        }
    }

    /** {@code RetransmitRequest}; the mark its last byte reaches when flushed, or -1 if not written. */
    long sendRetransmitRequest(final long msb, final long lsb, final long timestamp, final long from,
                               final long count) {
        writeLock.lock();
        try {
            final boolean sent = writeControl(
                    sessionCodec.retransmitRequest(control, msb, lsb, timestamp, from, count), true);
            return sent ? queuedTotal : -1L;
        } finally {
            writeLock.unlock();
        }
    }

    /**
     * {@code Terminate}; false if it could not be written. The connection stops carrying orders in the same
     * hold of the write lock that queues it, so no application frame can follow it.
     */
    boolean sendTerminate(final long msb, final long lsb, final TerminationCode code, final String reason) {
        writeLock.lock();
        try {
            if (state.isOpen() && state != FixpState.CLOSING) {
                state = FixpState.TERMINATING;
            }
            final boolean sent = writeControl(sessionCodec.terminate(control, msb, lsb, code, reason), false);
            terminateSent |= sent;
            return sent;
        } finally {
            writeLock.unlock();
        }
    }

    /** {@code FinishedReceiving}; false if it could not be written. */
    boolean sendFinishedReceiving(final long msb, final long lsb) {
        writeLock.lock();
        try {
            return writeControl(sessionCodec.finishedReceiving(control, msb, lsb), true);
        } finally {
            writeLock.unlock();
        }
    }

    /** After an {@code EstablishmentAck}: a {@code Sequence} goes before the next application message. */
    void requireSequence() {
        writeLock.lock();
        try {
            sequenceRequired = true;
        } finally {
            writeLock.unlock();
        }
    }

    boolean isSequenceRequired() {
        writeLock.lock();
        try {
            return sequenceRequired;
        } finally {
            writeLock.unlock();
        }
    }

    /** Whether every byte queued up to the mark has reached the socket. */
    boolean flushedThrough(final long mark) {
        writeLock.lock();
        try {
            return flushedTotal >= mark;
        } finally {
            writeLock.unlock();
        }
    }

    /** Whether nothing waits in the pending buffer. */
    boolean isFlushed() {
        writeLock.lock();
        try {
            return pending.position() == 0;
        } finally {
            writeLock.unlock();
        }
    }

    // ---- The I/O thread's ---------------------------------------------------------

    /** Writes what the pending buffer holds. Returns true once it is empty; false if the write failed. */
    boolean flush() {
        writeLock.lock();
        try {
            if (pending.position() > 0) {
                pending.flip();
                flushedTotal += channel.write(pending);
                pending.compact();
            }
            if (pending.position() == 0) {
                writeRequested.set(false);
            }
            return true;
        } catch (final IOException e) {
            broken = true;
            return false;
        } finally {
            writeLock.unlock();
        }
    }

    /** Whether a sender asked for the socket's writability since the last flush emptied the buffer. */
    boolean isWriteRequested() {
        return writeRequested.get();
    }

    /**
     * Reads what the channel has into the read buffer.
     *
     * @return the bytes read, or -1 at the end of the stream
     * @throws IOException if the read failed
     */
    int readSome() throws IOException {
        return channel.read(readBytes);
    }

    /** The read buffer, its bytes from 0 to {@link #readEnd()}. */
    UnsafeBuffer readBuffer() {
        return read;
    }

    int readEnd() {
        return readBytes.position();
    }

    /** Drops the first {@code consumed} bytes read, keeping what follows for the next read. */
    void consume(final int consumed) {
        if (consumed == 0) {
            return;
        }
        final int end = readBytes.position();
        readBytes.position(consumed).limit(end);
        readBytes.compact();
    }

    /** Closes the channel. */
    void closeChannel() {
        state = FixpState.CLOSED;
        final SelectionKey selectionKey = key;
        if (selectionKey != null) {
            selectionKey.cancel();
        }
        try {
            channel.close();
        } catch (final IOException e) {
            // Nothing more can be done with a channel that will not close.
            broken = true;
        }
    }

    // ---- Internals: the write lock is held --------------------------------------------

    private int free() {
        return pending.capacity() - pending.position();
    }

    /** A control frame: always admitted while there is room, the reserve included; a full reserve breaks. */
    private boolean writeControl(final int length, final boolean requiresSequence) {
        if (broken || !state.isOpen()) {
            return false;
        }
        if (free() < length) {
            broken = true;
            return false;
        }
        try {
            write(controlBytes, length);
        } catch (final IOException e) {
            broken = true;
            return false;
        }
        lastSentNanos = System.nanoTime();
        if (requiresSequence) {
            sequenceRequired = true;
        }
        return true;
    }

    /** Writes a frame, or queues what of it the socket does not take; room for it has been checked. */
    private void write(final ByteBuffer frame, final int length) throws IOException {
        frame.limit(length).position(0);
        if (pending.position() == 0) {
            flushedTotal += channel.write(frame);
        }
        if (frame.hasRemaining()) {
            pending.put(frame);
            if (writeRequested.compareAndSet(false, true)) {
                wakeup.run();
            }
        }
        queuedTotal += length;
    }
}
