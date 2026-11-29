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
import com.soliscode.simulator.agent.api.BusinessRejectEvent;
import com.soliscode.simulator.agent.api.MarketDataEvent;
import com.soliscode.simulator.agent.api.MarketDataEvent.DepthLevel;
import com.soliscode.simulator.connector.artiogen.decoder.BusinessMessageRejectDecoder;
import com.soliscode.simulator.connector.artiogen.decoder.ExecutionReportDecoder;
import com.soliscode.simulator.connector.artiogen.decoder.MarketDataIncrementalRefreshDecoder;
import com.soliscode.simulator.connector.artiogen.decoder.MarketDataRequestRejectDecoder;
import com.soliscode.simulator.connector.artiogen.decoder.MarketDataSnapshotFullRefreshDecoder;
import com.soliscode.simulator.connector.artiogen.decoder.SecurityStatusDecoder;
import com.soliscode.simulator.connector.artiogen.decoder.TradingSessionStatusDecoder;
import com.soliscode.simulator.connector.artiogen.fix50sp2.decoder.LogonDecoder;

import io.aeron.logbuffer.ControlledFragmentHandler.Action;
import uk.co.real_logic.artio.library.OnMessageInfo;
import uk.co.real_logic.artio.session.Session;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * F-003 R-32, AC-76 (T-0136): a market-data session over FIXT.1.1 reads
 * FIX 5.0 SP2's messages into the events FIX 4.4's give, refuses another
 * application version, and counts the order-entry messages it cannot
 * read while ignoring the others.
 */
final class ArtioInboundSessionHandlerFix50Sp2Test {

    private static final AgentId AGENT = new AgentId("AGENT01");
    private static final long MD_SESSION_ID = 7L;
    /** {@code ApplVerID} (1128) before {@code MsgSeqNum} (34), as FIXT.1.1 allows: FIX 4.4's header stops at it. */
    private static final String HEADER =
            "8=FIXT.1.1|9=000|35=%s|1128=%s|49=MARKET|56=AGENT01.MD|34=%d|52=20261119-12:00:00.000|";
    private static final String PLAIN_HEADER =
            "8=FIXT.1.1|9=000|35=%s|49=MARKET|56=AGENT01.MD|34=%d|52=20261119-12:00:00.000|";
    private static final String TRAILER = "10=000|";

    private CapturingMailboxSink mailbox;
    private final AtomicInteger decodeFailures = new AtomicInteger();
    private final AtomicInteger duplicates = new AtomicInteger();
    private ArtioInboundSessionHandler handler;
    private Session session;
    private int seq;

    @BeforeEach
    void setUp() {
        mailbox = new CapturingMailboxSink();
        final FakeKernelHandle kernel = new FakeKernelHandle(1_000L);
        final ArtioMarketConnector connector = new ArtioMarketConnector(
                AGENT, kernel, mailbox,
                new StubSessionSender("AGENT01.OE"), new StubSessionSender("AGENT01.MD"));
        handler = new ArtioInboundSessionHandler(
                id -> id == MD_SESSION_ID ? connector : null,
                id -> { },
                decodeFailures::incrementAndGet,
                new InboundSequence(),
                duplicates::incrementAndGet,
                TestPrices.UNIT,
                PriceGrid.OffTickListener.IGNORE,
                VenueClock.MACHINE,
                WireProtocol.FIX_5_0_SP2);
        session = Mockito.mock(Session.class);
        Mockito.when(session.id()).thenReturn(MD_SESSION_ID);
        seq = 1;
    }

    @Test
    void shouldReadFix50Sp2MarketDataIntoTheEventsFix44Gives() {
        logon("9");
        deliver("W", MarketDataSnapshotFullRefreshDecoder.MESSAGE_TYPE, "9",
                "262=AGENT01-MD-1|55=AAPL|268=2|269=0|270=100|271=300|269=1|270=101|271=200|");
        // MDPriceLevel (1023) and MDEntryPositionNo (290), which FIX 5.0 SP2's MDIncGrp has, are read past.
        deliver("X", MarketDataIncrementalRefreshDecoder.MESSAGE_TYPE, null,
                "262=AGENT01-MD-1|268=1|279=0|269=1|55=AAPL|270=102|271=50|1023=2|290=2|");

        final List<MarketDataEvent> events = marketData();
        assertThat(events).hasSize(2);
        assertThat(events.get(0).instrument()).isEqualTo("AAPL");
        assertThat(events.get(0).bids()).containsExactly(new DepthLevel(100, 300));
        assertThat(events.get(1).asks()).containsExactly(new DepthLevel(101, 200), new DepthLevel(102, 50));
        assertThat(decodeFailures).hasValue(0);
    }

    /** An entry of a 35=X without Symbol takes the message's instrument, as on FIX 4.4. */
    @Test
    void shouldReadAnIncrementalWhoseLaterEntryOmitsTheSymbol() {
        logon("9");
        deliver("X", MarketDataIncrementalRefreshDecoder.MESSAGE_TYPE, null,
                "268=2|279=0|269=0|55=AAPL|270=100|271=10|279=0|269=1|270=101|271=20|");

        assertThat(marketData()).singleElement().satisfies(event -> {
            assertThat(event.instrument()).isEqualTo("AAPL");
            assertThat(event.bids()).containsExactly(new DepthLevel(100, 10));
            assertThat(event.asks()).containsExactly(new DepthLevel(101, 20));
        });
        assertThat(decodeFailures).hasValue(0);

        deliver("X", MarketDataIncrementalRefreshDecoder.MESSAGE_TYPE, null, "268=1|279=0|269=1|270=101|271=20|");
        assertThat(decodeFailures).as("a message that names no instrument is refused").hasValue(1);
    }

    @Test
    void shouldNumberFix50Sp2MessagesAndDropOneTakenBefore() {
        logon("9");
        deliver("W", MarketDataSnapshotFullRefreshDecoder.MESSAGE_TYPE, "9",
                "55=AAPL|268=1|269=0|270=100|271=300|");
        // The same message resent (PossDupFlag Y), ApplVerID before both MsgSeqNum and PossDupFlag.
        deliverRaw("8=FIXT.1.1|9=000|35=W|1128=9|49=MARKET|56=AGENT01.MD|34=" + (seq - 1)
                + "|43=Y|52=20261119-12:00:00.000|55=AAPL|268=1|269=0|270=100|271=300|",
                MarketDataSnapshotFullRefreshDecoder.MESSAGE_TYPE);

        assertThat(marketData()).as("the header's MsgSeqNum and PossDupFlag are read past ApplVerID").hasSize(1);
        assertThat(duplicates).hasValue(1);
    }

    @Test
    void shouldReadARejectAStatusAndABusinessReject() {
        logon("9");
        deliver("Y", MarketDataRequestRejectDecoder.MESSAGE_TYPE, "9", "262=AGENT01-MD-1|281=0|58=Unknown symbol|");
        deliver("f", SecurityStatusDecoder.MESSAGE_TYPE, "9", "324=ST-1|55=AAPL|326=17|");
        deliver("j", BusinessMessageRejectDecoder.MESSAGE_TYPE, null, "45=3|372=V|379=AGENT01-MD-2|380=3|58=no|");
        assertThat(decodeFailures).hasValue(0);

        final List<BusinessRejectEvent> rejects = mailbox.entries().stream()
                .map(CapturingMailboxSink.Enqueued::event)
                .filter(BusinessRejectEvent.class::isInstance)
                .map(BusinessRejectEvent.class::cast)
                .toList();
        assertThat(rejects).singleElement().satisfies(reject -> {
            assertThat(reject.refMsgType()).isEqualTo("V");
            assertThat(reject.refId()).isEqualTo("AGENT01-MD-2");
            assertThat(reject.reason()).isEqualTo(3);
        });

        deliver("f", SecurityStatusDecoder.MESSAGE_TYPE, "9", "324=ST-2|326=17|");
        assertThat(decodeFailures).as("a status without Symbol is refused as on FIX 4.4").hasValue(1);
    }

    @Test
    void shouldRefuseAMalformedMessageAsOnFix44() {
        logon("9");
        deliver("W", MarketDataSnapshotFullRefreshDecoder.MESSAGE_TYPE, "9",
                "55=AAPL|268=1|269=0|270=not-a-price|271=300|");

        assertThat(marketData()).isEmpty();
        assertThat(decodeFailures).hasValue(1);
    }

    @Test
    void shouldCountAnOrderEntryMessageAndIgnoreOneItDoesNotUse() {
        logon("9");
        deliver("8", ExecutionReportDecoder.MESSAGE_TYPE, "9", "37=1|17=1|150=0|39=0|55=AAPL|54=1|151=1|14=0|");
        assertThat(decodeFailures).hasValue(1);

        deliver("h", TradingSessionStatusDecoder.MESSAGE_TYPE, "9", "336=1|340=2|");
        assertThat(decodeFailures).as("35=h is ignored, as on FIX 4.4").hasValue(1);
        assertThat(mailbox.entries()).isEmpty();
    }

    @Test
    void shouldRefuseAMessageInAnotherApplicationVersion() {
        logon("9");
        deliver("X", MarketDataIncrementalRefreshDecoder.MESSAGE_TYPE, "8",
                "268=1|279=0|269=1|55=AAPL|270=102|271=50|");

        assertThat(marketData()).isEmpty();
        assertThat(decodeFailures).hasValue(1);
    }

    @Test
    void shouldReadNothingOfALogonInAnotherVersionAndReadAgainAfterOneInFix50Sp2() {
        deliver("W", MarketDataSnapshotFullRefreshDecoder.MESSAGE_TYPE, null, "55=AAPL|268=1|269=0|270=100|271=300|");
        assertThat(decodeFailures).as("before any Logon").hasValue(1);

        logon("8");
        deliver("W", MarketDataSnapshotFullRefreshDecoder.MESSAGE_TYPE, null, "55=AAPL|268=1|269=0|270=100|271=300|");
        assertThat(marketData()).isEmpty();
        assertThat(decodeFailures).hasValue(2);

        // A reconnect's Logon saying FIX 5.0 SP2.
        logon("9");
        deliver("W", MarketDataSnapshotFullRefreshDecoder.MESSAGE_TYPE, null, "55=AAPL|268=1|269=0|270=100|271=300|");
        assertThat(marketData()).hasSize(1);
        assertThat(decodeFailures).hasValue(2);
    }

    // ---- helpers -----------------------------------------------------------

    private void logon(final String defaultApplVerId) {
        deliverRaw(String.format(PLAIN_HEADER, "A", seq++) + "98=0|108=30|1137=" + defaultApplVerId + "|",
                LogonDecoder.MESSAGE_TYPE);
    }

    private Action deliver(final String msgType, final long packedMsgType, final String applVerId,
                           final String body) {
        final String header = applVerId == null
                ? String.format(PLAIN_HEADER, msgType, seq++)
                : String.format(HEADER, msgType, applVerId, seq++);
        return deliverRaw(header + body, packedMsgType);
    }

    private Action deliverRaw(final String message, final long packedMsgType) {
        final byte[] bytes = (message + TRAILER).replace('|', '\u0001').getBytes(StandardCharsets.US_ASCII);
        return handler.onMessage(new UnsafeBuffer(bytes), 0, bytes.length,
                1, session, 0, packedMsgType, 0L, 0L, new OnMessageInfo().isValid(true));
    }

    private List<MarketDataEvent> marketData() {
        return mailbox.entries().stream()
                .map(CapturingMailboxSink.Enqueued::event)
                .filter(MarketDataEvent.class::isInstance)
                .map(MarketDataEvent.class::cast)
                .toList();
    }
}
