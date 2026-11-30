/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.soliscode.simulator.connector.fixp.sbe.session.generated.EstablishmentRejectCode;
import com.soliscode.simulator.connector.fixp.sbe.session.generated.FlowType;
import com.soliscode.simulator.connector.fixp.sbe.session.generated.NegotiationRejectCode;
import com.soliscode.simulator.connector.fixp.sbe.session.generated.RetransmitRejectCode;
import com.soliscode.simulator.connector.fixp.sbe.session.generated.TerminationCode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * F-003 R-33: a FIXP session's steps on its I/O thread, driven directly
 * over a connection whose channel is the test's: the close and its flush,
 * write and read failures, the timers, frames that answer nothing in
 * progress, messages before the connector is attached, and the market's
 * finish that cannot end cleanly.
 */
final class FixpSessionUnitTest {

    private static final long MSB = 0x1111L;
    private static final long LSB = 0x2222L;

    private final AtomicLong decodeFailures = new AtomicLong();
    private final FixpCounters counters = new FixpCounters(() -> { }, decodeFailures::incrementAndGet,
            PriceGrid.OffTickListener.IGNORE);
    private final RecordingOrderEntryEvents events = new RecordingOrderEntryEvents();
    private final RecordingChannel channel = new RecordingChannel();
    private FixpIoLoop loop;
    private FixpSession session;
    private FixpConnection conn;

    @BeforeEach
    void setUp() throws IOException {
        loop = new FixpIoLoop(0);
        final PriceGrid prices = PriceGrid.of(Map.of("AAPL", new BigDecimal("0.01")));
        final ArtioConnectorBootstrap.BootstrapConfig config = ArtioConnectorBootstrap.BootstrapConfig.defaults()
                .withPrices(prices).withLogonTimeoutNanos(TimeUnit.MILLISECONDS.toNanos(100L));
        session = new FixpSession("AGENT.OE", ArtioConnectorBootstrap.SessionEndpoint.fixp("127.0.0.1", 1,
                new FixpSettings("oe-sbe-v1")), loop, counters, config, prices);
        conn = new FixpConnection(session, 1, channel, new OeSbeV1Codec(prices), FixpConnection.MIN_SEND_BUFFER_BYTES,
                () -> { });
        session.adoptForTest(conn);
    }

    @AfterEach
    void tearDown() {
        loop.close();
    }

    @Test
    void aSessionWithNoConnectionIsNeitherUpNorConnectedAndIgnoresALogoutAndADrop() {
        final FixpSession bare = new FixpSession("B.OE", ArtioConnectorBootstrap.SessionEndpoint.fixp("127.0.0.1",
                1, new FixpSettings("oe-sbe-v1")), loop, counters, ArtioConnectorBootstrap.BootstrapConfig.defaults(),
                PriceGrid.NONE);

        bare.logout();
        bare.requestDisconnect();

        assertThat(bare.isLoggedOn()).isFalse();
        assertThat(bare.isConnected()).isFalse();
        assertThat(new FixpSessionSender(bare).send(new FixOutboundMessage.NewOrder(
                new com.soliscode.simulator.agent.api.ClOrdId("1"), "AAPL",
                com.soliscode.simulator.agent.api.Side.BUY, com.soliscode.simulator.agent.api.OrderType.LIMIT,
                com.soliscode.simulator.agent.api.TimeInForce.DAY, 1L, 1L, null))).isFalse();
    }

    @Test
    void aCloseFlushesWhatIsQueuedThenClosesAndReportsTheSessionDown() {
        up();
        channel.budget(0L);
        assertThat(conn.sendSequence()).isTrue();

        session.close(conn, "test");
        assertThat(conn.state()).isEqualTo(FixpState.CLOSING);
        session.onTick(conn, System.nanoTime());
        assertThat(conn.state()).as("still flushing").isEqualTo(FixpState.CLOSING);
        channel.budget(Long.MAX_VALUE);
        session.onTick(conn, System.nanoTime());

        assertThat(conn.state()).isEqualTo(FixpState.CLOSED);
        assertThat(events.states).containsExactly(false);
        session.close(conn, "again");
        assertThat(events.states).hasSize(1);
        assertThat(session.nextDeadline(conn, 0L)).isPositive();
    }

    @Test
    void aCloseWhoseFlushDoesNotFinishClosesAtItsDeadline() {
        up();
        channel.budget(0L);
        assertThat(conn.sendSequence()).isTrue();

        session.close(conn, "test");
        assertThat(session.nextDeadline(conn, 0L)).isEqualTo(conn.closeDeadline);
        session.onTick(conn, conn.closeDeadline);

        assertThat(conn.state()).isEqualTo(FixpState.CLOSED);
    }

    @Test
    void aBrokenConnectionIsDroppedAtTheNextTick() {
        up();
        channel.fails(true);
        assertThat(conn.sendSequence()).isFalse();

        session.onTick(conn, System.nanoTime());

        assertThat(conn.state()).isEqualTo(FixpState.CLOSED);
        assertThat(events.states).containsExactly(false);
    }

    @Test
    void aConnectionThatIsNotTheSessionsIsLeftToItself() {
        final FixpConnection other = new FixpConnection(session, 2, new RecordingChannel(),
                new OeSbeV1Codec(PriceGrid.NONE), FixpConnection.MIN_SEND_BUFFER_BYTES, () -> { });
        other.state(FixpState.ESTABLISHED);

        session.onTick(other, System.nanoTime() + TimeUnit.HOURS.toNanos(1L));
        session.afterRecoveryStep(other);

        assertThat(other.state()).isEqualTo(FixpState.ESTABLISHED);
    }

    @Test
    void aKeepaliveThatCannotBeWrittenDropsTheConnection() {
        up();
        conn.ackedKeepaliveNanos = TimeUnit.HOURS.toNanos(1L);
        channel.fails(true);

        session.onTick(conn, System.nanoTime() + TimeUnit.SECONDS.toNanos(11L));

        assertThat(conn.state()).isEqualTo(FixpState.CLOSED);
    }

    @Test
    void aFinishTheMarketDoesNotEndIsClosedAtTheLogoutTimeoutAndItsIdAbandoned() {
        up();
        conn.ackedKeepaliveNanos = TimeUnit.HOURS.toNanos(1L);
        conn.finishDeadline = System.nanoTime() - 1L;

        session.onTick(conn, System.nanoTime());

        assertThat(conn.state()).isEqualTo(FixpState.CLOSED);
        assertThat(session.isOwnId(MSB, LSB)).isFalse();
    }

    @Test
    void writeAndReadFailuresDropTheConnection() {
        up();
        channel.readFails(true);
        session.onReadable(conn);
        assertThat(conn.state()).isEqualTo(FixpState.CLOSED);

        final FixpConnection second = adopt();
        second.state(FixpState.ESTABLISHED);
        channel.readFails(false);
        channel.endOfStream(true);
        session.onReadable(second);
        assertThat(second.state()).isEqualTo(FixpState.CLOSED);

        final FixpConnection third = adopt();
        third.state(FixpState.ESTABLISHED);
        channel.budget(0L);
        assertThat(third.sendSequence()).isTrue();
        channel.fails(true);
        session.onWritable(third);
        assertThat(third.state()).isEqualTo(FixpState.CLOSED);
    }

    @Test
    void aWritableChannelIsFlushed() {
        up();
        channel.budget(0L);
        assertThat(conn.sendSequence()).isTrue();
        channel.budget(Long.MAX_VALUE);

        session.onWritable(conn);

        assertThat(conn.isFlushed()).isTrue();
    }

    @Test
    void negotiateAndEstablishThatCannotBeWrittenFailTheConnection() {
        channel.fails(true);
        session.negotiate(conn);
        assertThat(conn.state()).isEqualTo(FixpState.CLOSED);

        final FixpConnection second = adopt();
        session.establish(second);
        assertThat(second.state()).isEqualTo(FixpState.CLOSED);

        final FixpConnection third = adopt();
        session.onFailure(third, new IllegalStateException("boom"));
        assertThat(third.state()).isEqualTo(FixpState.CLOSED);
    }

    @Test
    void theDeadlinesFollowTheState() {
        conn.logonDeadline = 77L;
        assertThat(session.nextDeadline(conn, 0L)).isEqualTo(77L);
        conn.state(FixpState.TERMINATING);
        assertThat(session.nextDeadline(conn, 0L)).isEqualTo(TimeUnit.MILLISECONDS.toNanos(100L));
        conn.state(FixpState.ESTABLISHED);
        conn.ackedKeepaliveNanos = 5L;
        assertThat(session.nextDeadline(conn, 0L)).isEqualTo(conn.lastSentNanos() + 5L);
    }

    @Test
    void framesThatAnswerNothingInProgressAreIgnored() {
        up();
        conn.state(FixpState.ESTABLISHED);
        feed(ScriptedFixpAcceptor.negotiationResponse(MSB, LSB, 1L, FlowType.Recoverable));
        feed(ScriptedFixpAcceptor.negotiationReject(MSB, LSB, 1L, NegotiationRejectCode.Credentials, "x"));
        feed(ScriptedFixpAcceptor.establishmentAck(MSB, LSB, 1L, 1_000L, 1L));
        feed(ScriptedFixpAcceptor.establishmentReject(MSB, LSB, 1L, EstablishmentRejectCode.Unspecified, "x"));
        feed(ScriptedFixpAcceptor.retransmission(9L, 9L, 1L, 1L, 1L));
        feed(ScriptedFixpAcceptor.retransmitReject(9L, 9L, 1L, RetransmitRejectCode.OutOfRange, "x"));
        feed(ScriptedFixpAcceptor.finishedSending(9L, 9L, 1L));
        feed(ScriptedFixpAcceptor.terminate(9L, 9L, TerminationCode.UnspecifiedError, "x"));

        assertThat(conn.state()).isEqualTo(FixpState.ESTABLISHED);
        assertThat(counters.frameErrors()).isZero();
    }

    @Test
    void messagesBeforeTheEstablishmentAreIgnoredOrDropped() {
        conn.state(FixpState.NEGOTIATING);
        feed(ScriptedFixpAcceptor.sequence(5L));
        feed(ScriptedFixpAcceptor.retransmission(MSB, LSB, 1L, 1L, 1L));
        feed(ScriptedFixpAcceptor.retransmitReject(MSB, LSB, 1L, RetransmitRejectCode.OutOfRange, "x"));
        feed(ScriptedFixpAcceptor.finishedSending(MSB, LSB, 1L));
        feed(FixpSessionTest.report(1L));

        assertThat(decodeFailures).hasValue(1L);
        assertThat(conn.state()).isEqualTo(FixpState.NEGOTIATING);

        feed(ScriptedFixpAcceptor.terminate(0L, 0L, TerminationCode.UnspecifiedError, "Not negotiated"));
        assertThat(conn.state()).isEqualTo(FixpState.CLOSED);
    }

    @Test
    void messagesBeforeTheConnectorIsAttachedAreHandedOverOnAttachInOrder() {
        session.decode(1L, report(), 0, report().capacity(), null);

        session.attach(events);

        assertThat(ScriptedFixpAcceptor.await(() -> events.reports.size() == 1, 5L)).isTrue();
    }

    @Test
    void aFinishThatCannotEndCleanlyTerminatesAndAbandonsTheId() {
        up();
        session.recovery().onFinishedSending(5L);
        final long asked = session.recovery().requestTimestamp();

        session.recovery().onRetransmitReject(asked, 0, "Not retained");

        assertThat(counters.finishFailed()).isEqualTo(1L);
        assertThat(conn.state()).isEqualTo(FixpState.CLOSED);
        assertThat(session.isOwnId(MSB, LSB)).isFalse();
    }

    @Test
    void aRequestOrAnAnswerToTheFinishThatCannotBeWrittenDropsTheConnection() {
        up();
        channel.fails(true);
        session.recovery().onSequence(3L);
        assertThat(conn.state()).isEqualTo(FixpState.CLOSED);

        final FixpConnection second = adopt();
        second.state(FixpState.ESTABLISHED);
        session.recovery().reset();
        session.recovery().onEstablished(1L, false);
        session.recovery().onFinishedSending(-1L);
        assertThat(second.state()).isEqualTo(FixpState.CLOSED);

        final FixpConnection third = adopt();
        third.state(FixpState.NEGOTIATING);
        session.recovery().reset();
        session.recovery().onEstablished(1L, false);
        session.recovery().allowRequests();
        session.recovery().onSequence(9L);
        assertThat(third.state()).as("no request before the establishment").isEqualTo(FixpState.NEGOTIATING);
    }

    @Test
    void aConnectionThatCannotBeOpenedFailsItsAttempt() {
        final FixpSession unresolvable = new FixpSession("U.OE", ArtioConnectorBootstrap.SessionEndpoint.fixp(
                "no-such-host.invalid", 1, new FixpSettings("oe-sbe-v1")), loop, counters,
                ArtioConnectorBootstrap.BootstrapConfig.defaults(), PriceGrid.NONE);

        assertThatThrownBy(unresolvable::connectAndWait).isInstanceOf(ArtioInitiationException.class)
                .hasMessageContaining("connect to no-such-host.invalid:1");
    }

    @Test
    void aStuckLoopIsGivenUpByTheCallerAfterTwiceTheLogonTimeout() throws IOException {
        final FixpIoLoop stopped = new FixpIoLoop(9);
        stopped.close();
        final FixpSession stuck = new FixpSession("S.OE", ArtioConnectorBootstrap.SessionEndpoint.fixp("127.0.0.1",
                1, new FixpSettings("oe-sbe-v1")), stopped, counters, ArtioConnectorBootstrap.BootstrapConfig
                .defaults().withLogonTimeoutNanos(TimeUnit.MILLISECONDS.toNanos(10L)), PriceGrid.NONE);

        assertThatThrownBy(stuck::connectAndWait).isInstanceOf(ArtioInitiationException.class)
                .hasMessageContaining("no answer within");
    }

    /** The connection established at the market, with an id, the connector attached on this thread. */
    private void up() {
        session.attach(events);
        assertThat(ScriptedFixpAcceptor.await(session::isAttached, 5L)).isTrue();
        conn.pendingMsb = MSB;
        conn.pendingLsb = LSB;
        conn.state(FixpState.NEGOTIATING);
        session.onNegotiated(conn, 0);
        conn.ackedKeepaliveNanos = TimeUnit.SECONDS.toNanos(10L);
        session.onEstablishmentAck(conn, 10_000L, 1L);
        assertThat(conn.state()).isEqualTo(FixpState.ESTABLISHED);
    }

    private FixpConnection adopt() {
        final FixpConnection next = new FixpConnection(session, 9, channel, new OeSbeV1Codec(PriceGrid.NONE),
                FixpConnection.MIN_SEND_BUFFER_BYTES, () -> { });
        session.adoptForTest(next);
        return next;
    }

    private void feed(final byte[] frame) {
        channel.incoming(frame);
        session.onReadable(conn);
    }

    private static UnsafeBuffer report() {
        final byte[] frame = FixpSessionTest.report(1L);
        return new UnsafeBuffer(java.util.Arrays.copyOfRange(frame, FixpFraming.SOFH_LENGTH, frame.length));
    }
}
