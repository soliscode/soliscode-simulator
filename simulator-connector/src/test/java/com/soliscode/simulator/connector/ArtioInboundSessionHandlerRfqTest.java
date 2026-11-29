/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.BusinessRejectEvent;
import com.soliscode.simulator.agent.api.Event;
import com.soliscode.simulator.agent.api.ExecutionReportEvent;
import com.soliscode.simulator.agent.api.QuoteEvent;
import com.soliscode.simulator.agent.api.QuoteId;
import com.soliscode.simulator.agent.api.QuoteReqId;
import com.soliscode.simulator.agent.api.QuoteRequestEvent;
import com.soliscode.simulator.agent.api.QuoteRequestRejectEvent;
import com.soliscode.simulator.agent.api.QuoteResponseEvent;
import com.soliscode.simulator.agent.api.QuoteStatusEvent;
import com.soliscode.simulator.agent.api.QuoteStatusReqId;
import com.soliscode.simulator.agent.api.RfqEvent;
import com.soliscode.simulator.agent.api.Side;
import com.soliscode.simulator.connector.artiogen.decoder.BusinessMessageRejectDecoder;
import com.soliscode.simulator.connector.artiogen.decoder.ExecutionReportDecoder;
import com.soliscode.simulator.connector.artiogen.decoder.QuoteDecoder;
import com.soliscode.simulator.connector.artiogen.decoder.QuoteRequestDecoder;
import com.soliscode.simulator.connector.artiogen.decoder.QuoteRequestRejectDecoder;
import com.soliscode.simulator.connector.artiogen.decoder.QuoteResponseDecoder;
import com.soliscode.simulator.connector.artiogen.decoder.QuoteStatusReportDecoder;

import uk.co.real_logic.artio.library.OnMessageInfo;
import uk.co.real_logic.artio.session.Session;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * RFQ over FIX 4.4 on the way in (T-0087, F-003 R-23, AC-51): each RFQ
 * message the market sends, and a business reject, delivered to the
 * agent as its event; a status without a {@code QuoteID} read leniently;
 * one without what the agent needs counted as undecodable; a resend
 * taken once; and an execution report with {@code OrdType} {@code D}
 * marked as an RFQ report.
 */
final class ArtioInboundSessionHandlerRfqTest {

    private static final AgentId AGENT = new AgentId("AGENT01");
    private static final long OE_SESSION_ID = 5L;
    private static final PriceGrid BOND = PriceGrid.of(Map.of("UST10Y", new BigDecimal("0.00390625")));

    private final AtomicInteger decodeFailures = new AtomicInteger();
    private final AtomicInteger duplicates = new AtomicInteger();
    private CapturingMailboxSink mailbox;
    private ArtioMarketConnector connector;
    private ArtioInboundSessionHandler handler;
    private Session session;
    private int seq;

    @BeforeEach
    void setUp() {
        mailbox = new CapturingMailboxSink();
        connector = new ArtioMarketConnector(AGENT, new FakeKernelHandle(1_000L),
                mailbox, new StubSessionSender("AGENT01.OE"), new StubSessionSender("AGENT01.MD"));
        handler = new ArtioInboundSessionHandler(
                id -> id == OE_SESSION_ID ? connector : null,
                id -> { },
                decodeFailures::incrementAndGet,
                new InboundSequence(),
                duplicates::incrementAndGet,
                BOND,
                (symbol, field, price, ticks) -> { });
        session = Mockito.mock(Session.class);
        Mockito.when(session.id()).thenReturn(OE_SESSION_ID);
    }

    @Test
    void anInvitationIsDeliveredWithTheMarketsIdAndTheRequest() {
        deliver(QuoteRequestDecoder.MESSAGE_TYPE, "R",
                "131=R17|146=1|55=UST10Y|54=1|38=5000000|537=1|126=20261102-15:00:30.000|60=20261102-15:00:00.000|");

        final QuoteRequestEvent e = only(QuoteRequestEvent.class);
        assertThat(e.request()).isEqualTo(new QuoteReqId("R17"));
        assertThat(e.instrument()).isEqualTo("UST10Y");
        assertThat(e.side()).isEqualTo(Side.BUY);
        assertThat(e.quantity()).isEqualTo(5_000_000L);
        assertThat(e.tradeable()).isTrue();
        assertThat(e.expireTime()).isEqualTo(Instant.parse("2026-11-02T15:00:30Z"));
        assertThat(e.isMustDeliver()).isTrue();
    }

    // ---- AC-73: the time left of an invitation's window (T-0129, R-31) --------

    @Test
    void anInvitationsWindowIsTheTimeLeftOnTheMarketsClock() {
        // The market's clock reads about 15:00:00 now: the window ends 30 s later on it, whatever the machine's time.
        onVenueClockAt(Instant.parse("2026-11-02T15:00:00Z"));
        deliver(QuoteRequestDecoder.MESSAGE_TYPE, "R",
                "131=R17|146=1|55=UST10Y|54=1|38=5000000|126=20261102-15:00:30.000|60=20261102-15:00:00.000|");

        final QuoteRequestEvent e = only(QuoteRequestEvent.class);
        assertThat(e.expireTime()).isEqualTo(Instant.parse("2026-11-02T15:00:30Z"));
        assertThat(e.windowNanos()).isBetween(29_000_000_000L, 30_000_000_000L);
    }

    @Test
    void aWindowAlreadyPastIsZero() {
        onVenueClockAt(Instant.parse("2026-11-02T15:01:00Z"));
        deliver(QuoteRequestDecoder.MESSAGE_TYPE, "R", "131=R17|146=1|55=UST10Y|54=1|38=1|126=20261102-15:00:30.000|");

        assertThat(only(QuoteRequestEvent.class).windowNanos()).isZero();
    }

    @Test
    void anInvitationWithoutExpireTimeOrWithOneUnreadableHasNoWindow() {
        onVenueClockAt(Instant.parse("2026-11-02T15:00:00Z"));
        deliver(QuoteRequestDecoder.MESSAGE_TYPE, "R", "131=R17|146=1|55=UST10Y|54=1|38=1|");
        deliver(QuoteRequestDecoder.MESSAGE_TYPE, "R", "131=R18|146=1|55=UST10Y|54=1|38=1|126=soon|");

        assertThat(all(QuoteRequestEvent.class)).extracting(QuoteRequestEvent::windowNanos)
                .containsExactly(RfqEvent.NO_WINDOW, RfqEvent.NO_WINDOW);
        assertThat(all(QuoteRequestEvent.class).get(1).expireTime()).isNull();
    }

    // ---- AC-59: lists (T-0119, R-26) -----------------------------------------

    @Test
    void anInvitationOfThreeLinesIsThreeEventsInOrderTiedByTheRequestsId() {
        deliver(QuoteRequestDecoder.MESSAGE_TYPE, "R", "131=L5|146=3|55=UST10Y|54=1|38=2000000|"
                + "126=20261102-15:00:30.000|55=UST2Y|54=2|38=1000000|55=UST30Y|54=1|38=3000000|537=0|");

        final List<QuoteRequestEvent> lines = all(QuoteRequestEvent.class);
        assertThat(lines).extracting(QuoteRequestEvent::instrument).containsExactly("UST10Y", "UST2Y", "UST30Y");
        assertThat(lines).extracting(QuoteRequestEvent::request).containsOnly(new QuoteReqId("L5"));
        assertThat(lines).extracting(QuoteRequestEvent::list).containsOnly("L5");
        assertThat(lines).extracting(QuoteRequestEvent::side).containsExactly(Side.BUY, Side.SELL, Side.BUY);
        assertThat(lines).extracting(QuoteRequestEvent::quantity).containsExactly(2_000_000L, 1_000_000L, 3_000_000L);
        assertThat(lines).extracting(QuoteRequestEvent::expireTime)
                .containsExactly(Instant.parse("2026-11-02T15:00:30Z"), null, null);
        assertThat(lines).extracting(QuoteRequestEvent::tradeable).containsExactly(true, true, false);
        assertThat(decodeFailures.get()).isZero();
    }

    @Test
    void anInvitationOfOneLineAfterOneOfThreeIsOneLine() {
        // Found in T-0119's run: Artio reuses its group decoders, and next() after this message's last entry
        // returned the second entry of the list before it.
        deliver(QuoteRequestDecoder.MESSAGE_TYPE, "R", "131=L5|146=3|55=UST10Y|54=1|38=2000000|"
                + "55=UST2Y|54=2|38=1000000|55=UST30Y|54=1|38=3000000|");
        deliver(QuoteRequestDecoder.MESSAGE_TYPE, "R", "131=R22|146=1|55=UST5Y|48=91282CHC8|22=1|54=1|38=1|");
        deliver(QuoteRequestRejectDecoder.MESSAGE_TYPE, "AG", "131=124|658=99|146=3|55=UST10Y|55=UST2Y|55=UST30Y|");
        deliver(QuoteRequestRejectDecoder.MESSAGE_TYPE, "AG", "131=125|658=1|146=1|55=UST5Y|");

        final List<QuoteRequestEvent> lines = all(QuoteRequestEvent.class);
        assertThat(lines).extracting(QuoteRequestEvent::instrument).containsExactly("UST10Y", "UST2Y", "UST30Y",
                "UST5Y");
        assertThat(lines.get(3).list()).isNull();
        assertThat(all(QuoteRequestRejectEvent.class).get(1).instruments()).containsExactly("UST5Y");
        assertThat(decodeFailures.get()).isZero();
    }

    @Test
    void anInvitationWithoutNoRelatedSymAfterOneWithEntriesIsCountedUndecodable() {
        deliver(QuoteRequestDecoder.MESSAGE_TYPE, "R", "131=L5|146=2|55=UST10Y|54=1|38=1|55=UST2Y|54=2|38=1|");
        deliver(QuoteRequestDecoder.MESSAGE_TYPE, "R", "131=R23|");

        assertThat(all(QuoteRequestEvent.class)).hasSize(2);
        assertThat(decodeFailures.get()).isEqualTo(1);
    }

    @Test
    void anInvitationOfOneEntryIsOnNoListWhateverItsRfqReqId() {
        // 644 is FIX 4.4's id of an RFQRequest subscription, which a market may put on every invitation.
        deliver(QuoteRequestDecoder.MESSAGE_TYPE, "R", "131=R21|644=L5|146=1|55=UST10Y|54=1|38=2000000|");
        deliver(QuoteRequestDecoder.MESSAGE_TYPE, "R", "131=R22|146=1|55=UST2Y|54=1|38=2000000|");

        final List<QuoteRequestEvent> lines = all(QuoteRequestEvent.class);
        assertThat(lines).extracting(QuoteRequestEvent::list).containsExactly(null, null);
    }

    @Test
    void anInvitationWithAnEntryWithoutSymbolDeliversNoLine() {
        deliver(QuoteRequestDecoder.MESSAGE_TYPE, "R", "131=L6|146=2|55=UST10Y|54=1|38=1|54=2|38=1|");

        assertThat(all(QuoteRequestEvent.class)).isEmpty();
        assertThat(decodeFailures.get()).isEqualTo(1);
    }

    @Test
    void aRefusalOfThreeLinesNamesTheThreeInOrderAndOneNamingNoneNamesNone() {
        deliver(QuoteRequestRejectDecoder.MESSAGE_TYPE, "AG",
                "131=124|658=99|146=3|55=UST10Y|55=UST2Y|55=UST10Y|58=Instrument UST10Y is on lines 1 and 3|");
        deliver(QuoteRequestRejectDecoder.MESSAGE_TYPE, "AG", "131=125|658=3|");

        final List<QuoteRequestRejectEvent> refusals = all(QuoteRequestRejectEvent.class);
        assertThat(refusals.get(0).instruments()).containsExactly("UST10Y", "UST2Y", "UST10Y");
        assertThat(refusals.get(0).instrument()).isEqualTo("UST10Y");
        assertThat(refusals.get(1).instruments()).isEmpty();
        assertThat(refusals.get(1).instrument()).isNull();
    }

    @Test
    void aTwoWayIndicativeInvitationWithHiddenSizeHasNoSideNoQuantityAndIsNotTradeable() {
        deliver(QuoteRequestDecoder.MESSAGE_TYPE, "R", "131=R18|146=1|55=UST10Y|537=0|");

        final QuoteRequestEvent e = only(QuoteRequestEvent.class);
        assertThat(e.side()).isNull();
        assertThat(e.quantity()).isZero();
        assertThat(e.tradeable()).isFalse();
        assertThat(e.expireTime()).isNull();
    }

    @Test
    void aQuoteShownIsDeliveredInTicks() {
        deliver(QuoteDecoder.MESSAGE_TYPE, "S",
                "131=123|117=Q4|55=UST10Y|537=1|133=99.515625|135=5000000|62=20261102-15:00:30.000|");

        final QuoteEvent e = only(QuoteEvent.class);
        assertThat(e.request()).isEqualTo(new QuoteReqId("123"));
        assertThat(e.quote()).isEqualTo(new QuoteId("Q4"));
        assertThat(e.offerPriceTicks()).isEqualTo(25_476L);
        assertThat(e.offerSize()).isEqualTo(5_000_000L);
        assertThat(e.bidPriceTicks()).isEqualTo(RfqEvent.NO_PRICE);
        assertThat(e.priceFor(Side.BUY)).isEqualTo(25_476L);
        assertThat(e.priceFor(Side.SELL)).isEqualTo(RfqEvent.NO_PRICE);
        assertThat(e.validUntil()).isEqualTo(Instant.parse("2026-11-02T15:00:30Z"));
    }

    // ---- AC-62: the dealer of a quote (T-0122, R-27) ----------------------------

    @Test
    void aQuoteNamesItsDealerByTheEntryWithRoleThirtyFive() {
        deliver(QuoteDecoder.MESSAGE_TYPE, "S", "131=123|117=Q5|453=2|448=21|447=D|452=13|448=12|447=D|452=35|"
                + "55=UST10Y|537=1|133=99.515625|135=5000000|");

        assertThat(only(QuoteEvent.class).dealer()).isEqualTo("12");
    }

    @Test
    void aQuoteWithoutPartiesOrWithoutRoleThirtyFiveNamesNoDealer() {
        deliver(QuoteDecoder.MESSAGE_TYPE, "S", "131=123|117=Q6|55=UST10Y|537=1|133=99.515625|135=5000000|");
        deliver(QuoteDecoder.MESSAGE_TYPE, "S", "131=123|117=Q7|453=1|448=21|447=D|452=13|"
                + "55=UST10Y|537=1|133=99.515625|135=5000000|");

        assertThat(all(QuoteEvent.class)).extracting(QuoteEvent::dealer).containsExactly(null, null);
    }

    @Test
    void anEntryWithoutARoleIsSkippedAndTheQuoteStillDelivered() {
        deliver(QuoteDecoder.MESSAGE_TYPE, "S", "131=123|117=Q8|453=2|448=21|447=D|448=12|447=D|452=35|"
                + "55=UST10Y|537=1|133=99.515625|135=5000000|");

        assertThat(only(QuoteEvent.class).dealer()).isEqualTo("12");
    }

    @Test
    void aQuoteWithoutPartiesAfterOneWithThemNamesNoDealer() {
        deliver(QuoteDecoder.MESSAGE_TYPE, "S", "131=123|117=Q9|453=1|448=12|447=D|452=35|"
                + "55=UST10Y|537=1|133=99.515625|135=5000000|");
        deliver(QuoteDecoder.MESSAGE_TYPE, "S", "131=123|117=Q10|55=UST10Y|537=1|133=99.515625|135=5000000|");

        assertThat(all(QuoteEvent.class)).extracting(QuoteEvent::dealer).containsExactly("12", null);
    }

    @Test
    void aStatusOfAQuoteAndAStatusOfTheWholeRequestAreBothDelivered() {
        deliver(QuoteStatusReportDecoder.MESSAGE_TYPE, "AI", "131=123|117=Q4|55=UST10Y|297=6|");
        // FIX 4.4 requires 117; the market project's venue leaves it off to speak of the whole request.
        deliver(QuoteStatusReportDecoder.MESSAGE_TYPE, "AI", "131=123|55=UST10Y|297=7|58=No quotes|");

        final List<QuoteStatusEvent> statuses = all(QuoteStatusEvent.class);
        assertThat(statuses).hasSize(2);
        assertThat(statuses.get(0).quote()).isEqualTo(new QuoteId("Q4"));
        assertThat(statuses.get(0).status()).isEqualTo(QuoteStatusEvent.Status.REMOVED_FROM_MARKET);
        assertThat(statuses.get(1).quote()).isNull();
        assertThat(statuses.get(1).request()).isEqualTo(new QuoteReqId("123"));
        assertThat(statuses.get(1).status()).isEqualTo(QuoteStatusEvent.Status.EXPIRED);
        assertThat(statuses.get(1).text()).isEqualTo("No quotes");
        assertThat(decodeFailures.get()).isZero();
    }

    // ---- AC-53 (T-0131): an answer to a QuoteStatusRequest ----------------

    @Test
    void anAnswerCarriesItsStatusRequestIdItsPricesInTicksItsTypeAndItsLife() {
        deliver(QuoteStatusReportDecoder.MESSAGE_TYPE, "AI", "649=S9|131=123|117=Q4|55=UST10Y|537=1|"
                + "133=99.5|135=5000000|62=20261102-15:00:30.000|297=0|");

        final QuoteStatusEvent e = only(QuoteStatusEvent.class);
        assertThat(e.statusRequest()).isEqualTo(new QuoteStatusReqId("S9"));
        assertThat(e.status()).isEqualTo(QuoteStatusEvent.Status.ACCEPTED);
        assertThat(e.offerPriceTicks()).isEqualTo(25_472L);
        assertThat(e.offerSize()).isEqualTo(5_000_000L);
        assertThat(e.bidPriceTicks()).isEqualTo(RfqEvent.NO_PRICE);
        assertThat(e.bidSize()).isZero();
        assertThat(e.hasPrice()).isTrue();
        assertThat(e.tradeable()).isTrue();
        assertThat(e.validUntil()).isEqualTo(Instant.parse("2026-11-02T15:00:30Z"));
        assertThat(decodeFailures.get()).isZero();
    }

    @Test
    void aSizeOrPriceThatCannotBeReadIsTakenAsAbsentAndTheReportStillDelivered() {
        // A fractional size, and a price for an instrument with no tick: neither readable (R-24, "Malformed").
        deliver(QuoteStatusReportDecoder.MESSAGE_TYPE, "AI",
                "131=123|117=Q4|55=NOTICK|132=99|134=5000000.5|297=1|");

        final QuoteStatusEvent e = only(QuoteStatusEvent.class);
        assertThat(e.status()).isEqualTo(QuoteStatusEvent.Status.CANCELED_FOR_SYMBOL);
        assertThat(e.quote()).isEqualTo(new QuoteId("Q4"));
        assertThat(e.instrument()).isEqualTo("NOTICK");
        assertThat(e.bidPriceTicks()).isEqualTo(RfqEvent.NO_PRICE);
        assertThat(e.bidSize()).isZero();
        assertThat(e.hasPrice()).isFalse();
        assertThat(decodeFailures.get()).isZero();
    }

    @Test
    void aReportSentUnaskedHasNoStatusRequestIdNoPricesAndIsTradeable() {
        deliver(QuoteStatusReportDecoder.MESSAGE_TYPE, "AI", "131=123|117=Q4|55=UST10Y|297=6|");

        final QuoteStatusEvent e = only(QuoteStatusEvent.class);
        assertThat(e.statusRequest()).isNull();
        assertThat(e.hasPrice()).isFalse();
        assertThat(e.tradeable()).isTrue();
        assertThat(e.validUntil()).isNull();
    }

    @Test
    void anIndicativeQuoteInAnAnswerIsNotTradeableAndAPassReadsAsPass() {
        deliver(QuoteStatusReportDecoder.MESSAGE_TYPE, "AI", "649=S9|131=123|117=Q5|55=UST10Y|537=0|132=99|"
                + "134=1000000|297=0|");
        deliver(QuoteStatusReportDecoder.MESSAGE_TYPE, "AI", "649=S9|131=R7|117=R7|55=UST10Y|297=11|");

        final List<QuoteStatusEvent> statuses = all(QuoteStatusEvent.class);
        assertThat(statuses.get(0).tradeable()).isFalse();
        assertThat(statuses.get(0).bidPriceTicks()).isEqualTo(25_344L);
        assertThat(statuses.get(1).status()).isEqualTo(QuoteStatusEvent.Status.PASS);
        assertThat(statuses.get(1).statusCode()).isEqualTo(11);
    }

    @Test
    void aStatusFixDoesNotEnumerateKeepsItsNumber() {
        deliver(QuoteStatusReportDecoder.MESSAGE_TYPE, "AI", "131=123|117=Q4|55=UST10Y|297=10|");

        final QuoteStatusEvent e = only(QuoteStatusEvent.class);
        assertThat(e.status()).isEqualTo(QuoteStatusEvent.Status.OTHER);
        assertThat(e.statusCode()).isEqualTo(10);
    }

    @Test
    void aRefusedRequestIsDeliveredWithItsReason() {
        deliver(QuoteRequestRejectDecoder.MESSAGE_TYPE, "AG", "131=123|658=1|146=1|55=NOPE|58=Unknown symbol|");

        final QuoteRequestRejectEvent e = only(QuoteRequestRejectEvent.class);
        assertThat(e.request()).isEqualTo(new QuoteReqId("123"));
        assertThat(e.reason()).isEqualTo(1);
        assertThat(e.instrument()).isEqualTo("NOPE");
        assertThat(e.text()).isEqualTo("Unknown symbol");
    }

    @Test
    void aRefusalWithoutAReasonHasReasonZero() {
        deliver(QuoteRequestRejectDecoder.MESSAGE_TYPE, "AG", "131=123|");

        assertThat(only(QuoteRequestRejectEvent.class).reason()).isZero();
    }

    @Test
    void aDealerIsToldTheOutcomeByItsQuoteAndQuoteReqIdIsNotRead() {
        deliver(QuoteResponseDecoder.MESSAGE_TYPE, "AJ", "693=R1-N1|131=R17|117=789|694=5|55=UST10Y|44=99.5|");
        deliver(QuoteResponseDecoder.MESSAGE_TYPE, "AJ", "693=R1-N2|694=3|55=UST10Y|");

        final List<QuoteResponseEvent> outcomes = all(QuoteResponseEvent.class);
        assertThat(outcomes).hasSize(2);
        assertThat(outcomes.get(0).quote()).isEqualTo(new QuoteId("789"));
        assertThat(outcomes.get(0).responseType()).isEqualTo(QuoteResponseEvent.ResponseType.DONE_AWAY);
        assertThat(outcomes.get(0).priceTicks()).isEqualTo(25_472L);
        assertThat(outcomes.get(1).quote()).isNull();
        assertThat(outcomes.get(1).responseType()).isEqualTo(QuoteResponseEvent.ResponseType.EXPIRED);
        assertThat(outcomes.get(1).priceTicks()).isEqualTo(RfqEvent.NO_PRICE);
    }

    @Test
    void aBusinessRejectIsDelivered() {
        deliver(BusinessMessageRejectDecoder.MESSAGE_TYPE, "j", "45=3|372=AJ|379=456|380=6|58=Not authorized|");

        final BusinessRejectEvent e = only(BusinessRejectEvent.class);
        assertThat(e.refMsgType()).isEqualTo("AJ");
        assertThat(e.refId()).isEqualTo("456");
        assertThat(e.reason()).isEqualTo(6);
        assertThat(e.text()).isEqualTo("Not authorized");
        assertThat(e.isMustDeliver()).isTrue();
    }

    @Test
    void anRfqMessageWithoutWhatTheAgentNeedsIsCountedAndLaterOnesStillArrive() {
        deliver(QuoteRequestDecoder.MESSAGE_TYPE, "R", "146=1|55=UST10Y|54=1|38=1|");
        deliver(QuoteDecoder.MESSAGE_TYPE, "S", "131=123|117=Q4|55=UST10Y|");
        deliver(QuoteDecoder.MESSAGE_TYPE, "S", "117=Q5|55=UST10Y|133=99.5|");
        deliver(QuoteStatusReportDecoder.MESSAGE_TYPE, "AI", "131=123|117=Q4|55=UST10Y|");
        deliver(QuoteResponseDecoder.MESSAGE_TYPE, "AJ", "693=R1-N1|117=789|55=UST10Y|");
        assertThat(decodeFailures.get()).isEqualTo(5);
        assertThat(mailbox.entries()).isEmpty();

        deliver(QuoteDecoder.MESSAGE_TYPE, "S", "131=123|117=Q6|55=UST10Y|133=99.5|");
        assertThat(only(QuoteEvent.class).quote()).isEqualTo(new QuoteId("Q6"));
    }

    @Test
    void anRfqMessageResentAfterItWasTakenInIsNotDeliveredAgain() {
        final String body = "131=123|117=Q4|55=UST10Y|133=99.5|";
        deliverAt(QuoteDecoder.MESSAGE_TYPE, "S", body, 3, false);
        deliverAt(QuoteDecoder.MESSAGE_TYPE, "S", body, 3, true);

        assertThat(all(QuoteEvent.class)).hasSize(1);
        assertThat(duplicates.get()).isEqualTo(1);
    }

    @Test
    void anExecutionReportPreviouslyQuotedIsMarkedAndAnOrdersIsNot() {
        deliver(ExecutionReportDecoder.MESSAGE_TYPE, "8",
                "37=R1-1|11=456|17=R1-E1|150=F|39=2|40=D|55=UST10Y|54=1|38=5000000|151=0|14=5000000|32=5000000|"
                        + "31=99.5|6=99.5|");
        deliver(ExecutionReportDecoder.MESSAGE_TYPE, "8",
                "37=O1|11=457|17=E2|150=0|39=0|40=2|55=UST10Y|54=1|38=1|151=1|14=0|6=0|");
        deliver(ExecutionReportDecoder.MESSAGE_TYPE, "8",
                "37=O2|11=458|17=E3|150=0|39=0|55=UST10Y|54=1|38=1|151=1|14=0|6=0|");

        final List<ExecutionReportEvent> reports = all(ExecutionReportEvent.class);
        assertThat(reports).extracting(ExecutionReportEvent::previouslyQuoted).containsExactly(true, false, false);
        assertThat(reports.get(0).lastPriceTicks()).isEqualTo(25_472L);
    }

    // ---- AC-68: counters (T-0121, R-29) ------------------------------------

    @Test
    void aCounterReachesTheDealerWithItsPriceSideSizeAndId() {
        deliver(QuoteResponseDecoder.MESSAGE_TYPE, "AJ",
                "693=V42|117=789|694=2|55=UST10Y|54=1|38=5000000|44=99.5|58=Counter|");
        deliver(QuoteResponseDecoder.MESSAGE_TYPE, "AJ", "693=V43|117=790|694=2|55=UST10Y|44=99.5|");

        final List<QuoteResponseEvent> counters = all(QuoteResponseEvent.class);
        assertThat(counters).hasSize(2);
        final QuoteResponseEvent first = counters.get(0);
        assertThat(first.responseType()).isEqualTo(QuoteResponseEvent.ResponseType.COUNTER);
        assertThat(first.quote()).isEqualTo(new QuoteId("789"));
        assertThat(first.priceTicks()).isEqualTo(25_472L);
        assertThat(first.side()).isEqualTo(Side.BUY);
        assertThat(first.quantity()).isEqualTo(5_000_000L);
        assertThat(first.responseId()).isEqualTo("V42");
        // Without a side or a size (a hidden size, the quote's whole): none, from this message, not the last.
        assertThat(counters.get(1).side()).isNull();
        assertThat(counters.get(1).quantity()).isZero();
        assertThat(counters.get(1).responseId()).isEqualTo("V43");
    }

    @Test
    void aCounterWithASideOrSizeThatCannotBeReadIsDeliveredWithoutIt() {
        deliver(QuoteResponseDecoder.MESSAGE_TYPE, "AJ", "693=V44|117=789|694=2|55=UST10Y|54=7|38=2.5|44=99.5|");

        final QuoteResponseEvent e = only(QuoteResponseEvent.class);
        assertThat(e.side()).isNull();
        assertThat(e.quantity()).isZero();
        assertThat(e.priceTicks()).isEqualTo(25_472L);
        assertThat(decodeFailures.get()).isZero();
    }

    @Test
    void aReQuoteOfTypeCounterIsTradeableAndNamesTheCounterAndTheNextQuoteDoesNot() {
        deliver(QuoteDecoder.MESSAGE_TYPE, "S", "131=123|117=Q20|693=V42|55=UST10Y|537=3|133=99.5|135=5000000|");
        deliver(QuoteDecoder.MESSAGE_TYPE, "S", "131=123|117=Q21|55=UST10Y|537=0|133=99.5|135=5000000|");

        final List<QuoteEvent> quotes = all(QuoteEvent.class);
        assertThat(quotes).extracting(QuoteEvent::counter).containsExactly("V42", null);
        assertThat(quotes).extracting(QuoteEvent::tradeable).containsExactly(true, false);
    }

    @Test
    void aStatusAboutACounterCarriesItsId() {
        deliver(QuoteStatusReportDecoder.MESSAGE_TYPE, "AI",
                "131=123|117=Q20|693=V42|55=UST10Y|297=0|58=Counter declined: the quote stands|");
        deliver(QuoteStatusReportDecoder.MESSAGE_TYPE, "AI", "131=123|117=Q20|55=UST10Y|297=0|");

        assertThat(all(QuoteStatusEvent.class)).extracting(QuoteStatusEvent::responseId)
                .containsExactly("V42", null);
    }

    // ---- AC-70: what a losing dealer is told (T-0123, R-30) -----------------

    @Test
    void aCoverWithThePriceTradedAndATradedAwayWithoutReachTheDealerAsSent() {
        deliver(QuoteResponseDecoder.MESSAGE_TYPE, "AJ", "693=V50|117=789|694=4|55=UST10Y|54=1|44=99.5|58=Cover|");
        deliver(QuoteResponseDecoder.MESSAGE_TYPE, "AJ", "693=V51|117=790|694=5|55=UST10Y|58=Done away|");
        // BidPx and OfferPx, FIX 4.4 fields of the message that no venue sends on a notice, are not taken for it.
        deliver(QuoteResponseDecoder.MESSAGE_TYPE, "AJ", "693=V52|117=791|694=5|55=UST10Y|132=99.5|133=99.75|");

        final List<QuoteResponseEvent> notices = all(QuoteResponseEvent.class);
        assertThat(notices).hasSize(3);
        final QuoteResponseEvent cover = notices.get(0);
        assertThat(cover.responseType()).isEqualTo(QuoteResponseEvent.ResponseType.COVER);
        assertThat(cover.responseCode()).isEqualTo(4);
        assertThat(cover.quote()).isEqualTo(new QuoteId("789"));
        assertThat(cover.priceTicks()).isEqualTo(25_472L);
        assertThat(cover.side()).isEqualTo(Side.BUY);
        final QuoteResponseEvent away = notices.get(1);
        assertThat(away.responseType()).isEqualTo(QuoteResponseEvent.ResponseType.DONE_AWAY);
        assertThat(away.quote()).isEqualTo(new QuoteId("790"));
        assertThat(away.priceTicks()).isEqualTo(RfqEvent.NO_PRICE);
        assertThat(away.side()).isNull();
        assertThat(notices.get(2).priceTicks()).isEqualTo(RfqEvent.NO_PRICE);
        assertThat(decodeFailures.get()).isZero();
    }

    /** The handler again, on a market's clock that reads {@code venueNow} now (an offset {@link VenueClock}). */
    private void onVenueClockAt(final Instant venueNow) {
        final VenueClock clock = VenueClock.offset(Duration.between(Instant.now(), venueNow));
        handler = new ArtioInboundSessionHandler(
                id -> id == OE_SESSION_ID ? connector : null,
                id -> { },
                decodeFailures::incrementAndGet,
                new InboundSequence(),
                duplicates::incrementAndGet,
                BOND,
                (symbol, field, price, ticks) -> { },
                clock);
    }

    private void deliver(final long messageType, final String msgType, final String body) {
        deliverAt(messageType, msgType, body, ++seq, false);
    }

    private void deliverAt(final long messageType, final String msgType, final String body, final int msgSeqNum,
                           final boolean possDup) {
        seq = Math.max(seq, msgSeqNum);
        final String message = "8=FIX.4.4|9=000|35=" + msgType + "|49=MARKET|56=AGENT01.OE|34=" + msgSeqNum + "|"
                + (possDup ? "43=Y|" : "") + "52=20261102-15:00:00.000|" + body + "10=000|";
        final byte[] bytes = message.replace('|', '\u0001').getBytes(StandardCharsets.US_ASCII);
        handler.onMessage(new UnsafeBuffer(bytes), 0, bytes.length, 1, session, 0, messageType, 0L, 0L,
                new OnMessageInfo().isValid(true));
    }

    private <T extends Event> List<T> all(final Class<T> type) {
        return mailbox.entries().stream()
                .map(CapturingMailboxSink.Enqueued::event)
                .filter(type::isInstance)
                .map(type::cast)
                .toList();
    }

    private <T extends Event> T only(final Class<T> type) {
        final List<T> events = all(type);
        assertThat(events).hasSize(1);
        assertThat(mailbox.entries()).hasSize(1);
        return events.get(0);
    }
}
