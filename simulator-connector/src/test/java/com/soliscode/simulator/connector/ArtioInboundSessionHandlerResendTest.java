/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.Event;
import com.soliscode.simulator.agent.api.ExecutionReportEvent;
import com.soliscode.simulator.agent.api.MarketDataEvent;
import com.soliscode.simulator.connector.artiogen.decoder.ExecutionReportDecoder;
import com.soliscode.simulator.connector.artiogen.decoder.MarketDataSnapshotFullRefreshDecoder;

import uk.co.real_logic.artio.library.OnMessageInfo;
import uk.co.real_logic.artio.session.Session;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Tests that {@link ArtioInboundSessionHandler} takes each message in
 * once (T-0082, F-003 R-20): a report the market resends after a
 * reconnect reaches the agent if it was missed and not if it was not,
 * session messages do not count, whatever Artio marks invalid is passed
 * over, a market that starts its numbers again is followed, and resent
 * market data is dropped.
 */
final class ArtioInboundSessionHandlerResendTest {

    private static final AgentId AGENT = new AgentId("AGENT01");
    private static final long SESSION_ID = 5L;
    private static final String TRAILER = "10=000|";
    /// Artio packs a one-character MsgType as the character itself.
    private static final long RESEND_REQUEST_MSG_TYPE = '2';

    private CapturingMailboxSink mailbox;
    private final AtomicInteger duplicates = new AtomicInteger();
    private final InboundSequence sequence = new InboundSequence();
    private ArtioInboundSessionHandler handler;
    private Session session;

    @BeforeEach
    void setUp() {
        mailbox = new CapturingMailboxSink();
        final ArtioMarketConnector connector = new ArtioMarketConnector(
                AGENT, new FakeKernelHandle(1_000L), mailbox,
                new StubSessionSender("AGENT01.OE"), new StubSessionSender("AGENT01.MD"));
        session = Mockito.mock(Session.class);
        Mockito.when(session.id()).thenReturn(SESSION_ID);
        handler = handler(connector);
    }

    @Test
    void aReportResentAfterItWasTakenInShouldNotReachTheAgentAgain() {
        report(7, false, 70L);
        report(8, false, 80L);

        report(7, true, 70L);
        report(8, true, 80L);

        assertThat(cumQties()).containsExactly(70L, 80L);
        assertThat(duplicates.get()).isEqualTo(2);
        assertThat(sequence.lastTaken()).isEqualTo(8);
    }

    @Test
    void aReportResentThatWasMissedWhileTheSessionWasDownShouldReachTheAgent() {
        report(7, false, 70L);

        report(8, true, 80L);
        report(9, true, 90L);

        assertThat(cumQties()).containsExactly(70L, 80L, 90L);
        assertThat(duplicates.get()).isZero();
        assertThat(sequence.lastTaken()).isEqualTo(9);
    }

    @Test
    void theCountShouldOutliveTheSessionSoAReconnectedSessionsHandlerDropsWhatWasTakenBefore() {
        report(7, false, 70L);

        // A reconnect: Artio acquires a new session, with a new handler, for the same name.
        final ArtioMarketConnector connector = new ArtioMarketConnector(
                AGENT, new FakeKernelHandle(1_000L), mailbox,
                new StubSessionSender("AGENT01.OE"), new StubSessionSender("AGENT01.MD"));
        handler = handler(connector);
        report(7, true, 70L);
        report(8, true, 80L);

        assertThat(cumQties()).containsExactly(70L, 80L);
        assertThat(duplicates.get()).isEqualTo(1);
    }

    @Test
    void aSessionMessageNumberedAheadOfTheResendShouldNotHideWhatIsResent() {
        report(4, false, 40L);

        // At the logon the market asks for ours again (its ResendRequest, 7) before it resends its own 5 and 6.
        deliver(message("2", 7, false, "7=4|16=0|"), RESEND_REQUEST_MSG_TYPE, true);
        report(5, true, 50L);
        report(6, true, 60L);

        assertThat(cumQties()).containsExactly(40L, 50L, 60L);
        assertThat(duplicates.get()).isZero();
    }

    @Test
    void aMessageArtioMarkedInvalidShouldNotBeTakenIn() {
        report(7, false, 70L);

        // Artio saw a gap before 9 and asked for 8 and 9 again: 9 is invalid now and comes back resent.
        deliver(executionReport(9, false, 90L), ExecutionReportDecoder.MESSAGE_TYPE, false);
        report(8, true, 80L);
        report(9, true, 90L);

        assertThat(cumQties()).containsExactly(70L, 80L, 90L);
        assertThat(duplicates.get()).isZero();
    }

    @Test
    void aMarketThatStartsItsNumbersAgainShouldBeFollowed() {
        report(40, false, 400L);

        // An end of day: the market sends a Logon with ResetSeqNumFlag=Y at 1, and carries on from 2.
        report(2, false, 202L);
        report(3, true, 203L);
        report(2, true, 202L);

        assertThat(cumQties()).containsExactly(400L, 202L, 203L);
        assertThat(duplicates.get()).isEqualTo(1);
    }

    @Test
    void resentMarketDataShouldNotReachTheAgent() {
        final String snapshot = "262=AGENT01-MD-1|83=1|55=AAPL|268=1|269=0|270=100|271=300|";

        deliver(message("W", 7, false, snapshot), MarketDataSnapshotFullRefreshDecoder.MESSAGE_TYPE, true);
        deliver(message("W", 8, true, snapshot), MarketDataSnapshotFullRefreshDecoder.MESSAGE_TYPE, true);

        assertThat(events(MarketDataEvent.class)).hasSize(1);
        assertThat(sequence.lastTaken()).as("taken in, but not delivered").isEqualTo(8);
        assertThat(duplicates.get()).isZero();
    }

    // ---- helpers -----------------------------------------------------------

    private ArtioInboundSessionHandler handler(final ArtioMarketConnector connector) {
        return new ArtioInboundSessionHandler(
                id -> id == SESSION_ID ? connector : null,
                id -> { },
                () -> { },
                sequence,
                duplicates::incrementAndGet,
                TestPrices.UNIT,
                PriceGrid.OffTickListener.IGNORE);
    }

    private void report(final int msgSeqNum, final boolean possDup, final long cumQty) {
        deliver(executionReport(msgSeqNum, possDup, cumQty), ExecutionReportDecoder.MESSAGE_TYPE, true);
    }

    private static String executionReport(final int msgSeqNum, final boolean possDup, final long cumQty) {
        return message("8", msgSeqNum, possDup, "37=ORDER1|11=AGENT01-1|17=EXEC" + msgSeqNum
                + "|150=F|39=1|55=AAPL|54=1|151=50|14=" + cumQty + "|32=10|31=100|6=0|");
    }

    private static String message(final String msgType, final int msgSeqNum, final boolean possDup,
                                  final String body) {
        final String resent = possDup ? "43=Y|122=20261007-11:59:00.000|" : "";
        return "8=FIX.4.4|9=000|35=" + msgType + "|49=MARKET|56=AGENT01.OE|34=" + msgSeqNum + "|" + resent
                + "52=20261007-12:00:00.000|" + body + TRAILER;
    }

    private void deliver(final String message, final long msgType, final boolean valid) {
        final byte[] bytes = message.replace('|', '\u0001').getBytes(StandardCharsets.US_ASCII);
        handler.onMessage(new UnsafeBuffer(bytes), 0, bytes.length,
                1, session, 0, msgType, 0L, 0L, new OnMessageInfo().isValid(valid));
    }

    /** Each report delivered, by its cumulative quantity, which the tests make tell them apart. */
    private List<Long> cumQties() {
        return events(ExecutionReportEvent.class).stream().map(ExecutionReportEvent::cumQty).toList();
    }

    private <T extends Event> List<T> events(final Class<T> type) {
        return mailbox.entries().stream()
                .map(CapturingMailboxSink.Enqueued::event)
                .filter(type::isInstance)
                .map(type::cast)
                .toList();
    }
}
