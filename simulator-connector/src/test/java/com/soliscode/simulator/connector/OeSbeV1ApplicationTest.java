/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import com.soliscode.simulator.agent.api.BusinessRejectEvent;
import com.soliscode.simulator.agent.api.ClOrdId;
import com.soliscode.simulator.agent.api.ExecType;
import com.soliscode.simulator.agent.api.ExecutionReportEvent;
import com.soliscode.simulator.agent.api.OrderCancelRejectEvent;
import com.soliscode.simulator.agent.api.OrderType;
import com.soliscode.simulator.agent.api.Side;
import com.soliscode.simulator.agent.api.TimeInForce;
import com.soliscode.simulator.connector.fixp.sbe.oe.generated.ExecutionReportEncoder;
import com.soliscode.simulator.connector.fixp.sbe.oe.generated.NewOrderSingleDecoder;
import com.soliscode.simulator.connector.fixp.sbe.oe.generated.OrderCancelReplaceRequestDecoder;
import com.soliscode.simulator.connector.fixp.sbe.oe.generated.OrderCancelRequestDecoder;
import com.soliscode.simulator.connector.fixp.sbe.oe.generated.PriceNULLDecoder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * F-003 R-33, AC-80: {@code oe-sbe-v1} out and in, field by field: orders,
 * cancels and replaces to templates 1 to 3 with every other field null or
 * empty, prices as exact mantissas on the ticks AC-43 uses, values that do
 * not fit refused before a byte is written, and templates 10, 11 and 13
 * read into the events their FIX counterparts give.
 */
final class OeSbeV1ApplicationTest {

    private static final ClOrdId ID = new ClOrdId("100000000000000001");
    private static final ClOrdId ORIG = new ClOrdId("100000000000000000");
    private static final PriceGrid PRICES = PriceGrid.of(Map.of(
            "AAPL", new BigDecimal("0.01"), "NIKKEI", new BigDecimal("5"), "BOND", new BigDecimal("0.00390625"),
            "FX", new BigDecimal("0.0001"), "WIDE", new BigDecimal("0.05"),
            "TINY", new BigDecimal("0.0000000001"), "NANO", new BigDecimal("0.000000001")))
            .withTick(WireProtocol.FIXP_1_1.checkSymbol(), BigDecimal.ONE);

    private final OeSbeV1Codec codec = new OeSbeV1Codec(PRICES);
    private final UnsafeBuffer buffer = new UnsafeBuffer(new byte[4_096]);
    private final AtomicLong decodeFailures = new AtomicLong();
    private final List<String> offTick = new ArrayList<>();
    private final FixpCounters counters = new FixpCounters(() -> { }, decodeFailures::incrementAndGet,
            (symbol, field, price, ticks) -> offTick.add(symbol + " " + price.toPlainString() + " " + ticks));
    private final RecordingOrderEntryEvents events = new RecordingOrderEntryEvents();

    @Test
    void theApplicationDescribesItselfAndBuildsTheMarketsCredentials() {
        final FixpApplication application = OeSbeV1Application.INSTANCE;
        assertThat(application.name()).isEqualTo("oe-sbe-v1");
        assertThat(application.schemaId()).isEqualTo(300);
        assertThat(application.version()).isEqualTo(1);
        assertThat(application.limits()).isEqualTo(new FixpApplication.FieldLimits(20, 16, 16, -9, true));
        assertThat(new String(application.credentials("AGENT.OE"), StandardCharsets.UTF_8)).isEqualTo("AGENT.OE");
        assertThat(application.newCodec(PRICES)).isInstanceOf(OeSbeV1Codec.class);
    }

    @ParameterizedTest
    @CsvSource({"AAPL, 26501, 265010000000", "WIDE, 3, 150000000", "FX, 12345, 1234500000",
                "BOND, 25476, 99515625000", "NIKKEI, 7, 35000000000"})
    void aNewOrderIsTemplateOneWithItsPriceAnExactMantissa(final String symbol, final long ticks,
                                                           final long mantissa) {
        final int length = codec.encode(new FixOutboundMessage.NewOrder(ID, symbol, Side.SELL, OrderType.LIMIT,
                TimeInForce.DAY, 300L, ticks, "ACCT1"), buffer, 0);

        assertThat(header(1)).isEqualTo(1);
        assertThat(header(2)).isEqualTo(300);
        final NewOrderSingleDecoder d = new NewOrderSingleDecoder().wrapAndApplyHeader(buffer, 0,
                new com.soliscode.simulator.connector.fixp.sbe.oe.generated.MessageHeaderDecoder());
        assertThat(length).isEqualTo(8 + NewOrderSingleDecoder.BLOCK_LENGTH);
        assertThat(d.clOrdId()).isEqualTo(ID.value());
        assertThat(d.account()).isEqualTo("ACCT1");
        assertThat(d.symbol()).isEqualTo(symbol);
        assertThat((char) d.side()).isEqualTo('2');
        assertThat((char) d.ordType()).isEqualTo('2');
        assertThat((char) d.timeInForce()).isEqualTo('0');
        assertThat(d.price().mantissa()).isEqualTo(mantissa);
        assertThat(d.orderQty()).isEqualTo(300L);
        assertThat(d.securityId()).isEmpty();
        assertThat(d.securityIdSource()).isZero();
        assertThat(d.stopPx().mantissa()).isEqualTo(PriceNULLDecoder.mantissaNullValue());
        assertThat(d.maxFloor()).isEqualTo(NewOrderSingleDecoder.maxFloorNullValue());
        assertThat(d.minQty()).isEqualTo(NewOrderSingleDecoder.minQtyNullValue());
        assertThat(d.execInst()).isEmpty();
        assertThat(d.pegPriceType()).isZero();
        assertThat(d.pegOffsetValue()).isEqualTo(NewOrderSingleDecoder.pegOffsetValueNullValue());
        assertThat(d.pegLimitPrice().mantissa()).isEqualTo(PriceNULLDecoder.mantissaNullValue());
        assertThat(d.expireDate()).isEmpty();
        assertThat(d.expireTime()).isEmpty();
        assertThat(d.handlInst()).isZero();
    }

    @Test
    void aMarketOrderHasNoPriceAndAnOrderWithoutAnAccountAnEmptyOne() {
        codec.encode(new FixOutboundMessage.NewOrder(ID, "AAPL", Side.BUY, OrderType.MARKET,
                TimeInForce.IMMEDIATE_OR_CANCEL, 5L, 0L, null), buffer, 0);

        final NewOrderSingleDecoder d = new NewOrderSingleDecoder().wrap(buffer, 8, NewOrderSingleDecoder.BLOCK_LENGTH,
                1);
        assertThat(d.price().mantissa()).isEqualTo(PriceNULLDecoder.mantissaNullValue());
        assertThat(d.account()).isEmpty();
        assertThat((char) d.ordType()).isEqualTo('1');
        assertThat((char) d.timeInForce()).isEqualTo('3');
    }

    @Test
    void theCheckOfOrderEntryIsPricedAtATickOfOne() {
        codec.encode(new FixOutboundMessage.NewOrder(ID, WireProtocol.FIXP_1_1.checkSymbol(), Side.BUY,
                OrderType.LIMIT, TimeInForce.IMMEDIATE_OR_CANCEL, 1L, 1L, null), buffer, 0);

        final NewOrderSingleDecoder d = new NewOrderSingleDecoder().wrap(buffer, 8, NewOrderSingleDecoder.BLOCK_LENGTH,
                1);
        assertThat(d.symbol()).isEqualTo("SIM-OE-CHECK");
        assertThat(d.price().mantissa()).isEqualTo(1_000_000_000L);
    }

    @Test
    void aCancelIsTemplateTwoWithNoQuantity() {
        final int length = codec.encode(new FixOutboundMessage.OrderCancel(ID, ORIG, "AAPL", Side.BUY, 100L),
                buffer, 0);

        assertThat(header(1)).isEqualTo(2);
        assertThat(length).isEqualTo(8 + OrderCancelRequestDecoder.BLOCK_LENGTH);
        final OrderCancelRequestDecoder d = new OrderCancelRequestDecoder().wrap(buffer, 8,
                OrderCancelRequestDecoder.BLOCK_LENGTH, 1);
        assertThat(d.clOrdId()).isEqualTo(ID.value());
        assertThat(d.origClOrdId()).isEqualTo(ORIG.value());
        assertThat(d.orderId()).isEqualTo(OrderCancelRequestDecoder.orderIdNullValue());
        assertThat(d.symbol()).isEqualTo("AAPL");
        assertThat((char) d.side()).isEqualTo('1');
        assertThat(d.securityId()).isEmpty();
    }

    @Test
    void aReplaceIsTemplateThreeWithTheNewTotalAndNoTimeInForceOrAccount() {
        codec.encode(new FixOutboundMessage.OrderCancelReplaceRequest(ID, ORIG, "BOND", Side.SELL, OrderType.LIMIT,
                250L, 25476L), buffer, 0);

        assertThat(header(1)).isEqualTo(3);
        final OrderCancelReplaceRequestDecoder d = new OrderCancelReplaceRequestDecoder().wrap(buffer, 8,
                OrderCancelReplaceRequestDecoder.BLOCK_LENGTH, 1);
        assertThat(d.clOrdId()).isEqualTo(ID.value());
        assertThat(d.origClOrdId()).isEqualTo(ORIG.value());
        assertThat(d.orderId()).isEqualTo(OrderCancelReplaceRequestDecoder.orderIdNullValue());
        assertThat(d.symbol()).isEqualTo("BOND");
        assertThat((char) d.ordType()).isEqualTo('2');
        assertThat(d.price().mantissa()).isEqualTo(99_515_625_000L);
        assertThat(d.orderQty()).isEqualTo(250L);
        assertThat(d.timeInForce()).isZero();
        assertThat(d.account()).isEmpty();
        assertThat(d.stopPx().mantissa()).isEqualTo(PriceNULLDecoder.mantissaNullValue());
    }

    @Test
    void aMarketReplaceHasNoPrice() {
        codec.encode(new FixOutboundMessage.OrderCancelReplaceRequest(ID, ORIG, "BOND", Side.SELL,
                OrderType.MARKET, 250L, 0L), buffer, 0);

        final OrderCancelReplaceRequestDecoder d = new OrderCancelReplaceRequestDecoder().wrap(buffer, 8,
                OrderCancelReplaceRequestDecoder.BLOCK_LENGTH, 1);
        assertThat(d.price().mantissa()).isEqualTo(PriceNULLDecoder.mantissaNullValue());
    }

    @Test
    void valuesThatDoNotFitAreRefusedBeforeAByteIsWritten() {
        assertRefused(new FixOutboundMessage.NewOrder(ID, "SEVENTEEN-LETTERS", Side.BUY, OrderType.LIMIT,
                TimeInForce.DAY, 1L, 1L, null), "Symbol (55) is 17 characters, more than the 16");
        assertRefused(new FixOutboundMessage.NewOrder(ID, "AAPL", Side.BUY, OrderType.LIMIT, TimeInForce.DAY, 1L,
                1L, "AN-ACCOUNT-TOO-LONG"), "Account (1)");
        assertRefused(new FixOutboundMessage.NewOrder(new ClOrdId("123456789012345678901"), "AAPL", Side.BUY,
                OrderType.LIMIT, TimeInForce.DAY, 1L, 1L, null), "ClOrdID (11)");
        assertRefused(new FixOutboundMessage.OrderCancel(ID, new ClOrdId("123456789012345678901"), "AAPL",
                Side.BUY, 1L), "OrigClOrdID (41)");
        assertRefused(new FixOutboundMessage.OrderCancelReplaceRequest(ID, ORIG, "SEVENTEEN-LETTERS", Side.BUY,
                OrderType.LIMIT, 1L, 1L), "Symbol (55)");
        assertRefused(new FixOutboundMessage.NewOrder(ID, "NIKKEI", Side.BUY, OrderType.LIMIT, TimeInForce.DAY,
                1L, Long.MAX_VALUE / 2L, null), "does not fit a mantissa");
        assertRefused(new FixOutboundMessage.NewOrder(ID, "TINY", Side.BUY, OrderType.LIMIT, TimeInForce.DAY,
                1L, 1L, null), "more than a price at exponent -9 holds");
        assertRefused(new FixOutboundMessage.NewOrder(ID, "NANO", Side.BUY, OrderType.LIMIT, TimeInForce.DAY,
                1L, Long.MIN_VALUE, null), "null mantissa");
    }

    @Test
    void aValueWithACharacterTheSchemasFieldsCannotCarryIsRefusedBeforeAByteIsWritten() {
        assertRefused(new FixOutboundMessage.NewOrder(ID, "AAPL" + (char) 0xE9, Side.BUY, OrderType.LIMIT,
                TimeInForce.DAY, 1L, 1L, null), "Symbol (55) has a character other than printable US-ASCII");
        assertRefused(new FixOutboundMessage.NewOrder(ID, "AAPL", Side.BUY, OrderType.LIMIT, TimeInForce.DAY, 1L,
                1L, "ACCT\u0001"), "Account (1) has a character other than printable US-ASCII");
        assertThat(new FixpApplication.FieldLimits(20, 16, 16, -9, false).carries(String.valueOf((char) 0xE9)))
                .isTrue();
    }

    @Test
    void anInstrumentWithoutATickIsRefusedAsUnpriced() {
        assertThatThrownBy(() -> codec.encode(new FixOutboundMessage.NewOrder(ID, "NONE", Side.BUY,
                OrderType.LIMIT, TimeInForce.DAY, 1L, 1L, null), buffer, 0))
                .isInstanceOf(PriceGrid.UnpricedException.class);
    }

    @Test
    void aMessageTheSchemaHasNoFormForIsRefused() {
        assertThatThrownBy(() -> codec.encode(new FixOutboundMessage.SecurityStatusRequest("S1", "AAPL",
                FixOutboundMessage.SubscriptionType.SNAPSHOT), buffer, 0))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("SecurityStatusRequest");
        assertThat(buffer.getLong(0)).isZero();
    }

    @Test
    void anExecutionReportIsReadIntoTheEventFixGives() {
        decode(ScriptedFixpAcceptor.executionReport(7L, ID.value(), ORIG.value(), "BOND", '2', 'F', 100L, 150L,
                50L, 99_515_625_000L, '2', "partial"), 7L);

        assertThat(events.reports).singleElement().satisfies(r -> {
            assertThat(r.deliveredAt()).isEqualTo(42L);
            assertThat(r.clOrdId()).isEqualTo(ID);
            assertThat(r.origClOrdId()).isEqualTo(ORIG);
            assertThat(r.instrument()).isEqualTo("BOND");
            assertThat(r.side()).isEqualTo(Side.SELL);
            assertThat(r.execType()).isEqualTo(ExecType.TRADE);
            assertThat(r.leavesQty()).isEqualTo(100L);
            assertThat(r.cumQty()).isEqualTo(150L);
            assertThat(r.lastQty()).isEqualTo(50L);
            assertThat(r.lastPriceTicks()).isEqualTo(25_476L);
            assertThat(r.text()).isEqualTo("partial");
            assertThat(r.previouslyQuoted()).isFalse();
        });
        assertThat(counters.numberMismatches()).isZero();
        assertThat(decodeFailures).hasValue(0L);
    }

    @Test
    void absentFieldsOfAnExecutionReportAreReadAsAbsent() {
        decode(ScriptedFixpAcceptor.executionReport(1L, ID.value(), "", "AAPL", '1', '0', 100L, 0L,
                ExecutionReportEncoder.lastQtyNullValue(), PriceNULLDecoder.mantissaNullValue(), 'D', ""), 1L);
        decode(ScriptedFixpAcceptor.executionReport(2L, ID.value(), "", "AAPL", '1', '0', 100L, 0L,
                ExecutionReportEncoder.lastQtyNullValue(), PriceNULLDecoder.mantissaNullValue(), '2', ""), 2L);

        assertThat(events.reports).hasSize(2);
        final ExecutionReportEvent r = events.reports.get(0);
        assertThat(r.origClOrdId()).isNull();
        assertThat(r.lastQty()).isZero();
        assertThat(r.lastPriceTicks()).isZero();
        assertThat(r.text()).isNull();
        assertThat(r.previouslyQuoted()).as("OrdType D").isTrue();
        assertThat(events.reports.get(1).instrument()).as("a symbol seen before").isSameAs(r.instrument());
    }

    @Test
    void aLastPriceOffTheTickIsTakenAtTheNearestAndCounted() {
        decode(ScriptedFixpAcceptor.executionReport(1L, ID.value(), "", "AAPL", '1', 'F', 0L, 1L, 1L,
                265_016_000_000L, '2', ""), 1L);

        assertThat(events.reports).singleElement().satisfies(r -> assertThat(r.lastPriceTicks()).isEqualTo(26_502L));
        assertThat(offTick).containsExactly("AAPL 265.016000000 26502");
    }

    @Test
    void theAnswerToACheckOnAnInstrumentWithoutATickCarriesAPriceOfZeroAndNothingElse() {
        decode(ScriptedFixpAcceptor.executionReport(1L, ID.value(), "", "UNLISTED", '1', '8', 0L, 0L, 0L, 0L, '2',
                "Unknown symbol"), 1L);
        assertThat(events.reports).hasSize(1);

        decode(ScriptedFixpAcceptor.executionReport(2L, ID.value(), "", "UNLISTED", '1', 'F', 0L, 1L, 1L, 5L, '2',
                ""), 2L);
        assertThat(events.reports).hasSize(1);
        assertThat(decodeFailures).hasValue(1L);
    }

    @Test
    void anExecutionReportWithoutAClOrdIdIsADecodeFailure() {
        decode(ScriptedFixpAcceptor.executionReport(1L, "", "", "AAPL", '1', '0', 0L, 0L, 0L, 0L, '2', ""), 1L);

        assertThat(events.reports).isEmpty();
        assertThat(decodeFailures).hasValue(1L);
    }

    @Test
    void aSeqNumThatIsNotTheImplicitNumberIsCountedAndTheImplicitNumberRules() {
        decode(ScriptedFixpAcceptor.executionReport(9L, ID.value(), "", "AAPL", '1', '0', 0L, 0L, 0L, 0L, '2', ""),
                3L);
        decode(ScriptedFixpAcceptor.executionReport(9L, ID.value(), "", "AAPL", '1', '0', 0L, 0L, 0L, 0L, '2', ""),
                4L);

        assertThat(events.reports).hasSize(2);
        assertThat(counters.numberMismatches()).isEqualTo(2L);
    }

    @Test
    void aCancelRejectIsReadIntoTheEventFixGives() {
        decode(ScriptedFixpAcceptor.cancelReject(1L, ID.value(), ORIG.value(), '2', 1, "Unknown order"), 1L);
        decode(ScriptedFixpAcceptor.cancelReject(2L, ID.value(), "", '1', 0xFFFF, ""), 2L);

        assertThat(events.cancelRejects).hasSize(2);
        final OrderCancelRejectEvent first = events.cancelRejects.get(0);
        assertThat(first.clOrdId()).isEqualTo(ID);
        assertThat(first.origClOrdId()).isEqualTo(ORIG);
        assertThat(first.responseTo()).isEqualTo(OrderCancelRejectEvent.ResponseTo.REPLACE);
        assertThat(first.rejectReason()).isEqualTo(1);
        assertThat(first.text()).isEqualTo("Unknown order");
        final OrderCancelRejectEvent second = events.cancelRejects.get(1);
        assertThat(second.origClOrdId()).isNull();
        assertThat(second.responseTo()).isEqualTo(OrderCancelRejectEvent.ResponseTo.CANCEL);
        assertThat(second.rejectReason()).isEqualTo(OrderCancelRejectEvent.NO_REASON);
        assertThat(second.text()).isNull();
    }

    @Test
    void aCancelRejectAnsweringNeitherACancelNorAReplaceIsADecodeFailure() {
        decode(ScriptedFixpAcceptor.cancelReject(1L, ID.value(), "", '3', 1, ""), 1L);

        assertThat(events.cancelRejects).isEmpty();
        assertThat(decodeFailures).hasValue(1L);
    }

    @ParameterizedTest
    @CsvSource({"1, D", "2, F", "3, G", "4, q", "99, 99"})
    void aBusinessRejectNamesTheRefusedTemplateByItsFixMsgType(final int template, final String msgType) {
        decode(ScriptedFixpAcceptor.businessReject(1L, 12L, template, (short) 5, ID.value(), "Side (54) is required"),
                1L);
        decode(ScriptedFixpAcceptor.businessReject(2L, 13L, template, (short) 3, "", ""), 2L);

        assertThat(events.businessRejects).hasSize(2);
        final BusinessRejectEvent first = events.businessRejects.get(0);
        assertThat(first.refMsgType()).isEqualTo(msgType);
        assertThat(first.refId()).isEqualTo(ID.value());
        assertThat(first.reason()).isEqualTo(5);
        assertThat(first.text()).isEqualTo("Side (54) is required");
        assertThat(events.businessRejects.get(1).refId()).isNull();
        assertThat(events.businessRejects.get(1).text()).isNull();
    }

    @Test
    void aMassCancelReportIsTakenAndNotDelivered() {
        decode(ScriptedFixpAcceptor.massCancelReport(1L), 1L);

        assertThat(events.reports).isEmpty();
        assertThat(decodeFailures).hasValue(0L);
    }

    @Test
    void anUnknownTemplateIsADecodeFailure() {
        decode(ScriptedFixpAcceptor.raw(300, 77, 8, 8), 1L);

        assertThat(decodeFailures).hasValue(1L);
    }

    @Test
    void aBlockShorterThanItsTemplatesOrOverrunningItsFrameIsADecodeFailure() {
        decode(ScriptedFixpAcceptor.raw(300, 10, 100, 100), 1L);
        final byte[] report = ScriptedFixpAcceptor.executionReport(2L, ID.value(), "", "AAPL", '1', '0', 0L, 0L,
                0L, 0L, '2', "text");
        decode(java.util.Arrays.copyOf(report, report.length - 2), 2L);

        assertThat(events.reports).isEmpty();
        assertThat(decodeFailures).hasValue(2L);
    }

    @Test
    void aLongerBlockOfALaterVersionIsReadPast() {
        final byte[] report = ScriptedFixpAcceptor.executionReport(1L, ID.value(), "", "AAPL", '1', '0', 5L, 0L,
                0L, 0L, '2', "later");
        final int blockEnd = FixpFraming.MIN_FRAME_LENGTH + ExecutionReportEncoder.BLOCK_LENGTH;
        final byte[] longer = new byte[report.length + 8];
        System.arraycopy(report, 0, longer, 0, blockEnd);
        System.arraycopy(report, blockEnd, longer, blockEnd + 8, report.length - blockEnd);
        final UnsafeBuffer view = new UnsafeBuffer(longer);
        view.putShort(FixpFraming.SOFH_LENGTH, (short) (ExecutionReportEncoder.BLOCK_LENGTH + 8),
                java.nio.ByteOrder.LITTLE_ENDIAN);
        FixpFraming.writeSofh(view, 0, longer.length);

        decode(longer, 1L);

        assertThat(events.reports).singleElement().satisfies(r -> {
            assertThat(r.leavesQty()).isEqualTo(5L);
            assertThat(r.text()).isEqualTo("later");
        });
    }

    @Test
    void aFrameIsShownInHexadecimal() {
        final UnsafeBuffer bytes = new UnsafeBuffer(new byte[] {(byte) 0xEB, 0x50, 0x0A});
        assertThat(OeSbeV1Codec.hex(bytes, 0, 3)).isEqualTo("eb500a");
    }

    private int header(final int field) {
        return FixpFraming.headerField(buffer, 0, field);
    }

    private void assertRefused(final FixOutboundMessage message, final String detail) {
        final UnsafeBuffer clean = new UnsafeBuffer(new byte[4_096]);
        assertThatThrownBy(() -> codec.encode(message, clean, 0)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(detail);
        assertThat(clean.getLong(0)).as("nothing written").isZero();
    }

    /** Hands a whole frame's message to the codec as the session would, numbered {@code number}. */
    private void decode(final byte[] frame, final long number) {
        final UnsafeBuffer view = new UnsafeBuffer(frame);
        final int header = FixpFraming.SOFH_LENGTH;
        codec.onMessage(number, FixpFraming.headerField(view, header, 1), FixpFraming.headerField(view, header, 0),
                FixpFraming.headerField(view, header, 3), view, FixpFraming.MIN_FRAME_LENGTH,
                frame.length - FixpFraming.MIN_FRAME_LENGTH, events, counters);
    }
}
