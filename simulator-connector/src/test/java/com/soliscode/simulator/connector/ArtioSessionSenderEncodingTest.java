/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import com.soliscode.simulator.agent.api.ClOrdId;
import com.soliscode.simulator.agent.api.OrderType;
import com.soliscode.simulator.agent.api.Side;
import com.soliscode.simulator.agent.api.TimeInForce;
import com.soliscode.simulator.connector.artiogen.builder.MarketDataRequestEncoder;
import com.soliscode.simulator.connector.artiogen.builder.NewOrderSingleEncoder;
import com.soliscode.simulator.connector.artiogen.builder.OrderCancelReplaceRequestEncoder;
import com.soliscode.simulator.connector.artiogen.builder.OrderCancelRequestEncoder;
import com.soliscode.simulator.connector.artiogen.builder.SecurityStatusRequestEncoder;
import com.soliscode.simulator.connector.artiogen.decoder.MarketDataRequestDecoder;
import com.soliscode.simulator.connector.artiogen.decoder.NewOrderSingleDecoder;
import com.soliscode.simulator.connector.artiogen.decoder.OrderCancelReplaceRequestDecoder;
import com.soliscode.simulator.connector.artiogen.decoder.OrderCancelRequestDecoder;

import uk.co.real_logic.artio.util.MutableAsciiBuffer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Encode → decode round-trip tests for the static {@code populate*}
 * helpers on {@link ArtioSessionSender}. Validates that each {@link
 * FixOutboundMessage} variant populates the Artio FIX 4.4 encoders with
 * the correct field values on the wire.
 *
 * <p>No Aeron runtime, no Artio Session — just the encoder/decoder
 * round-trip, which is the only correctness-critical surface the
 * sender owns.
 */
final class ArtioSessionSenderEncodingTest {

    private static final int BUFFER_BYTES = 4096;

    @Test
    void shouldEncodeNewOrderSingleWithAllFields() {
        final NewOrderSingleEncoder encoder = new NewOrderSingleEncoder();
        final FixOutboundMessage.NewOrder n = new FixOutboundMessage.NewOrder(
                new ClOrdId("AGENT01-42"),
                "AAPL",
                Side.BUY,
                OrderType.LIMIT,
                TimeInForce.GOOD_TILL_CANCEL,
                100,
                19000,
                "ACC1");

        ArtioSessionSender.populateNewOrder(encoder, n, ArtioSessionSender.fixTimestamp(Instant.now()),
                TestPrices.UNIT);
        final NewOrderSingleDecoder decoded = roundTrip(encoder, new NewOrderSingleDecoder());

        assertThat(decoded.clOrdIDAsString()).isEqualTo("AGENT01-42");
        // NewOrderSingleDecoder implements InstrumentDecoder, OrderQtyDataDecoder
        // directly — fields are accessed without a component getter.
        assertThat(decoded.symbolAsString()).isEqualTo("AAPL");
        assertThat(decoded.side()).isEqualTo(Side.BUY.wireValue());
        assertThat(decoded.ordType()).isEqualTo(OrderType.LIMIT.wireValue());
        assertThat(decoded.timeInForce()).isEqualTo(TimeInForce.GOOD_TILL_CANCEL.wireValue());
        assertThat(decoded.orderQty().value()).isEqualTo(100L);
        assertThat(decoded.price().value()).isEqualTo(19000L);
        assertThat(decoded.accountAsString()).isEqualTo("ACC1");
    }

    /** The price goes on the wire as a venue takes it: the ticks times the instrument's tick, exactly (T-0086). */
    @ParameterizedTest
    @CsvSource({
        "0.01,       26501, 265.01",
        "0.05,       401,   20.05",
        "0.00390625, 25476, 99.515625",
        "0.0001,     12345, 1.2345",
        "5,          25,    125"
    })
    void shouldSendTheDecimalPriceOfTheTicks(final String tick, final long ticks, final String price) {
        final PriceGrid grid = PriceGrid.of(Map.of("UST10Y", new BigDecimal(tick)));
        final NewOrderSingleEncoder order = new NewOrderSingleEncoder();
        ArtioSessionSender.populateNewOrder(order, new FixOutboundMessage.NewOrder(new ClOrdId("A-1"), "UST10Y",
                Side.BUY, OrderType.LIMIT, TimeInForce.DAY, 1_000_000, ticks, null),
                ArtioSessionSender.fixTimestamp(Instant.now()), grid);
        final OrderCancelReplaceRequestEncoder replace = new OrderCancelReplaceRequestEncoder();
        ArtioSessionSender.populateCancelReplace(replace, new FixOutboundMessage.OrderCancelReplaceRequest(
                new ClOrdId("A-2"), new ClOrdId("A-1"), "UST10Y", Side.BUY, OrderType.LIMIT, 1_000_000, ticks),
                ArtioSessionSender.fixTimestamp(Instant.now()), grid);

        assertThat(wire(order)).contains("|44=" + price + "|");
        assertThat(wire(replace)).contains("|44=" + price + "|");
        final NewOrderSingleDecoder decoded = roundTrip(order, new NewOrderSingleDecoder());
        assertThat(BigDecimal.valueOf(decoded.price().value(), decoded.price().scale())).isEqualByComparingTo(price);
    }

    @Test
    void shouldRefuseToPriceAnInstrumentTheGridDoesNotList() {
        final FixOutboundMessage.NewOrder n = new FixOutboundMessage.NewOrder(new ClOrdId("A-1"), "IBM",
                Side.BUY, OrderType.LIMIT, TimeInForce.DAY, 100, 19000, null);

        assertThatThrownBy(() -> ArtioSessionSender.populateNewOrder(new NewOrderSingleEncoder(), n,
                ArtioSessionSender.fixTimestamp(Instant.now()), TestPrices.UNIT))
                .isInstanceOf(PriceGrid.UnpricedException.class)
                .hasMessageContaining("IBM");
    }

    @Test
    void shouldPriceTheCheckOfOrderEntryAtATickOfOneWhateverTheGrid() {
        final NewOrderSingleEncoder encoder = new NewOrderSingleEncoder();
        ArtioSessionSender.populateNewOrder(encoder, new FixOutboundMessage.NewOrder(new ClOrdId("A-1"),
                ArtioMarketConnector.CHECK_SYMBOL, Side.BUY, OrderType.LIMIT, TimeInForce.IMMEDIATE_OR_CANCEL, 1, 1,
                null), ArtioSessionSender.fixTimestamp(Instant.now()), PriceGrid.NONE);

        assertThat(wire(encoder)).contains("|44=1|");
    }

    @Test
    void shouldOmitPriceForMarketOrder() {
        final NewOrderSingleEncoder encoder = new NewOrderSingleEncoder();
        final FixOutboundMessage.NewOrder n = new FixOutboundMessage.NewOrder(
                new ClOrdId("AGENT01-1"),
                "MSFT",
                Side.SELL,
                OrderType.MARKET,
                TimeInForce.IMMEDIATE_OR_CANCEL,
                50,
                0,
                null);

        ArtioSessionSender.populateNewOrder(encoder, n, ArtioSessionSender.fixTimestamp(Instant.now()),
                TestPrices.UNIT);
        final NewOrderSingleDecoder decoded = roundTrip(encoder, new NewOrderSingleDecoder());

        assertThat(decoded.clOrdIDAsString()).isEqualTo("AGENT01-1");
        assertThat(decoded.symbolAsString()).isEqualTo("MSFT");
        assertThat(decoded.side()).isEqualTo(Side.SELL.wireValue());
        assertThat(decoded.ordType()).isEqualTo(OrderType.MARKET.wireValue());
        // Market orders do not carry a price; the decoder reports the
        // field as absent.
        assertThat(decoded.hasPrice()).isFalse();
    }

    @Test
    void shouldEncodeOrderCancelRequest() {
        final OrderCancelRequestEncoder encoder = new OrderCancelRequestEncoder();
        final FixOutboundMessage.OrderCancel c = new FixOutboundMessage.OrderCancel(
                new ClOrdId("AGENT01-99"),
                new ClOrdId("AGENT01-42"),
                "AAPL",
                Side.BUY,
                100);

        ArtioSessionSender.populateCancel(encoder, c, ArtioSessionSender.fixTimestamp(Instant.now()));
        final OrderCancelRequestDecoder decoded =
                roundTrip(encoder, new OrderCancelRequestDecoder());

        assertThat(decoded.clOrdIDAsString()).isEqualTo("AGENT01-99");
        assertThat(decoded.origClOrdIDAsString()).isEqualTo("AGENT01-42");
        assertThat(decoded.symbolAsString()).isEqualTo("AAPL");
        assertThat(decoded.side()).isEqualTo(Side.BUY.wireValue());
        assertThat(decoded.orderQty().value()).isEqualTo(100L);
    }

    @Test
    void shouldEncodeOrderCancelReplaceRequest() {
        final OrderCancelReplaceRequestEncoder encoder = new OrderCancelReplaceRequestEncoder();
        final FixOutboundMessage.OrderCancelReplaceRequest r =
                new FixOutboundMessage.OrderCancelReplaceRequest(
                        new ClOrdId("AGENT01-100"),
                        new ClOrdId("AGENT01-42"),
                        "AAPL",
                        Side.SELL,
                        OrderType.LIMIT,
                        250,
                        19050);

        ArtioSessionSender.populateCancelReplace(encoder, r, ArtioSessionSender.fixTimestamp(Instant.now()),
                TestPrices.UNIT);
        final OrderCancelReplaceRequestDecoder decoded =
                roundTrip(encoder, new OrderCancelReplaceRequestDecoder());

        assertThat(OrderCancelReplaceRequestDecoder.MESSAGE_TYPE_AS_STRING).isEqualTo("G");
        assertThat(decoded.clOrdIDAsString()).isEqualTo("AGENT01-100");
        assertThat(decoded.origClOrdIDAsString()).isEqualTo("AGENT01-42");
        assertThat(decoded.symbolAsString()).isEqualTo("AAPL");
        assertThat(decoded.side()).isEqualTo(Side.SELL.wireValue());
        assertThat(decoded.ordType()).isEqualTo(OrderType.LIMIT.wireValue());
        assertThat(decoded.orderQty().value()).isEqualTo(250L);
        assertThat(decoded.hasPrice()).isTrue();
        assertThat(decoded.price().value()).isEqualTo(19050L);
        assertThat(decoded.price().scale()).isZero();
    }

    @Test
    void shouldOmitPriceWhenReplacingMarketOrder() {
        final OrderCancelReplaceRequestEncoder encoder = new OrderCancelReplaceRequestEncoder();
        final FixOutboundMessage.OrderCancelReplaceRequest r =
                new FixOutboundMessage.OrderCancelReplaceRequest(
                        new ClOrdId("AGENT01-7"),
                        new ClOrdId("AGENT01-6"),
                        "MSFT",
                        Side.BUY,
                        OrderType.MARKET,
                        75,
                        0);

        ArtioSessionSender.populateCancelReplace(encoder, r, ArtioSessionSender.fixTimestamp(Instant.now()),
                TestPrices.UNIT);
        final OrderCancelReplaceRequestDecoder decoded =
                roundTrip(encoder, new OrderCancelReplaceRequestDecoder());

        assertThat(decoded.ordType()).isEqualTo(OrderType.MARKET.wireValue());
        assertThat(decoded.orderQty().value()).isEqualTo(75L);
        assertThat(decoded.hasPrice()).isFalse();
    }

    @Test
    void shouldEncodeASecurityStatusRequestSubscribingToOneInstrumentOrASnapshotOfIt() {
        final SecurityStatusRequestEncoder encoder = new SecurityStatusRequestEncoder();

        ArtioSessionSender.populateSecurityStatusRequest(encoder, new FixOutboundMessage.SecurityStatusRequest(
                "AGENT01-ST-1", "AAPL", FixOutboundMessage.SubscriptionType.SUBSCRIBE));

        assertThat(wire(encoder)).contains("|35=e|").contains("|324=AGENT01-ST-1|").contains("|55=AAPL|")
                .contains("|263=1|");

        // The encoder is reused: a snapshot after a subscription carries nothing of it.
        ArtioSessionSender.populateSecurityStatusRequest(encoder, new FixOutboundMessage.SecurityStatusRequest(
                "AGENT01-ST-2", "MSFT", FixOutboundMessage.SubscriptionType.SNAPSHOT));

        assertThat(wire(encoder)).contains("|324=AGENT01-ST-2|").contains("|55=MSFT|").contains("|263=0|")
                .doesNotContain("263=1").doesNotContain("AAPL");
    }

    /**
     * F-003 R-32, AC-75 (T-0136): on a FIX 5.0 SP2 session a 35=V and a
     * 35=e are FIXT.1.1 messages with exactly the fields FIX 4.4's have,
     * and no {@code ApplVerID} (1128).
     */
    @Test
    void shouldEncodeFix50Sp2MarketDataAndStatusRequestsWithFix44sFields() {
        final FixOutboundMessage.MarketDataRequest m = new FixOutboundMessage.MarketDataRequest(
                "AGENT01-MD-1", List.of("AAPL", "MSFT"), 10, true, true, FixOutboundMessage.SubscriptionType.SUBSCRIBE);
        final MarketDataRequestEncoder fix44 = new MarketDataRequestEncoder();
        ArtioSessionSender.populateMarketDataRequest(fix44, m);
        final var fix50 = new com.soliscode.simulator.connector.artiogen.fix50sp2.builder.MarketDataRequestEncoder();
        ArtioSessionSender.populateMarketDataRequest(fix50, m);
        assertThat(wire(fix50)).startsWith("8=FIXT.1.1|").doesNotContain("|1128=");
        assertThat(body(wire(fix50))).isEqualTo(body(wire(fix44)));

        final FixOutboundMessage.SecurityStatusRequest status = new FixOutboundMessage.SecurityStatusRequest(
                "AGENT01-ST-1", "AAPL", FixOutboundMessage.SubscriptionType.SNAPSHOT);
        final SecurityStatusRequestEncoder status44 = new SecurityStatusRequestEncoder();
        ArtioSessionSender.populateSecurityStatusRequest(status44, status);
        final var status50 =
                new com.soliscode.simulator.connector.artiogen.fix50sp2.builder.SecurityStatusRequestEncoder();
        ArtioSessionSender.populateSecurityStatusRequest(status50, status);
        assertThat(wire(status50)).startsWith("8=FIXT.1.1|").doesNotContain("|1128=");
        assertThat(body(wire(status50))).isEqualTo(body(wire(status44)));
    }

    /** A message's fields from {@code MsgType} to before the checksum: what is left once the versions differ. */
    private static String body(final String wire) {
        return wire.substring(wire.indexOf("|35=") + 1, wire.lastIndexOf("10="));
    }

    @Test
    void shouldEncodeMarketDataRequestWithSubscribeAndTrades() {
        final MarketDataRequestEncoder encoder = new MarketDataRequestEncoder();
        final FixOutboundMessage.MarketDataRequest m = new FixOutboundMessage.MarketDataRequest(
                "AGENT01-MD-1",
                List.of("AAPL", "MSFT"),
                10,
                true,
                true,
                FixOutboundMessage.SubscriptionType.SUBSCRIBE);

        ArtioSessionSender.populateMarketDataRequest(encoder, m);
        final MarketDataRequestDecoder decoded =
                roundTrip(encoder, new MarketDataRequestDecoder());

        assertThat(decoded.mDReqIDAsString()).isEqualTo("AGENT01-MD-1");
        assertThat(decoded.subscriptionRequestType()).isEqualTo('1');  // SUBSCRIBE
        assertThat(decoded.marketDepth()).isEqualTo(10);
        assertThat(decoded.mDUpdateType()).isEqualTo(1);              // incremental

        // BID + OFFER + TRADE (3 entries because includeTrades=true)
        assertThat(decoded.noMDEntryTypesGroupCounter()).isEqualTo(3);
        MarketDataRequestDecoder.MDEntryTypesGroupDecoder typeGroup = decoded.mDEntryTypesGroup();
        assertThat(typeGroup.mDEntryType()).isEqualTo('0');           // BID
        typeGroup = typeGroup.next();
        assertThat(typeGroup.mDEntryType()).isEqualTo('1');           // OFFER
        typeGroup = typeGroup.next();
        assertThat(typeGroup.mDEntryType()).isEqualTo('2');           // TRADE

        assertThat(decoded.noRelatedSymGroupCounter()).isEqualTo(2);
        MarketDataRequestDecoder.RelatedSymGroupDecoder symGroup = decoded.relatedSymGroup();
        // RelatedSymGroupDecoder implements InstrumentDecoder; symbol() is
        // accessible directly without a nested instrument() call.
        assertThat(symGroup.symbolAsString()).isEqualTo("AAPL");
        symGroup = symGroup.next();
        assertThat(symGroup.symbolAsString()).isEqualTo("MSFT");
    }

    @Test
    void shouldOmitTradesEntryTypeWhenIncludeTradesFalse() {
        final MarketDataRequestEncoder encoder = new MarketDataRequestEncoder();
        final FixOutboundMessage.MarketDataRequest m = new FixOutboundMessage.MarketDataRequest(
                "AGENT01-MD-2",
                List.of("AAPL"),
                0,
                false,
                false,
                FixOutboundMessage.SubscriptionType.SNAPSHOT);

        ArtioSessionSender.populateMarketDataRequest(encoder, m);
        final MarketDataRequestDecoder decoded =
                roundTrip(encoder, new MarketDataRequestDecoder());

        assertThat(decoded.subscriptionRequestType()).isEqualTo('0');  // SNAPSHOT
        assertThat(decoded.mDUpdateType()).isEqualTo(0);              // snapshot
        assertThat(decoded.noMDEntryTypesGroupCounter()).isEqualTo(2);
    }

    // ---- helpers ---------------------------------------------------------

    /**
     * Encode {@code encoder} to a fresh buffer, then decode into the
     * supplied {@code decoder} and return it. The decoder is positioned
     * over the message body.
     *
     * <p>Populates the encoder's header with placeholder values for
     * SenderCompID / TargetCompID / MsgSeqNum / SendingTime — in
     * production those are set by {@code Session.prepare}; here we
     * supply them manually so the encoder's startMessage doesn't
     * fail.
     */
    private static <D> D roundTrip(final uk.co.real_logic.artio.builder.Encoder encoder,
                                   final D decoder) {
        populateTestHeader(encoder);
        final MutableAsciiBuffer buffer = new MutableAsciiBuffer(new byte[BUFFER_BYTES]);
        final long encodeResult = encoder.encode(buffer, 0);
        final int length = uk.co.real_logic.artio.builder.Encoder.length(encodeResult);
        final int offset = uk.co.real_logic.artio.builder.Encoder.offset(encodeResult);
        try {
            final var decodeMethod = decoder.getClass().getMethod(
                    "decode",
                    uk.co.real_logic.artio.util.AsciiBuffer.class, int.class, int.class);
            decodeMethod.invoke(decoder, buffer, offset, length);
        } catch (final ReflectiveOperationException e) {
            throw new IllegalStateException("decode reflection failed", e);
        }
        return decoder;
    }

    /** The message as encoded, with SOH shown as {@code |}. */
    private static String wire(final uk.co.real_logic.artio.builder.Encoder encoder) {
        populateTestHeader(encoder);
        final MutableAsciiBuffer buffer = new MutableAsciiBuffer(new byte[BUFFER_BYTES]);
        final long result = encoder.encode(buffer, 0);
        return buffer.getAscii(uk.co.real_logic.artio.builder.Encoder.offset(result),
                uk.co.real_logic.artio.builder.Encoder.length(result)).replace('\u0001', '|');
    }

    private static void populateTestHeader(final uk.co.real_logic.artio.builder.Encoder encoder) {
        try {
            final Object header = encoder.getClass().getMethod("header").invoke(encoder);
            header.getClass().getMethod("senderCompID", CharSequence.class)
                    .invoke(header, "TEST-SENDER");
            header.getClass().getMethod("targetCompID", CharSequence.class)
                    .invoke(header, "TEST-TARGET");
            header.getClass().getMethod("msgSeqNum", int.class).invoke(header, 1);
            header.getClass().getMethod("sendingTime", byte[].class)
                    .invoke(header,
                            (Object) "20260524-08:00:00.000".getBytes(
                                    java.nio.charset.StandardCharsets.US_ASCII));
        } catch (final ReflectiveOperationException e) {
            throw new IllegalStateException("header populate reflection failed", e);
        }
    }
}
