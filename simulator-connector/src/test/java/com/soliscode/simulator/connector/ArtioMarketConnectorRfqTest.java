/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.ClOrdId;
import com.soliscode.simulator.agent.api.ConnectorNotReadyException;
import com.soliscode.simulator.agent.api.DealerQuote;
import com.soliscode.simulator.agent.api.MailboxSink;
import com.soliscode.simulator.agent.api.MarketConnectorState;
import com.soliscode.simulator.agent.api.Order;
import com.soliscode.simulator.agent.api.OrderType;
import com.soliscode.simulator.agent.api.QuoteAcceptance;
import com.soliscode.simulator.agent.api.QuoteCounter;
import com.soliscode.simulator.agent.api.QuoteId;
import com.soliscode.simulator.agent.api.QuoteReqId;
import com.soliscode.simulator.agent.api.QuoteStatusReqId;
import com.soliscode.simulator.agent.api.RfqEvent;
import com.soliscode.simulator.agent.api.RfqRequest;
import com.soliscode.simulator.agent.api.SessionStateEvent;
import com.soliscode.simulator.agent.api.Side;
import com.soliscode.simulator.agent.api.TimeInForce;
import com.soliscode.simulator.connector.artiogen.builder.QuoteCancelEncoder;
import com.soliscode.simulator.connector.artiogen.builder.QuoteEncoder;
import com.soliscode.simulator.connector.artiogen.builder.QuoteRequestEncoder;
import com.soliscode.simulator.connector.artiogen.builder.QuoteRequestRejectEncoder;
import com.soliscode.simulator.connector.artiogen.builder.QuoteResponseEncoder;
import com.soliscode.simulator.connector.artiogen.builder.QuoteStatusRequestEncoder;

import uk.co.real_logic.artio.builder.Encoder;
import uk.co.real_logic.artio.util.MutableAsciiBuffer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * RFQ over FIX 4.4 on the way out (T-0087, F-003 R-23, AC-49, AC-50):
 * what each of the connector's six RFQ methods sends, the ids it gives
 * them, and each message as it goes on the wire, as the standard
 * dictionary has it.
 */
final class ArtioMarketConnectorRfqTest {

    private static final AgentId AGENT = new AgentId("AGENT01");
    private static final int BUFFER_BYTES = 4096;
    private static final Instant NOW = Instant.parse("2026-11-02T15:00:00Z");
    private static final PriceGrid BOND = PriceGrid.of(Map.of("UST10Y", new BigDecimal("0.00390625")));

    private StubSessionSender orderEntry;
    private StubSessionSender marketData;
    private ArtioMarketConnector connector;
    private CapturingMailboxSink mailbox;

    @BeforeEach
    void setUp() {
        orderEntry = new StubSessionSender("AGENT01.OE");
        marketData = new StubSessionSender("AGENT01.MD");
        mailbox = new CapturingMailboxSink();
        connector = new ArtioMarketConnector(AGENT, new FakeKernelHandle(1_000L), mailbox, orderEntry, marketData);
        connector.connect();
        orderEntry.setLoggedOn(true);
        connector.onSessionStateChange(SessionRole.ORDER_ENTRY, true);
        marketData.setLoggedOn(true);
        connector.onSessionStateChange(SessionRole.MARKET_DATA, true);
        assertThat(connector.state()).isEqualTo(MarketConnectorState.READY);
    }

    // ---- AC-49: what is sent, on which session, under which id ------------

    @Test
    void eachRfqMethodSendsOneMessageOnTheOrderEntrySession() {
        final QuoteReqId request = connector.requestQuote(new RfqRequest("UST10Y", Side.BUY, 5_000_000L));
        final ClOrdId acceptance = connector.acceptQuote(
                new QuoteAcceptance(new QuoteId("Q7"), "UST10Y", Side.BUY, 5_000_000L));
        connector.passQuote(new QuoteId("Q8"), "UST10Y");
        final QuoteId quote = connector.sendQuote(
                new DealerQuote(new QuoteReqId("R3"), "UST10Y", Side.SELL, 25_400L, 5_000_000L));
        connector.withdrawQuote(new QuoteReqId("R3"), quote, "UST10Y");
        connector.declineRequest(new QuoteReqId("R4"), "UST10Y");

        final List<FixOutboundMessage> sent = orderEntry.sent();
        assertThat(sent).hasSize(6);
        assertThat(marketData.sent()).isEmpty();
        assertThat(sent.get(0)).isEqualTo(new FixOutboundMessage.QuoteRequest(request, "UST10Y", Side.BUY,
                5_000_000L));
        assertThat(sent.get(1)).isEqualTo(new FixOutboundMessage.QuoteResponse(acceptance.value(), new QuoteId("Q7"),
                FixOutboundMessage.QuoteResponse.HIT_LIFT, "UST10Y", Side.BUY, 5_000_000L));
        assertThat(sent.get(2)).isInstanceOfSatisfying(FixOutboundMessage.QuoteResponse.class, pass -> {
            assertThat(pass.quote()).isEqualTo(new QuoteId("Q8"));
            assertThat(pass.responseType()).isEqualTo(FixOutboundMessage.QuoteResponse.PASS);
            assertThat(pass.side()).isNull();
        });
        assertThat(sent.get(3)).isEqualTo(new FixOutboundMessage.Quote(new QuoteReqId("R3"), quote, "UST10Y",
                Side.SELL, 25_400L, 5_000_000L));
        assertThat(sent.get(4)).isEqualTo(new FixOutboundMessage.QuoteCancel(new QuoteReqId("R3"), quote, "UST10Y"));
        assertThat(sent.get(5)).isEqualTo(new FixOutboundMessage.QuoteRequestReject(new QuoteReqId("R4"),
                "UST10Y"));
    }

    @Test
    void rfqIdsComeFromTheClOrdIdSourceSoNoneRepeatsAnotherIdTheSessionSent() {
        final Set<String> ids = new HashSet<>();
        ids.add(connector.submit(new Order("UST10Y", Side.BUY, OrderType.LIMIT, TimeInForce.DAY, 1, 1, null))
                .value());
        ids.add(connector.requestQuote(new RfqRequest("UST10Y", Side.BUY, 1L)).value());
        ids.add(connector.acceptQuote(new QuoteAcceptance(new QuoteId("Q1"), "UST10Y", Side.BUY, 1L)).value());
        ids.add(connector.sendQuote(new DealerQuote(new QuoteReqId("R1"), "UST10Y", Side.BUY, 1L, 1L)).value());
        connector.passQuote(new QuoteId("Q2"), "UST10Y");
        ids.add(((FixOutboundMessage.QuoteResponse) orderEntry.sent().get(orderEntry.sent().size() - 1))
                .quoteRespId());

        assertThat(ids).hasSize(5).allSatisfy(id -> assertThat(id).hasSize(18).containsOnlyDigits());
    }

    @Test
    void eachRfqMethodRefusesWhenNotReadyAndSendsNothing() {
        orderEntry.setLoggedOn(false);
        connector.onSessionStateChange(SessionRole.ORDER_ENTRY, false);
        assertThat(connector.state()).isNotEqualTo(MarketConnectorState.READY);

        assertRefusedAll();
        assertThat(orderEntry.sent()).isEmpty();
    }

    @Test
    void eachRfqMethodRefusesUnderBackPressure() {
        orderEntry.setAccepts(false);

        assertRefusedAll();
    }

    private void assertRefusedAll() {
        assertThatThrownBy(() -> connector.requestQuote(new RfqRequest("UST10Y", Side.BUY, 1L)))
                .isInstanceOf(ConnectorNotReadyException.class);
        assertThatThrownBy(() -> connector.acceptQuote(new QuoteAcceptance(new QuoteId("Q"), "UST10Y", Side.BUY,
                1L))).isInstanceOf(ConnectorNotReadyException.class);
        assertThatThrownBy(() -> connector.passQuote(new QuoteId("Q"), "UST10Y"))
                .isInstanceOf(ConnectorNotReadyException.class);
        assertThatThrownBy(() -> connector.sendQuote(new DealerQuote(new QuoteReqId("R"), "UST10Y", Side.BUY, 1L,
                1L))).isInstanceOf(ConnectorNotReadyException.class);
        assertThatThrownBy(() -> connector.withdrawQuote(new QuoteReqId("R"), new QuoteId("Q"), "UST10Y"))
                .isInstanceOf(ConnectorNotReadyException.class);
        assertThatThrownBy(() -> connector.declineRequest(new QuoteReqId("R"), "UST10Y"))
                .isInstanceOf(ConnectorNotReadyException.class);
        assertThatThrownBy(() -> connector.requestQuoteStatus("UST10Y"))
                .isInstanceOf(ConnectorNotReadyException.class);
        assertThatThrownBy(() -> connector.counterQuote(new QuoteCounter(new QuoteId("Q"), "UST10Y", Side.BUY, 1L,
                1L))).isInstanceOf(ConnectorNotReadyException.class);
        assertThatThrownBy(() -> connector.acceptCounter(new QuoteId("Q"), "UST10Y", 1L))
                .isInstanceOf(ConnectorNotReadyException.class);
        assertThatThrownBy(() -> connector.declineCounter(new QuoteId("Q"), "UST10Y"))
                .isInstanceOf(ConnectorNotReadyException.class);
    }

    // ---- AC-53 (T-0131): the status request -------------------------------

    @Test
    void aStatusRequestGoesOnOrderEntryUnderAnIdThatRepeatsNoOtherAndNamesTheInstrumentOnly() {
        final QuoteReqId request = connector.requestQuote(new RfqRequest("UST10Y", Side.BUY, 1L));
        final QuoteStatusReqId status = connector.requestQuoteStatus("UST10Y");

        assertThat(status.value()).hasSize(18).containsOnlyDigits().isNotEqualTo(request.value());
        assertThat(marketData.sent()).isEmpty();
        assertThat(orderEntry.sent()).last()
                .isEqualTo(new FixOutboundMessage.QuoteStatusRequest(status, "UST10Y"));
    }

    @Test
    void aStatusRequestOnTheWireIsASnapshotForTheSymbolWithNoQuoteId() {
        final QuoteStatusRequestEncoder encoder = new QuoteStatusRequestEncoder();
        ArtioSessionSender.populateQuoteStatusRequest(encoder, new FixOutboundMessage.QuoteStatusRequest(
                new QuoteStatusReqId("S1"), "UST10Y"));

        final String wire = wire(encoder);
        assertThat(wire).contains("|35=a|", "|649=S1|", "|55=UST10Y|", "|263=0|");
        assertThat(wire).doesNotContain("|117=");
    }

    // ---- AC-54 (T-0131): which session came back, and a drop on purpose --

    @Test
    void theReadyAfterADropOfOrderEntrySaysSoAndTheFirstReadyDoesNot() {
        assertThat(lastState().orderEntryReconnected()).isFalse();

        orderEntry.setLoggedOn(false);
        connector.onSessionStateChange(SessionRole.ORDER_ENTRY, false);
        orderEntry.setLoggedOn(true);
        connector.onSessionStateChange(SessionRole.ORDER_ENTRY, true);

        assertThat(connector.state()).isEqualTo(MarketConnectorState.READY);
        assertThat(lastState().newState()).isEqualTo("READY");
        assertThat(lastState().orderEntryReconnected()).isTrue();
    }

    @Test
    void theReadyAfterADropOfMarketDataAloneDoesNotSayOrderEntryCameBack() {
        marketData.setLoggedOn(false);
        connector.onSessionStateChange(SessionRole.MARKET_DATA, false);
        marketData.setLoggedOn(true);
        connector.onSessionStateChange(SessionRole.MARKET_DATA, true);

        assertThat(lastState().newState()).isEqualTo("READY");
        assertThat(lastState().orderEntryReconnected()).isFalse();
    }

    @Test
    void inSharedModeTheOneSessionComingBackSaysOrderEntryCameBack() {
        final StubSessionSender shared = new StubSessionSender("AGENT02");
        final CapturingMailboxSink sharedMailbox = new CapturingMailboxSink();
        final ArtioMarketConnector c = new ArtioMarketConnector(AGENT, new FakeKernelHandle(1_000L), sharedMailbox,
                shared);
        c.connect();
        shared.setLoggedOn(true);
        c.onSessionStateChange(SessionRole.ORDER_ENTRY, true);
        assertThat(c.state()).isEqualTo(MarketConnectorState.READY);

        shared.setLoggedOn(false);
        c.onSessionStateChange(SessionRole.ORDER_ENTRY, false);
        shared.setLoggedOn(true);
        c.onSessionStateChange(SessionRole.ORDER_ENTRY, true);

        assertThat(lastState(sharedMailbox).orderEntryReconnected()).isTrue();
    }

    @Test
    void aDropOnPurposeDisconnectsEachSessionWithoutALogoutOnlyWhenReady() {
        assertThat(connector.dropConnection()).isTrue();

        assertThat(orderEntry.disconnectRequests()).isEqualTo(1);
        assertThat(marketData.disconnectRequests()).isEqualTo(1);
        assertThat(orderEntry.logoutRequests()).isZero();
        assertThat(marketData.logoutRequests()).isZero();

        connector.onSessionStateChange(SessionRole.ORDER_ENTRY, false);
        connector.onSessionStateChange(SessionRole.MARKET_DATA, false);
        assertThat(connector.state()).isEqualTo(MarketConnectorState.DEGRADED);
        assertThat(connector.dropConnection()).isFalse();
        assertThat(orderEntry.disconnectRequests()).isEqualTo(1);
    }

    @Test
    void aChangeOfStateOnAnotherThreadWaitsForTheReadyToBeToldWithItsFlag() throws InterruptedException {
        final StubSessionSender oe = new StubSessionSender("AGENT03.OE");
        final StubSessionSender md = new StubSessionSender("AGENT03.MD");
        final List<SessionStateEvent> told = new CopyOnWriteArrayList<>();
        final AtomicBoolean blockedWhileTelling = new AtomicBoolean();
        final AtomicReference<@Nullable Thread> other = new AtomicReference<>();
        final AtomicReference<@Nullable ArtioMarketConnector> self = new AtomicReference<>();
        final MailboxSink sink = (target, event) -> {
            if (!(event instanceof SessionStateEvent e)) {
                return;
            }
            told.add(e);
            final ArtioMarketConnector c = self.get();
            if (c != null && e.orderEntryReconnected() && other.get() == null) {
                // While the READY is being told, market data drops on another thread (another library's poll).
                final Thread t = new Thread(() -> {
                    md.setLoggedOn(false);
                    c.onSessionStateChange(SessionRole.MARKET_DATA, false);
                });
                other.set(t);
                t.start();
                try {
                    t.join(200L);
                } catch (final InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
                blockedWhileTelling.set(t.isAlive());
            }
        };
        final ArtioMarketConnector c = new ArtioMarketConnector(AGENT, new FakeKernelHandle(1_000L), sink, oe, md);
        self.set(c);
        c.connect();
        oe.setLoggedOn(true);
        c.onSessionStateChange(SessionRole.ORDER_ENTRY, true);
        md.setLoggedOn(true);
        c.onSessionStateChange(SessionRole.MARKET_DATA, true);
        oe.setLoggedOn(false);
        c.onSessionStateChange(SessionRole.ORDER_ENTRY, false);
        oe.setLoggedOn(true);
        c.onSessionStateChange(SessionRole.ORDER_ENTRY, true);
        final Thread t = Objects.requireNonNull(other.get(), "the READY after the drop was told");
        t.join(10_000L);

        assertThat(blockedWhileTelling).as("the other change waits for the READY to be told").isTrue();
        assertThat(told).extracting(SessionStateEvent::newState)
                .containsExactly("CONNECTING", "READY", "DEGRADED", "READY", "DEGRADED");
        assertThat(told.get(3).orderEntryReconnected()).as("the flag goes with its READY").isTrue();
        assertThat(c.state()).isEqualTo(MarketConnectorState.DEGRADED);
    }

    private SessionStateEvent lastState() {
        return lastState(mailbox);
    }

    private static SessionStateEvent lastState(final CapturingMailboxSink sink) {
        return sink.entries().stream()
                .map(CapturingMailboxSink.Enqueued::event)
                .filter(SessionStateEvent.class::isInstance)
                .map(SessionStateEvent.class::cast)
                .reduce((first, second) -> second)
                .orElseThrow();
    }

    // ---- AC-58: lists (T-0119, R-26) -----------------------------------------

    @Test
    void aListIsOneQuoteRequestWithItsLinesInOrderUnderOneNewId() {
        final QuoteReqId single = connector.requestQuote(new RfqRequest("UST10Y", Side.BUY, 5_000_000L));
        final List<RfqRequest> lines = List.of(new RfqRequest("UST10Y", Side.BUY, 2_000_000L),
                new RfqRequest("UST2Y", Side.SELL, 1_000_000L), new RfqRequest("UST30Y", Side.BUY, 3_000_000L));

        final QuoteReqId list = connector.requestQuoteList(lines);

        assertThat(list).isNotEqualTo(single);
        assertThat(orderEntry.sent()).hasSize(2);
        assertThat(orderEntry.sent().get(1)).isEqualTo(new FixOutboundMessage.QuoteRequest(list, lines));
        assertThat(marketData.sent()).isEmpty();
    }

    @Test
    void aListOfOneLineOrWithAnInstrumentTwiceIsRefusedBeforeAnythingIsSent() {
        assertThatThrownBy(() -> connector.requestQuoteList(List.of(new RfqRequest("UST10Y", Side.BUY, 1L))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> connector.requestQuoteList(List.of(new RfqRequest("UST10Y", Side.BUY, 1L),
                new RfqRequest("UST10Y", Side.SELL, 1L)))).isInstanceOf(IllegalArgumentException.class);
        assertThat(orderEntry.sent()).isEmpty();
    }

    @Test
    void aListIsRefusedWhenNotReady() {
        orderEntry.setLoggedOn(false);
        connector.onSessionStateChange(SessionRole.ORDER_ENTRY, false);

        assertThatThrownBy(() -> connector.requestQuoteList(List.of(new RfqRequest("UST10Y", Side.BUY, 1L),
                new RfqRequest("UST2Y", Side.BUY, 1L)))).isInstanceOf(ConnectorNotReadyException.class);
        assertThat(orderEntry.sent()).isEmpty();
    }

    @Test
    void aListCarriesAnEntryPerLineEachBeginningWithItsSymbol() {
        final QuoteRequestEncoder encoder = new QuoteRequestEncoder();
        ArtioSessionSender.populateQuoteRequest(encoder, new FixOutboundMessage.QuoteRequest(new QuoteReqId("124"),
                List.of(new RfqRequest("UST10Y", Side.BUY, 2_000_000L),
                        new RfqRequest("UST2Y", Side.SELL, 1_000_000L))), NOW);

        final String wire = wire(encoder);
        assertThat(wire).contains("|35=R|", "|131=124|", "|146=2|55=UST10Y|", "|54=1|", "|38=2000000|");
        final int second = wire.indexOf("|55=UST2Y|");
        assertThat(second).as("the second entry, after the first's fields").isGreaterThan(wire.indexOf("|38=2000000|"));
        assertThat(wire.substring(second)).contains("|54=2|", "|38=1000000|", "|60=");
        assertThat(wire.indexOf("|60=")).as("the first entry's time, in the first entry")
                .isLessThan(second).isGreaterThan(wire.indexOf("|146=2|"));
        assertThat(wire).doesNotContain("|126=", "|644=", "|453=");
    }

    // ---- AC-61: named dealers (T-0122, R-27) ---------------------------------

    @Test
    void aRequestNamingDealersCarriesTheirPartiesInItsEntryAfterTheTime() {
        final QuoteRequestEncoder encoder = new QuoteRequestEncoder();
        ArtioSessionSender.populateQuoteRequest(encoder, new FixOutboundMessage.QuoteRequest(new QuoteReqId("125"),
                List.of(new RfqRequest("UST10Y", Side.BUY, 2_000_000L, List.of("12", "14")))), NOW);

        final String wire = wire(encoder);
        assertThat(wire).contains("|146=1|55=UST10Y|", "|453=2|448=12|447=D|452=35|448=14|447=D|452=35|");
        assertThat(wire.indexOf("|453=2|")).as("after the entry's time").isGreaterThan(wire.indexOf("|60="));
    }

    @Test
    void aListNamesItsDealersOnEveryLine() {
        final QuoteRequestEncoder encoder = new QuoteRequestEncoder();
        final List<String> dealers = List.of("3", "7");
        ArtioSessionSender.populateQuoteRequest(encoder, new FixOutboundMessage.QuoteRequest(new QuoteReqId("126"),
                List.of(new RfqRequest("UST10Y", Side.BUY, 2_000_000L, dealers),
                        new RfqRequest("UST2Y", Side.SELL, 1_000_000L, dealers))), NOW);

        final String wire = wire(encoder);
        final String parties = "|453=2|448=3|447=D|452=35|448=7|447=D|452=35|";
        final int second = wire.indexOf("|55=UST2Y|");
        assertThat(wire.substring(0, second + 1)).contains(parties);
        assertThat(wire.substring(second)).contains(parties);
    }

    @Test
    void requestQuoteSendsTheDealersItIsGiven() {
        final RfqRequest named = new RfqRequest("UST10Y", Side.BUY, 5_000_000L, List.of("12", "14"));

        final QuoteReqId id = connector.requestQuote(named);

        assertThat(orderEntry.sent()).containsExactly(new FixOutboundMessage.QuoteRequest(id, List.of(named)));
    }

    @Test
    void aRequestNamingNoneAfterOneNamingSomeCarriesNoParties() {
        final QuoteRequestEncoder encoder = new QuoteRequestEncoder();
        ArtioSessionSender.populateQuoteRequest(encoder, new FixOutboundMessage.QuoteRequest(new QuoteReqId("127"),
                List.of(new RfqRequest("UST10Y", Side.BUY, 2_000_000L, List.of("12")))), NOW);
        ArtioSessionSender.populateQuoteRequest(encoder, new FixOutboundMessage.QuoteRequest(new QuoteReqId("128"),
                "UST10Y", Side.BUY, 2_000_000L), NOW);

        assertThat(wire(encoder)).contains("|131=128|").doesNotContain("|453=", "|448=");
    }

    @Test
    void aRequestWithADealerRepeatedOrBlankIsRefusedWhenMade() {
        assertThatThrownBy(() -> new RfqRequest("UST10Y", Side.BUY, 1L, List.of("12", "12")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RfqRequest("UST10Y", Side.BUY, 1L, List.of(" ")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // ---- AC-50: on the wire -----------------------------------------------

    @Test
    void aQuoteRequestCarriesOneEntryWithTheSymbolSideQuantityAndTime() {
        final QuoteRequestEncoder encoder = new QuoteRequestEncoder();
        ArtioSessionSender.populateQuoteRequest(encoder, new FixOutboundMessage.QuoteRequest(
                new QuoteReqId("123"), "UST10Y", Side.SELL, 5_000_000L), NOW);

        final String wire = wire(encoder);
        assertThat(wire).contains("|35=R|", "|131=123|", "|146=1|55=UST10Y|", "|54=2|", "|38=5000000|", "|60=");
        assertThat(wire.indexOf("|60=")).isGreaterThan(wire.indexOf("|146=1|"));
        assertThat(wire).doesNotContain("|537=", "|126=", "|453=");
    }

    @Test
    void anAcceptanceNamesTheQuoteAndCarriesNoQuoteReqId() {
        final QuoteResponseEncoder encoder = new QuoteResponseEncoder();
        ArtioSessionSender.populateQuoteResponse(encoder, new FixOutboundMessage.QuoteResponse("456",
                new QuoteId("Q9"), FixOutboundMessage.QuoteResponse.HIT_LIFT, "UST10Y", Side.BUY, 5_000_000L), now());

        final String wire = wire(encoder);
        assertThat(wire).contains("|35=AJ|", "|693=456|", "|117=Q9|", "|694=1|", "|54=1|", "|38=5000000|",
                "|55=UST10Y|", "|60=");
        assertThat(wire).doesNotContain("|131=");
    }

    @Test
    void aPassNamesTheQuoteWithNoSideOrQuantity() {
        final QuoteResponseEncoder encoder = new QuoteResponseEncoder();
        ArtioSessionSender.populateQuoteResponse(encoder, new FixOutboundMessage.QuoteResponse("457",
                new QuoteId("Q9"), FixOutboundMessage.QuoteResponse.PASS, "UST10Y", null, 0L), now());

        final String wire = wire(encoder);
        assertThat(wire).contains("|35=AJ|", "|693=457|", "|117=Q9|", "|694=6|", "|55=UST10Y|");
        assertThat(wire).doesNotContain("|131=", "|54=", "|38=");
    }

    @Test
    void aQuoteToABuyerIsAnOfferOnTheTick() {
        final QuoteEncoder encoder = new QuoteEncoder();
        ArtioSessionSender.populateQuote(encoder, new FixOutboundMessage.Quote(new QuoteReqId("R5"),
                new QuoteId("789"), "UST10Y", Side.BUY, 25_476L, 5_000_000L), NOW, BOND);

        final String wire = wire(encoder);
        assertThat(wire).contains("|35=S|", "|131=R5|", "|117=789|", "|55=UST10Y|", "|537=1|", "|133=99.515625|",
                "|135=5000000|");
        assertThat(wire).doesNotContain("|132=", "|134=");
    }

    @Test
    void aQuoteToASellerIsABid() {
        final QuoteEncoder encoder = new QuoteEncoder();
        ArtioSessionSender.populateQuote(encoder, new FixOutboundMessage.Quote(new QuoteReqId("R5"),
                new QuoteId("790"), "UST10Y", Side.SELL, 25_472L, 1_000_000L), NOW, BOND);

        final String wire = wire(encoder);
        assertThat(wire).contains("|132=99.5|", "|134=1000000|");
        assertThat(wire).doesNotContain("|133=", "|135=");
    }

    @Test
    void aQuoteForAnInstrumentWithoutATickIsRefused() {
        assertThatThrownBy(() -> ArtioSessionSender.populateQuote(new QuoteEncoder(), new FixOutboundMessage.Quote(
                new QuoteReqId("R5"), new QuoteId("1"), "IBM", Side.BUY, 1L, 1L), NOW, BOND))
                .isInstanceOf(PriceGrid.UnpricedException.class);
    }

    @Test
    void aWithdrawalNamesTheRequestAndTheQuote() {
        final QuoteCancelEncoder encoder = new QuoteCancelEncoder();
        ArtioSessionSender.populateQuoteCancel(encoder, new FixOutboundMessage.QuoteCancel(new QuoteReqId("R5"),
                new QuoteId("789"), "UST10Y"));

        assertThat(wire(encoder)).contains("|35=Z|", "|131=R5|", "|117=789|", "|298=1|", "|295=1|55=UST10Y|");
    }

    @Test
    void aDeclineIsAPassWithTheInstrument() {
        final QuoteRequestRejectEncoder encoder = new QuoteRequestRejectEncoder();
        ArtioSessionSender.populateQuoteRequestReject(encoder, new FixOutboundMessage.QuoteRequestReject(
                new QuoteReqId("R6"), "UST10Y"), now());

        assertThat(wire(encoder)).contains("|35=AG|", "|131=R6|", "|658=10|", "|146=1|55=UST10Y|");
    }

    // ---- AC-64, AC-65: two-way (T-0124, R-28) -------------------------------

    @Test
    void aTwoWayRequestHasNoSideAndIsOtherwiseAsAOneWayOne() {
        final QuoteRequestEncoder encoder = new QuoteRequestEncoder();
        ArtioSessionSender.populateQuoteRequest(encoder, new FixOutboundMessage.QuoteRequest(new QuoteReqId("130"),
                List.of(RfqRequest.twoWay("UST10Y", 2_000_000L, List.of("12")))), NOW);

        final String wire = wire(encoder);
        assertThat(wire).contains("|35=R|", "|131=130|", "|146=1|55=UST10Y|", "|38=2000000|", "|60=",
                "|453=1|448=12|447=D|452=35|");
        assertThat(wire).doesNotContain("|54=");
    }

    @Test
    void aListMayHoldATwoWayLineBesideAOneWayOne() {
        final QuoteRequestEncoder encoder = new QuoteRequestEncoder();
        ArtioSessionSender.populateQuoteRequest(encoder, new FixOutboundMessage.QuoteRequest(new QuoteReqId("131"),
                List.of(RfqRequest.twoWay("UST10Y", 2_000_000L, List.of()),
                        new RfqRequest("UST2Y", Side.SELL, 1_000_000L))), NOW);

        final String wire = wire(encoder);
        final int second = wire.indexOf("|55=UST2Y|");
        assertThat(wire.substring(0, second)).contains("|55=UST10Y|", "|38=2000000|").doesNotContain("|54=");
        assertThat(wire.substring(second)).contains("|54=2|", "|38=1000000|");
    }

    @Test
    void aTwoWayQuoteHasBothSidesOnTheTickAndNoSide() {
        connector.sendQuote(DealerQuote.twoWay(new QuoteReqId("R7"), "UST10Y", 25_472L, 25_476L, 2_000_000L));
        final FixOutboundMessage.Quote sent = (FixOutboundMessage.Quote) orderEntry.sent().get(
                orderEntry.sent().size() - 1);
        assertThat(sent.bidPriceTicks()).isEqualTo(25_472L);
        assertThat(sent.offerPriceTicks()).isEqualTo(25_476L);

        final QuoteEncoder encoder = new QuoteEncoder();
        ArtioSessionSender.populateQuote(encoder, sent, NOW, BOND);
        final String wire = wire(encoder);
        assertThat(wire).contains("|35=S|", "|131=R7|", "|55=UST10Y|", "|537=1|", "|132=99.5|", "|134=2000000|",
                "|133=99.515625|", "|135=2000000|");
        assertThat(wire).doesNotContain("|54=");
    }

    @Test
    void aDealerQuoteIsCheckedForItsSides() {
        final QuoteReqId r = new QuoteReqId("R8");
        assertThatThrownBy(() -> DealerQuote.twoWay(r, "UST10Y", 25_476L, 25_476L, 1L))
                .as("the bid at the offer").isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> DealerQuote.twoWay(r, "UST10Y", 0L, 25_476L, 1L))
                .as("a bid below a tick").isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DealerQuote(r, "UST10Y", Side.BUY, 25_472L, 25_476L, 1L))
                .as("a one-way quote with a price on the other side").isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DealerQuote(r, "UST10Y", Side.SELL, RfqEvent.NO_PRICE, 25_476L, 1L))
                .as("a one-way quote with none on its own").isInstanceOf(IllegalArgumentException.class);
        assertThat(new DealerQuote(r, "UST10Y", Side.SELL, 25_472L, 1L).priceFor(Side.SELL)).isEqualTo(25_472L);
        assertThatThrownBy(() -> DealerQuote.twoWay(r, "UST10Y", 1L, 2L, 1L).priceTicks())
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void anAcceptanceOfATwoWayQuoteNamesTheSideTakenAndTheSize() {
        connector.acceptQuote(new QuoteAcceptance(new QuoteId("Q11"), "UST10Y", Side.SELL, 2_000_000L));
        final FixOutboundMessage.QuoteResponse sent = (FixOutboundMessage.QuoteResponse) orderEntry.sent().get(
                orderEntry.sent().size() - 1);

        final QuoteResponseEncoder encoder = new QuoteResponseEncoder();
        ArtioSessionSender.populateQuoteResponse(encoder, sent, now());
        assertThat(wire(encoder)).contains("|117=Q11|", "|694=1|", "|54=2|", "|38=2000000|");
    }

    // ---- AC-67: counters (T-0121, R-29) ------------------------------------

    @Test
    void aCounterNamesTheQuoteShownWithTheSideSizeAndPriceOnTheTick() {
        final ClOrdId id = connector.counterQuote(new QuoteCounter(new QuoteId("Q12"), "UST10Y", Side.BUY,
                5_000_000L, 25_476L));
        final FixOutboundMessage.QuoteResponse sent = (FixOutboundMessage.QuoteResponse) orderEntry.sent().get(
                orderEntry.sent().size() - 1);
        assertThat(sent).isEqualTo(new FixOutboundMessage.QuoteResponse(id.value(), new QuoteId("Q12"),
                FixOutboundMessage.QuoteResponse.COUNTER, "UST10Y", Side.BUY, 5_000_000L, 25_476L));
        assertThat(id.value()).hasSize(18).containsOnlyDigits();
        assertThat(marketData.sent()).isEmpty();

        final QuoteResponseEncoder encoder = new QuoteResponseEncoder();
        ArtioSessionSender.populateQuoteResponse(encoder, sent, now(), BOND);
        final String wire = wire(encoder);
        assertThat(wire).contains("|35=AJ|", "|693=" + id.value() + "|", "|117=Q12|", "|694=2|", "|54=1|",
                "|38=5000000|", "|44=99.515625|", "|55=UST10Y|", "|60=");
        assertThat(wire).doesNotContain("|131=", "|132=", "|133=");
    }

    @Test
    void aDealerAcceptsACounterOnItsOwnQuoteAtItsPriceWithNoSideOrSize() {
        final ClOrdId id = connector.acceptCounter(new QuoteId("790"), "UST10Y", 25_474L);
        final FixOutboundMessage.QuoteResponse sent = (FixOutboundMessage.QuoteResponse) orderEntry.sent().get(
                orderEntry.sent().size() - 1);

        final QuoteResponseEncoder encoder = new QuoteResponseEncoder();
        ArtioSessionSender.populateQuoteResponse(encoder, sent, now(), BOND);
        final String wire = wire(encoder);
        assertThat(wire).contains("|693=" + id.value() + "|", "|117=790|", "|694=1|", "|44=99.5078125|",
                "|55=UST10Y|");
        assertThat(wire).doesNotContain("|54=", "|38=", "|131=");
    }

    @Test
    void aDealerDeclinesACounterByPassingOnItsOwnQuote() {
        connector.declineCounter(new QuoteId("790"), "UST10Y");
        final FixOutboundMessage.QuoteResponse sent = (FixOutboundMessage.QuoteResponse) orderEntry.sent().get(
                orderEntry.sent().size() - 1);

        final QuoteResponseEncoder encoder = new QuoteResponseEncoder();
        ArtioSessionSender.populateQuoteResponse(encoder, sent, now(), BOND);
        final String wire = wire(encoder);
        assertThat(wire).contains("|117=790|", "|694=6|", "|55=UST10Y|");
        assertThat(wire).doesNotContain("|44=", "|54=", "|38=");
    }

    @Test
    void aReQuoteNamesTheCounterAndIsQuoteTypeCounterAndTheNextQuoteDoesNot() {
        final DealerQuote reQuote = new DealerQuote(new QuoteReqId("R9"), "UST10Y", Side.BUY, 25_475L, 5_000_000L)
                .answering("V42");
        connector.sendQuote(reQuote);
        connector.sendQuote(new DealerQuote(new QuoteReqId("R9"), "UST10Y", Side.BUY, 25_476L, 5_000_000L));
        final List<FixOutboundMessage> sent = orderEntry.sent();
        final FixOutboundMessage.Quote first = (FixOutboundMessage.Quote) sent.get(sent.size() - 2);
        final FixOutboundMessage.Quote second = (FixOutboundMessage.Quote) sent.get(sent.size() - 1);
        assertThat(first.counter()).isEqualTo("V42");
        assertThat(second.counter()).isNull();

        // One encoder for both, as the sender has: the second must carry nothing of the first's counter.
        final QuoteEncoder encoder = new QuoteEncoder();
        ArtioSessionSender.populateQuote(encoder, first, NOW, BOND);
        assertThat(wire(encoder)).contains("|537=3|", "|693=V42|", "|133=99.51171875|");
        ArtioSessionSender.populateQuote(encoder, second, NOW, BOND);
        assertThat(wire(encoder)).contains("|537=1|").doesNotContain("|693=");
    }

    @Test
    void aCounterOrAnAcceptOfOneForAnInstrumentWithoutATickIsRefusedAndAPassIsNot() {
        assertThatThrownBy(() -> ArtioSessionSender.populateQuoteResponse(new QuoteResponseEncoder(),
                new FixOutboundMessage.QuoteResponse("1", new QuoteId("Q"), FixOutboundMessage.QuoteResponse.COUNTER,
                        "IBM", Side.BUY, 1L, 100L), now(), BOND))
                .isInstanceOf(PriceGrid.UnpricedException.class);
        final QuoteResponseEncoder encoder = new QuoteResponseEncoder();
        ArtioSessionSender.populateQuoteResponse(encoder, new FixOutboundMessage.QuoteResponse("2", new QuoteId("Q"),
                FixOutboundMessage.QuoteResponse.PASS, "IBM", null, 0L), now(), BOND);
        assertThat(wire(encoder)).contains("|694=6|", "|55=IBM|");
    }

    @Test
    void aCounterIsCheckedWhenMade() {
        final QuoteId q = new QuoteId("Q");
        assertThatThrownBy(() -> new QuoteCounter(q, "UST10Y", Side.SELL_SHORT, 1L, 1L))
                .as("a side other than buy or sell").isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new QuoteCounter(q, "UST10Y", Side.BUY, 0L, 1L))
                .as("no size").isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new QuoteCounter(q, "UST10Y", Side.BUY, 1L, 0L))
                .as("a price below a tick").isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> connector.acceptCounter(q, "UST10Y", 0L))
                .as("an accept below a tick").isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DealerQuote(new QuoteReqId("R"), "UST10Y", Side.BUY, 1L, 1L).answering(" "))
                .as("a blank counter id").isInstanceOf(IllegalArgumentException.class);
    }

    private static byte[] now() {
        return ArtioSessionSender.fixTimestamp(NOW);
    }

    // ---- AC-72: timers (T-0129, R-31) --------------------------------------

    @Test
    void aRequestWithAWindowCarriesExpireTimeItsTransactTimePlusTheWindow() {
        final QuoteRequestEncoder encoder = new QuoteRequestEncoder();
        ArtioSessionSender.populateQuoteRequest(encoder, new FixOutboundMessage.QuoteRequest(new QuoteReqId("140"),
                List.of(new RfqRequest("UST10Y", Side.BUY, 5_000_000L).withWindow(5_250_000_000L))), NOW);

        final String wire = wire(encoder);
        assertThat(wire).contains("|38=5000000|126=20261102-15:00:05.250|60=20261102-15:00:00.000|");
    }

    @Test
    void eachLineOfAListCarriesItsOwnWindowAndALineWithoutOneNone() {
        final QuoteRequestEncoder encoder = new QuoteRequestEncoder();
        ArtioSessionSender.populateQuoteRequest(encoder, new FixOutboundMessage.QuoteRequest(new QuoteReqId("141"),
                List.of(new RfqRequest("UST10Y", Side.BUY, 1L).withWindow(30_000_000_000L),
                        new RfqRequest("UST2Y", Side.SELL, 1L))), NOW);

        final String wire = wire(encoder);
        final int second = wire.indexOf("|55=UST2Y|");
        assertThat(wire.substring(0, second)).contains("|126=20261102-15:00:30.000|");
        assertThat(wire.substring(second)).doesNotContain("|126=");
    }

    @Test
    void theWindowIsWrittenOnTheMarketsClockAndToTheMillisecond() {
        // A market whose clock is nine hours behind: the times are its own, and the window is cut to the millisecond.
        final Instant at = VenueClock.offset(Duration.ofHours(-9)).at(NOW).truncatedTo(ChronoUnit.MILLIS);
        final QuoteRequestEncoder encoder = new QuoteRequestEncoder();
        ArtioSessionSender.populateQuoteRequest(encoder, new FixOutboundMessage.QuoteRequest(new QuoteReqId("142"),
                List.of(new RfqRequest("UST10Y", Side.BUY, 1L).withWindow(1_500_999L))), at);

        assertThat(wire(encoder)).contains("|126=20261102-06:00:00.001|60=20261102-06:00:00.000|");
    }

    @Test
    void aQuoteWithALifeCarriesValidUntilTimeOneWayTwoWayAndAReQuote() {
        final QuoteEncoder oneWay = new QuoteEncoder();
        ArtioSessionSender.populateQuote(oneWay, new FixOutboundMessage.Quote(new QuoteReqId("R5"), new QuoteId("791"),
                "UST10Y", RfqEvent.NO_PRICE, 25_476L, 5_000_000L, null, 8_000_000_000L), NOW, BOND);
        final QuoteEncoder twoWay = new QuoteEncoder();
        ArtioSessionSender.populateQuote(twoWay, new FixOutboundMessage.Quote(new QuoteReqId("R5"), new QuoteId("792"),
                "UST10Y", 25_470L, 25_476L, 5_000_000L, null, 3_000_000_000L), NOW, BOND);
        final QuoteEncoder requote = new QuoteEncoder();
        ArtioSessionSender.populateQuote(requote, new FixOutboundMessage.Quote(new QuoteReqId("R5"),
                new QuoteId("793"), "UST10Y", RfqEvent.NO_PRICE, 25_475L, 5_000_000L, "C1", 1_000_000_000L), NOW,
                BOND);

        assertThat(wire(oneWay)).contains("|62=20261102-15:00:08.000|");
        assertThat(wire(twoWay)).contains("|62=20261102-15:00:03.000|", "|132=", "|133=");
        assertThat(wire(requote)).contains("|62=20261102-15:00:01.000|", "|537=3|", "|693=C1|");
    }

    @Test
    void aRequestOrQuoteWithoutATimerCarriesNone() {
        final QuoteRequestEncoder request = new QuoteRequestEncoder();
        ArtioSessionSender.populateQuoteRequest(request, new FixOutboundMessage.QuoteRequest(new QuoteReqId("143"),
                "UST10Y", Side.BUY, 1L), NOW);
        final QuoteEncoder quote = new QuoteEncoder();
        ArtioSessionSender.populateQuote(quote, new FixOutboundMessage.Quote(new QuoteReqId("R5"), new QuoteId("794"),
                "UST10Y", Side.BUY, 25_476L, 1L), NOW, BOND);

        assertThat(wire(request)).doesNotContain("|126=");
        assertThat(wire(quote)).doesNotContain("|62=");
    }

    @Test
    void theConnectorPassesTheWindowAndTheLifeOn() {
        final QuoteReqId request = connector.requestQuote(
                new RfqRequest("UST10Y", Side.BUY, 1L).withWindow(4_000_000_000L));
        connector.sendQuote(new DealerQuote(new QuoteReqId("R3"), "UST10Y", Side.SELL, 25_400L, 1L)
                .withLife(2_000_000_000L));

        assertThat(orderEntry.sent()).hasSize(2);
        assertThat(orderEntry.sent().get(0)).isInstanceOfSatisfying(FixOutboundMessage.QuoteRequest.class, q -> {
            assertThat(q.request()).isEqualTo(request);
            assertThat(q.lines()).extracting(RfqRequest::windowNanos).containsExactly(4_000_000_000L);
        });
        assertThat(orderEntry.sent().get(1)).isInstanceOfSatisfying(FixOutboundMessage.Quote.class,
                q -> assertThat(q.lifeNanos()).isEqualTo(2_000_000_000L));
    }

    @Test
    void aNegativeWindowOrLifeIsRefused() {
        assertThatThrownBy(() -> new RfqRequest("UST10Y", Side.BUY, 1L).withWindow(-1L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DealerQuote(new QuoteReqId("R3"), "UST10Y", Side.SELL, 1L, 1L).withLife(-1L))
                .isInstanceOf(IllegalArgumentException.class);
    }
    private static String wire(final Encoder encoder) {
        try {
            final Object header = encoder.getClass().getMethod("header").invoke(encoder);
            header.getClass().getMethod("senderCompID", CharSequence.class).invoke(header, "TEST-SENDER");
            header.getClass().getMethod("targetCompID", CharSequence.class).invoke(header, "TEST-TARGET");
            header.getClass().getMethod("msgSeqNum", int.class).invoke(header, 1);
            header.getClass().getMethod("sendingTime", byte[].class)
                    .invoke(header, "20261102-15:00:00.000".getBytes(StandardCharsets.US_ASCII));
        } catch (final ReflectiveOperationException e) {
            throw new IllegalStateException("header", e);
        }
        final MutableAsciiBuffer buffer = new MutableAsciiBuffer(new byte[BUFFER_BYTES]);
        final long result = encoder.encode(buffer, 0);
        return buffer.getAscii(Encoder.offset(result), Encoder.length(result)).replace('\u0001', '|');
    }
}
