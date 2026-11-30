/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

import org.agrona.DirectBuffer;
import org.agrona.MutableDirectBuffer;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.soliscode.simulator.agent.api.ClOrdId;
import com.soliscode.simulator.agent.api.OrderType;
import com.soliscode.simulator.agent.api.Side;
import com.soliscode.simulator.agent.api.TimeInForce;
import com.soliscode.simulator.connector.fixp.sbe.oe.generated.NewOrderSingleEncoder;
import com.soliscode.simulator.connector.fixp.sbe.session.generated.TerminationCode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * F-003 R-33, AC-83: a FIXP connection's write lock and buffers, over a
 * channel that records the lock's holder at each write: every write and
 * every encode holds the lock; a send without room for its whole frame
 * returns false and writes nothing; a short write with the pending buffer
 * empty queues the frame's tail and asks for the socket's writability once;
 * a {@code RetransmitRequest} is written from the control reserve when
 * application frames fill the rest; and a send refused while a {@code
 * Sequence} is required writes neither and leaves the requirement set.
 */
final class FixpSessionLockingTest {

    private static final int FRAME = FixpFraming.MIN_FRAME_LENGTH + NewOrderSingleEncoder.BLOCK_LENGTH;
    private static final FixOutboundMessage ORDER = new FixOutboundMessage.NewOrder(
            new ClOrdId("100000000000000001"), "AAPL", Side.BUY, OrderType.LIMIT, TimeInForce.DAY, 1L, 100L, null);

    private final AtomicInteger wakeups = new AtomicInteger();
    private final RecordingChannel channel = new RecordingChannel();
    private FixpIoLoop loop;
    private LockCheckingCodec codec;
    private FixpConnection connection;

    @BeforeEach
    void setUp() throws IOException {
        loop = new FixpIoLoop(0);
        final PriceGrid prices = PriceGrid.of(Map.of("AAPL", new BigDecimal("0.01")));
        final ArtioConnectorBootstrap.BootstrapConfig config = ArtioConnectorBootstrap.BootstrapConfig.defaults()
                .withPrices(prices);
        final FixpSession session = new FixpSession("AGENT.OE",
                ArtioConnectorBootstrap.SessionEndpoint.fixp("127.0.0.1", 1, new FixpSettings("oe-sbe-v1")), loop,
                new FixpCounters(() -> { }, () -> { }, PriceGrid.OffTickListener.IGNORE), config, prices);
        codec = new LockCheckingCodec(new OeSbeV1Codec(prices));
        connection = new FixpConnection(session, 1, channel, codec, FixpConnection.MIN_SEND_BUFFER_BYTES,
                wakeups::incrementAndGet);
        channel.lock(connection.writeLock());
        codec.lock = connection.writeLock();
        connection.state(FixpState.ESTABLISHED);
    }

    @AfterEach
    void tearDown() {
        loop.close();
    }

    @Test
    void everyWriteAndEveryEncodeHoldsTheWriteLock() {
        assertThat(connection.sendApplication(ORDER)).isTrue();
        assertThat(connection.sendSequence()).isTrue();
        assertThat(connection.sendNegotiate(1L, 2L, 3L, new byte[] {1})).isTrue();
        assertThat(connection.sendEstablish(1L, 2L, 4L, 10_000L, new byte[] {1})).isTrue();
        assertThat(connection.sendRetransmitRequest(1L, 2L, 5L, 1L, 10L)).isPositive();
        assertThat(connection.sendFinishedReceiving(1L, 2L)).isTrue();
        channel.budget(0L);
        assertThat(connection.sendApplication(ORDER)).isTrue();
        channel.budget(Long.MAX_VALUE);
        assertThat(connection.flush()).isTrue();
        assertThat(connection.sendTerminate(1L, 2L, TerminationCode.Finished, "Finished")).isTrue();

        assertThat(channel.writes()).isGreaterThan(8);
        assertThat(channel.writesWithoutLock()).isZero();
        assertThat(codec.encodes).isEqualTo(2);
        assertThat(codec.encodesWithoutLock).isZero();
    }

    @Test
    void aSendAfterATerminateIsRefusedAndWritesNothing() {
        assertThat(connection.sendTerminate(1L, 2L, TerminationCode.UnspecifiedError, "Keepalive lapsed")).isTrue();
        final long written = channel.written();

        assertThat(connection.sendApplication(ORDER)).isFalse();

        assertThat(channel.written()).isEqualTo(written);
        assertThat(connection.state()).isEqualTo(FixpState.TERMINATING);
    }

    @Test
    void noApplicationFrameFollowsATerminateThatRacesSends() throws Exception {
        channel.capture();
        final java.util.concurrent.atomic.AtomicBoolean stop = new java.util.concurrent.atomic.AtomicBoolean();
        final java.util.concurrent.atomic.AtomicInteger taken = new java.util.concurrent.atomic.AtomicInteger();
        final Thread agent = new Thread(() -> {
            while (!stop.get()) {
                if (connection.sendApplication(ORDER)) {
                    taken.incrementAndGet();
                }
            }
        });
        agent.start();
        while (taken.get() < 50) {
            Thread.onSpinWait();
        }

        assertThat(connection.sendTerminate(1L, 2L, TerminationCode.UnspecifiedError, "Keepalive lapsed")).isTrue();
        final int atTerminate = taken.get();
        final long until = System.nanoTime() + 50_000_000L;
        while (System.nanoTime() - until < 0L) {
            Thread.onSpinWait();
        }
        stop.set(true);
        agent.join();

        final org.agrona.concurrent.UnsafeBuffer bytes = new org.agrona.concurrent.UnsafeBuffer(channel.captured());
        int at = 0;
        int last = -1;
        int frames = 0;
        while (at < bytes.capacity()) {
            last = FixpFraming.headerField(bytes, at + FixpFraming.SOFH_LENGTH, 1)
                    + 1_000 * FixpFraming.headerField(bytes, at + FixpFraming.SOFH_LENGTH, 2);
            frames++;
            at += (int) FixpFraming.frameLength(bytes, at);
        }
        assertThat(last).as("the Terminate is the last frame written")
                .isEqualTo(FixpSessionMessages.TERMINATE + 1_000 * FixpFraming.SESSION_SCHEMA_ID);
        assertThat(taken.get()).as("no send taken after the Terminate").isLessThanOrEqualTo(atTerminate + 1);
        assertThat(frames).isEqualTo(taken.get() + 1);
    }

    @Test
    void aSendWithoutRoomForItsWholeFrameReturnsFalseAndWritesNothing() {
        channel.budget(0L);
        int taken = 0;
        while (connection.sendApplication(ORDER)) {
            taken++;
        }
        final int writes = channel.writes();

        assertThat(connection.sendApplication(ORDER)).isFalse();

        assertThat(channel.writes()).isEqualTo(writes);
        assertThat(taken).isEqualTo((FixpConnection.MIN_SEND_BUFFER_BYTES - FixpConnection.CONTROL_RESERVE_BYTES)
                / FRAME);
        assertThat(connection.session().nextOut()).isEqualTo(taken + 1L);
    }

    @Test
    void aShortWriteWithThePendingBufferEmptyQueuesTheTailAndReportsTheSendTaken() {
        channel.budget(10L);

        assertThat(connection.sendApplication(ORDER)).isTrue();

        assertThat(channel.written()).isEqualTo(10L);
        assertThat(connection.isWriteRequested()).isTrue();
        assertThat(wakeups).hasValue(1);
        assertThat(connection.isFlushed()).isFalse();
        assertThat(connection.sendApplication(ORDER)).isTrue();
        assertThat(wakeups).as("asked for once").hasValue(1);
        channel.budget(Long.MAX_VALUE);
        assertThat(connection.flush()).isTrue();
        assertThat(connection.isFlushed()).isTrue();
        assertThat(connection.isWriteRequested()).isFalse();
        assertThat(channel.written()).isEqualTo(2L * FRAME);
        assertThat(connection.flushedThrough(2L * FRAME)).isTrue();
    }

    @Test
    void aRetransmitRequestIsWrittenFromTheReserveWhenApplicationFramesFillTheRest() {
        channel.budget(0L);
        while (connection.sendApplication(ORDER)) {
            continue;
        }

        final long mark = connection.sendRetransmitRequest(1L, 2L, 3L, 1L, 1_000L);

        assertThat(mark).isPositive();
        assertThat(connection.flushedThrough(mark)).isFalse();
        assertThat(connection.isSequenceRequired()).as("a Sequence before the next application message").isTrue();
    }

    @Test
    void aSendRefusedWhileASequenceIsRequiredWritesNeitherAndLeavesTheRequirementSet() {
        channel.budget(0L);
        final int window = FRAME + FixpConnection.CONTROL_RESERVE_BYTES;
        int frames = 0;
        final int withSequence = window + FixpSessionCodec.SEQUENCE_FRAME_LENGTH;
        while (FixpConnection.MIN_SEND_BUFFER_BYTES - frames * FRAME >= withSequence) {
            frames++;
        }
        assertThat(FixpConnection.MIN_SEND_BUFFER_BYTES - frames * FRAME).as("room for the frame, not the Sequence")
                .isGreaterThanOrEqualTo(window);
        for (int i = 0; i < frames; i++) {
            assertThat(connection.sendApplication(ORDER)).isTrue();
        }
        connection.requireSequence();
        final int writes = channel.writes();

        assertThat(connection.sendApplication(ORDER)).isFalse();

        assertThat(channel.writes()).isEqualTo(writes);
        assertThat(connection.isSequenceRequired()).isTrue();
    }

    @Test
    void aSequenceRequiredGoesBeforeTheNextApplicationFrameAndIsThenCleared() {
        connection.requireSequence();

        assertThat(connection.sendApplication(ORDER)).isTrue();

        assertThat(channel.written()).isEqualTo(FixpSessionCodec.SEQUENCE_FRAME_LENGTH + FRAME);
        assertThat(connection.isSequenceRequired()).isFalse();
    }

    @Test
    void aControlFrameThatFindsEvenTheReserveFullBreaksTheConnection() {
        channel.budget(0L);
        while (connection.sendSequence()) {
            continue;
        }

        assertThat(connection.isBroken()).isTrue();
        assertThat(connection.sendRetransmitRequest(1L, 2L, 3L, 1L, 1L)).isEqualTo(-1L);
        assertThat(connection.sendApplication(ORDER)).isFalse();
    }

    @Test
    void aWriteThatThrowsBreaksTheConnectionAndIsReportedAsATransportFailure() {
        channel.fails(true);

        assertThatThrownBy(() -> connection.sendApplication(ORDER)).isInstanceOf(UncheckedIOException.class);

        assertThat(connection.isBroken()).isTrue();
        assertThat(connection.sendTerminate(1L, 2L, TerminationCode.Finished, "Finished")).isFalse();
        assertThat(connection.flush()).isTrue();
    }

    @Test
    void aControlFrameWhoseWriteThrowsBreaksTheConnection() {
        channel.fails(true);

        assertThat(connection.sendSequence()).isFalse();

        assertThat(connection.isBroken()).isTrue();
    }

    @Test
    void aFlushWhoseWriteThrowsBreaksTheConnection() {
        channel.budget(0L);
        assertThat(connection.sendApplication(ORDER)).isTrue();
        channel.fails(true);

        assertThat(connection.flush()).isFalse();

        assertThat(connection.isBroken()).isTrue();
    }

    @Test
    void aSessionNotUpCarriesNoOrders() {
        connection.state(FixpState.ESTABLISHING);

        assertThat(connection.sendApplication(ORDER)).isFalse();
        assertThat(codec.encodes).isZero();
        connection.closeChannel();
        assertThat(connection.state()).isEqualTo(FixpState.CLOSED);
        assertThat(connection.sendSequence()).isFalse();
    }

    /** A codec that records whether the write lock was held at each encode. */
    private static final class LockCheckingCodec implements FixpApplication.Codec {
        private final FixpApplication.Codec delegate;
        private @Nullable ReentrantLock lock;
        private int encodes;
        private int encodesWithoutLock;

        private LockCheckingCodec(final FixpApplication.Codec delegateArg) {
            this.delegate = delegateArg;
        }

        @Override
        public int encode(final FixOutboundMessage message, final MutableDirectBuffer buffer, final int offset) {
            encodes++;
            final ReentrantLock held = lock;
            if (held == null || !held.isHeldByCurrentThread()) {
                encodesWithoutLock++;
            }
            return delegate.encode(message, buffer, offset);
        }

        @Override
        public void onMessage(final long number, final int templateId, final int blockLength, final int version,
                              final DirectBuffer buffer, final int offset, final int length,
                              final OrderEntryEvents connector, final FixpCounters counters) {
            delegate.onMessage(number, templateId, blockLength, version, buffer, offset, length, connector,
                    counters);
        }
    }
}
