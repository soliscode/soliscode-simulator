package com.soliscode.simulator.connector;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.ClOrdId;
import com.soliscode.simulator.agent.api.ConnectorNotReadyException;
import com.soliscode.simulator.agent.api.DealerQuote;
import com.soliscode.simulator.agent.api.MarketConnectorState;
import com.soliscode.simulator.agent.api.Order;
import com.soliscode.simulator.agent.api.OrderType;
import com.soliscode.simulator.agent.api.QuoteAcceptance;
import com.soliscode.simulator.agent.api.QuoteId;
import com.soliscode.simulator.agent.api.QuoteReqId;
import com.soliscode.simulator.agent.api.RfqRequest;
import com.soliscode.simulator.agent.api.Side;
import com.soliscode.simulator.agent.api.TimeInForce;
import com.soliscode.simulator.connector.codec.builder.QuoteCancelEncoder;
import com.soliscode.simulator.connector.codec.builder.QuoteEncoder;
import com.soliscode.simulator.connector.codec.builder.QuoteRequestEncoder;
import com.soliscode.simulator.connector.codec.builder.QuoteRequestRejectEncoder;
import com.soliscode.simulator.connector.codec.builder.QuoteResponseEncoder;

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
    private static final PriceGrid BOND = PriceGrid.of(Map.of("UST10Y", new BigDecimal("0.00390625")));

    private StubSessionSender orderEntry;
    private StubSessionSender marketData;
    private ArtioMarketConnector connector;

    @BeforeEach
    void setUp() {
        orderEntry = new StubSessionSender("AGENT01.OE");
        marketData = new StubSessionSender("AGENT01.MD");
        connector = new ArtioMarketConnector(AGENT, new FakeKernelHandle(1_000L), new CapturingMailboxSink(),
                orderEntry, marketData);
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
    }

    // ---- AC-50: on the wire -----------------------------------------------

    @Test
    void aQuoteRequestCarriesOneEntryWithTheSymbolSideQuantityAndTime() {
        final QuoteRequestEncoder encoder = new QuoteRequestEncoder();
        ArtioSessionSender.populateQuoteRequest(encoder, new FixOutboundMessage.QuoteRequest(
                new QuoteReqId("123"), "UST10Y", Side.SELL, 5_000_000L), now());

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
                new QuoteId("789"), "UST10Y", Side.BUY, 25_476L, 5_000_000L), now(), BOND);

        final String wire = wire(encoder);
        assertThat(wire).contains("|35=S|", "|131=R5|", "|117=789|", "|55=UST10Y|", "|537=1|", "|133=99.515625|",
                "|135=5000000|");
        assertThat(wire).doesNotContain("|132=", "|134=");
    }

    @Test
    void aQuoteToASellerIsABid() {
        final QuoteEncoder encoder = new QuoteEncoder();
        ArtioSessionSender.populateQuote(encoder, new FixOutboundMessage.Quote(new QuoteReqId("R5"),
                new QuoteId("790"), "UST10Y", Side.SELL, 25_472L, 1_000_000L), now(), BOND);

        final String wire = wire(encoder);
        assertThat(wire).contains("|132=99.5|", "|134=1000000|");
        assertThat(wire).doesNotContain("|133=", "|135=");
    }

    @Test
    void aQuoteForAnInstrumentWithoutATickIsRefused() {
        assertThatThrownBy(() -> ArtioSessionSender.populateQuote(new QuoteEncoder(), new FixOutboundMessage.Quote(
                new QuoteReqId("R5"), new QuoteId("1"), "IBM", Side.BUY, 1L, 1L), now(), BOND))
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

    private static byte[] now() {
        return ArtioSessionSender.fixTimestamp(Instant.parse("2026-11-02T15:00:00Z"));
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
