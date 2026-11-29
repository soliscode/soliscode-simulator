/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.Mockito;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.BusinessRejectEvent;
import com.soliscode.simulator.agent.api.Event;
import com.soliscode.simulator.agent.api.MarketDataSubscriptionFailedEvent;
import com.soliscode.simulator.agent.api.MarketDataSubscriptionRequest;
import com.soliscode.simulator.agent.api.QuoteEvent;
import com.soliscode.simulator.agent.api.RfqEvent;
import com.soliscode.simulator.agent.api.TradingStatusEvent;
import com.soliscode.simulator.connector.artiogen.decoder.BusinessMessageRejectDecoder;
import com.soliscode.simulator.connector.artiogen.decoder.MarketDataRequestRejectDecoder;
import com.soliscode.simulator.connector.artiogen.decoder.QuoteDecoder;
import com.soliscode.simulator.connector.artiogen.decoder.SecurityStatusDecoder;
import com.soliscode.simulator.connector.artiogen.fix50sp2.decoder.LogonDecoder;

import uk.co.real_logic.artio.library.OnMessageInfo;
import uk.co.real_logic.artio.session.Session;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link ArtioInboundSessionHandler} on what the market may leave out,
 * on FIX 4.4 and on FIX 5.0 SP2 alike: a business reject without its
 * reference or text, a market-data reject without its reason or text,
 * a status with and without {@code SecurityStatusReqID} (324) and
 * {@code UnsolicitedIndicator} (325), and a one-sided bid quote, each
 * read as far as it goes; one without what it must have counted as
 * undecodable; and each dropped, uncounted, on a session no connector
 * owns.
 */
final class ArtioInboundSessionHandlerOptionalFieldsTest {

    private static final AgentId AGENT = new AgentId("AGENT01");
    private static final long SESSION_ID = 7L;
    private static final long UNKNOWN_SESSION_ID = 99L;

    private final AtomicInteger decodeFailures = new AtomicInteger();
    private CapturingMailboxSink mailbox;
    private StubSessionSender md;
    private ArtioMarketConnector connector;
    private ArtioInboundSessionHandler handler;
    private WireProtocol protocol;
    private int seq;

    // ---- business reject ---------------------------------------------------

    @ParameterizedTest
    @EnumSource(WireProtocol.class)
    void aBusinessRejectWithoutReferenceOrTextIsDeliveredWithoutThem(final WireProtocol protocolArg) {
        onSession(protocolArg);

        deliver(BusinessMessageRejectDecoder.MESSAGE_TYPE, "j", "45=3|372=D|380=4|");

        assertThat(decodeFailures).hasValue(0);
        assertThat(all(BusinessRejectEvent.class)).singleElement().satisfies(reject -> {
            assertThat(reject.refMsgType()).isEqualTo("D");
            assertThat(reject.refId()).isNull();
            assertThat(reject.reason()).isEqualTo(4);
            assertThat(reject.text()).isNull();
        });
    }

    @ParameterizedTest
    @EnumSource(WireProtocol.class)
    void aBusinessRejectWithoutAReasonIsCountedUndecodable(final WireProtocol protocolArg) {
        onSession(protocolArg);

        deliver(BusinessMessageRejectDecoder.MESSAGE_TYPE, "j", "45=3|372=D|379=AGENT01-1|58=no|");

        assertThat(decodeFailures).hasValue(1);
        assertThat(all(BusinessRejectEvent.class)).isEmpty();
    }

    @Test
    void aFix50Sp2BusinessRejectOnASessionNoConnectorOwnsIsDroppedUncounted() {
        onSession(WireProtocol.FIX_5_0_SP2);

        deliverOn(UNKNOWN_SESSION_ID, BusinessMessageRejectDecoder.MESSAGE_TYPE, "j", "45=3|372=D|380=4|");

        assertThat(decodeFailures).hasValue(0);
        assertThat(all(BusinessRejectEvent.class)).isEmpty();
    }

    // ---- market-data request reject ----------------------------------------

    @ParameterizedTest
    @EnumSource(WireProtocol.class)
    void aMarketDataRejectWithoutReasonOrTextFailsTheSubscriptionWithoutText(final WireProtocol protocolArg) {
        onSession(protocolArg);
        final MarketDataSubscriptionRequest request = subscribeToAapl();
        final String mdReqId = ((FixOutboundMessage.MarketDataRequest) md.sent().stream()
                .filter(FixOutboundMessage.MarketDataRequest.class::isInstance).findFirst().orElseThrow()).mdReqId();

        deliver(MarketDataRequestRejectDecoder.MESSAGE_TYPE, "Y", "262=" + mdReqId + "|");

        assertThat(decodeFailures).hasValue(0);
        assertThat(all(MarketDataSubscriptionFailedEvent.class)).singleElement().satisfies(failed -> {
            assertThat(failed.request()).isEqualTo(request);
            assertThat(failed.reason()).isEqualTo(MarketDataSubscriptionFailedEvent.Reason.REJECTED);
            assertThat(failed.text()).isNull();
        });
    }

    @ParameterizedTest
    @EnumSource(WireProtocol.class)
    void aMarketDataRejectOnASessionNoConnectorOwnsIsReadAndDroppedUncounted(final WireProtocol protocolArg) {
        onSession(protocolArg);
        subscribeToAapl();
        final int before = mailbox.entries().size();

        deliverOn(UNKNOWN_SESSION_ID, MarketDataRequestRejectDecoder.MESSAGE_TYPE, "Y",
                "262=AGENT01-MD-1|281=0|58=Unknown symbol|");

        assertThat(decodeFailures).hasValue(0);
        assertThat(mailbox.entries()).hasSize(before);
    }

    // ---- security status ---------------------------------------------------

    /**
     * Without 324 a status answers a request when 325 says {@code N}, and an answer after news is dropped; one
     * naming a request never made is news, and so is one whose 325 says {@code Y}.
     */
    @ParameterizedTest
    @EnumSource(WireProtocol.class)
    void aStatusIsAnAnswerOrNewsByItsRequestIdAndUnsolicitedIndicator(final WireProtocol protocolArg) {
        onSession(protocolArg);
        subscribeToAapl();

        deliver(SecurityStatusDecoder.MESSAGE_TYPE, "f", "55=AAPL|326=17|625=2|");
        deliver(SecurityStatusDecoder.MESSAGE_TYPE, "f", "324=NEVER-ASKED|55=AAPL|326=21|");
        deliver(SecurityStatusDecoder.MESSAGE_TYPE, "f", "55=AAPL|326=2|325=N|");
        deliver(SecurityStatusDecoder.MESSAGE_TYPE, "f", "55=AAPL|326=3|325=Y|");

        assertThat(decodeFailures).hasValue(0);
        assertThat(all(TradingStatusEvent.class)).containsExactly(
                new TradingStatusEvent(1_000L, "AAPL", 17, "2"),
                new TradingStatusEvent(1_000L, "AAPL", 21, null),
                new TradingStatusEvent(1_000L, "AAPL", 3, null));
    }

    @ParameterizedTest
    @EnumSource(WireProtocol.class)
    void aStatusWithoutTradingStatusIsToldWithNone(final WireProtocol protocolArg) {
        onSession(protocolArg);
        subscribeToAapl();

        deliver(SecurityStatusDecoder.MESSAGE_TYPE, "f", "55=AAPL|");

        assertThat(all(TradingStatusEvent.class)).containsExactly(new TradingStatusEvent(1_000L, "AAPL", 0, null));
    }

    @Test
    void aStatusOnASessionNoConnectorOwnsIsDroppedUncounted() {
        onSession(WireProtocol.FIX_4_4);
        subscribeToAapl();
        final int before = mailbox.entries().size();

        deliverOn(UNKNOWN_SESSION_ID, SecurityStatusDecoder.MESSAGE_TYPE, "f", "55=AAPL|326=17|");

        assertThat(decodeFailures).hasValue(0);
        assertThat(mailbox.entries()).hasSize(before);
    }

    // ---- quote -------------------------------------------------------------

    @Test
    void aQuoteWithOnlyABidIsDeliveredWithTheBidAndItsSizeAndNoOffer() {
        onSession(WireProtocol.FIX_4_4);

        deliver(QuoteDecoder.MESSAGE_TYPE, "S", "131=123|117=Q1|55=AAPL|537=1|132=99|134=500|");

        assertThat(decodeFailures).hasValue(0);
        assertThat(all(QuoteEvent.class)).singleElement().satisfies(quote -> {
            assertThat(quote.bidPriceTicks()).isEqualTo(99L);
            assertThat(quote.bidSize()).isEqualTo(500L);
            assertThat(quote.offerPriceTicks()).isEqualTo(RfqEvent.NO_PRICE);
            assertThat(quote.offerSize()).isZero();
        });
    }

    // ---- helpers -----------------------------------------------------------

    /** A handler for a session in {@code protocolArg}, its connector ready; a FIX 5.0 SP2 session logged on. */
    private void onSession(final WireProtocol protocolArg) {
        protocol = protocolArg;
        mailbox = new CapturingMailboxSink();
        final StubSessionSender oe = new StubSessionSender("AGENT01.OE");
        md = new StubSessionSender("AGENT01.MD");
        connector = new ArtioMarketConnector(AGENT, new FakeKernelHandle(1_000L), mailbox, oe, md);
        connector.connect();
        oe.setLoggedOn(true);
        connector.onSessionStateChange(SessionRole.ORDER_ENTRY, true);
        md.setLoggedOn(true);
        connector.onSessionStateChange(SessionRole.MARKET_DATA, true);
        handler = new ArtioInboundSessionHandler(
                id -> id == SESSION_ID ? connector : null,
                id -> { },
                decodeFailures::incrementAndGet,
                new InboundSequence(),
                () -> { },
                TestPrices.UNIT,
                PriceGrid.OffTickListener.IGNORE,
                VenueClock.MACHINE,
                protocolArg);
        seq = 0;
        if (protocolArg == WireProtocol.FIX_5_0_SP2) {
            deliver(LogonDecoder.MESSAGE_TYPE, "A", "98=0|108=30|1137=9|");
        }
    }

    private MarketDataSubscriptionRequest subscribeToAapl() {
        final MarketDataSubscriptionRequest request =
                new MarketDataSubscriptionRequest(List.of("AAPL"), 1, true, false);
        connector.subscribe(request);
        return request;
    }

    private void deliver(final long packedMsgType, final String msgType, final String body) {
        deliverOn(SESSION_ID, packedMsgType, msgType, body);
    }

    private void deliverOn(final long sessionId, final long packedMsgType, final String msgType,
                           final String body) {
        final Session session = Mockito.mock(Session.class);
        Mockito.when(session.id()).thenReturn(sessionId);
        final String beginString = protocol == WireProtocol.FIX_5_0_SP2 ? "FIXT.1.1" : "FIX.4.4";
        final String message = "8=" + beginString + "|9=000|35=" + msgType + "|49=MARKET|56=AGENT01.MD|34=" + ++seq
                + "|52=20261119-12:00:00.000|" + body + "10=000|";
        final byte[] bytes = message.replace('|', '\u0001').getBytes(StandardCharsets.US_ASCII);
        handler.onMessage(new UnsafeBuffer(bytes), 0, bytes.length, 1, session, 0, packedMsgType, 0L, 0L,
                new OnMessageInfo().isValid(true));
    }

    private <T extends Event> List<T> all(final Class<T> type) {
        return mailbox.entries().stream()
                .map(CapturingMailboxSink.Enqueued::event)
                .filter(type::isInstance)
                .map(type::cast)
                .toList();
    }
}
