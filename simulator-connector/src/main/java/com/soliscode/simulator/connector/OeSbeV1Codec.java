/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import org.agrona.DirectBuffer;
import org.agrona.MutableDirectBuffer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.simulator.agent.api.BusinessRejectEvent;
import com.soliscode.simulator.agent.api.ClOrdId;
import com.soliscode.simulator.agent.api.ExecType;
import com.soliscode.simulator.agent.api.ExecutionReportEvent;
import com.soliscode.simulator.agent.api.OrderCancelRejectEvent;
import com.soliscode.simulator.agent.api.OrderType;
import com.soliscode.simulator.agent.api.Side;
import com.soliscode.simulator.connector.artiogen.OrdType;
import com.soliscode.simulator.connector.artiogen.decoder.NewOrderSingleDecoder;
import com.soliscode.simulator.connector.artiogen.decoder.OrderCancelReplaceRequestDecoder;
import com.soliscode.simulator.connector.artiogen.decoder.OrderCancelRequestDecoder;
import com.soliscode.simulator.connector.artiogen.decoder.OrderMassCancelRequestDecoder;
import com.soliscode.simulator.connector.fixp.sbe.oe.generated.BusinessMessageRejectDecoder;
import com.soliscode.simulator.connector.fixp.sbe.oe.generated.ExecutionReportDecoder;
import com.soliscode.simulator.connector.fixp.sbe.oe.generated.MessageHeaderEncoder;
import com.soliscode.simulator.connector.fixp.sbe.oe.generated.NewOrderSingleEncoder;
import com.soliscode.simulator.connector.fixp.sbe.oe.generated.OrderCancelRejectDecoder;
import com.soliscode.simulator.connector.fixp.sbe.oe.generated.OrderCancelReplaceRequestEncoder;
import com.soliscode.simulator.connector.fixp.sbe.oe.generated.OrderCancelRequestEncoder;
import com.soliscode.simulator.connector.fixp.sbe.oe.generated.OrderMassCancelReportDecoder;
import com.soliscode.simulator.connector.fixp.sbe.oe.generated.PriceNULLDecoder;

/**
 * One connection's codec for {@code oe-sbe-v1} (api-contracts 2.14,
 * "Application messages"). Out, every field the table does not give is
 * null or empty: the block is zeroed, and the fields whose null is not
 * zero are written with it. In, the market's own {@code seqNum} is checked
 * against the implicit number, which rules.
 *
 * <p>The encoders are used under the connection's write lock, the decoders
 * on its I/O thread; neither is shared. Encoding allocates nothing.
 */
final class OeSbeV1Codec implements FixpApplication.Codec {

    /** The template of {@code NewOrderSingle}, FIX 35=D. */
    static final int NEW_ORDER_SINGLE = 1;
    /** The template of {@code OrderCancelRequest}, FIX 35=F. */
    static final int ORDER_CANCEL_REQUEST = 2;
    /** The template of {@code OrderCancelReplaceRequest}, FIX 35=G. */
    static final int ORDER_CANCEL_REPLACE_REQUEST = 3;
    /** The template of {@code OrderMassCancelRequest}, FIX 35=q. */
    static final int ORDER_MASS_CANCEL_REQUEST = 4;
    /** The template of {@code ExecutionReport}, FIX 35=8. */
    static final int EXECUTION_REPORT = 10;
    /** The template of {@code OrderCancelReject}, FIX 35=9. */
    static final int ORDER_CANCEL_REJECT = 11;
    /** The template of {@code OrderMassCancelReport}, FIX 35=r. */
    static final int ORDER_MASS_CANCEL_REPORT = 12;
    /** The template of {@code BusinessMessageReject}, FIX 35=j. */
    static final int BUSINESS_MESSAGE_REJECT = 13;

    private static final Logger LOG = LoggerFactory.getLogger(OeSbeV1Codec.class);

    private static final int CLORDID_LENGTH = OeSbeV1Application.LIMITS.clOrdIdLength();
    private static final int SYMBOL_LENGTH = OeSbeV1Application.LIMITS.symbolLength();
    private static final int ACCOUNT_LENGTH = OeSbeV1Application.LIMITS.accountLength();
    private static final int EXPONENT = OeSbeV1Application.LIMITS.priceExponent();
    /** FIX's {@code OrdType} (40) {@code D}, from its dictionary's codecs: a letter in quotes could be a ticker. */
    private static final byte PREVIOUSLY_QUOTED = (byte) OrdType.PREVIOUSLY_QUOTED.representation();
    private static final int UINT16_NULL = 0xFFFF;
    private static final int SYMBOLS_CACHED = 4_096;
    private static final int BYTE_MASK = 0xFF;

    private final PriceGrid prices;
    private final MessageHeaderEncoder header = new MessageHeaderEncoder();
    private final NewOrderSingleEncoder newOrder = new NewOrderSingleEncoder();
    private final OrderCancelRequestEncoder cancel = new OrderCancelRequestEncoder();
    private final OrderCancelReplaceRequestEncoder replace = new OrderCancelReplaceRequestEncoder();
    private final ExecutionReportDecoder executionReport = new ExecutionReportDecoder();
    private final OrderCancelRejectDecoder cancelReject = new OrderCancelRejectDecoder();
    private final BusinessMessageRejectDecoder businessReject = new BusinessMessageRejectDecoder();
    private final List<CachedSymbol> symbols = new ArrayList<>();
    private boolean mismatchLogged;

    OeSbeV1Codec(final PriceGrid pricesArg) {
        this.prices = pricesArg;
    }

    // ---- Out ------------------------------------------------------------------

    @Override
    public int encode(final FixOutboundMessage message, final MutableDirectBuffer buffer, final int offset) {
        return switch (message) {
            case FixOutboundMessage.NewOrder n -> encodeNewOrder(n, buffer, offset);
            case FixOutboundMessage.OrderCancel c -> encodeCancel(c, buffer, offset);
            case FixOutboundMessage.OrderCancelReplaceRequest r -> encodeReplace(r, buffer, offset);
            default -> throw new IllegalStateException(
                    OeSbeV1Application.NAME + " has no form for " + message.getClass().getSimpleName());
        };
    }

    private int encodeNewOrder(final FixOutboundMessage.NewOrder n, final MutableDirectBuffer buffer,
                               final int offset) {
        final String clOrdId = n.clOrdId().value();
        final String account = n.account();
        requireLength("ClOrdID (11)", clOrdId, CLORDID_LENGTH);
        requireLength("Symbol (55)", n.instrument(), SYMBOL_LENGTH);
        if (account != null) {
            requireLength("Account (1)", account, ACCOUNT_LENGTH);
        }
        final long mantissa = priceOf(n.type(), n.instrument(), n.limitPriceTicks());
        newOrder.wrapAndApplyHeader(buffer, offset, header);
        buffer.setMemory(newOrder.offset(), NewOrderSingleEncoder.BLOCK_LENGTH, (byte) 0);
        newOrder.clOrdId(clOrdId)
                .symbol(n.instrument())
                .side((byte) n.side().wireValue())
                .ordType((byte) n.type().wireValue())
                .timeInForce((byte) n.tif().wireValue())
                .orderQty(n.quantity())
                .maxFloor(NewOrderSingleEncoder.maxFloorNullValue())
                .minQty(NewOrderSingleEncoder.minQtyNullValue())
                .pegOffsetValue(NewOrderSingleEncoder.pegOffsetValueNullValue());
        if (account != null) {
            newOrder.account(account);
        }
        newOrder.price().mantissa(mantissa);
        newOrder.stopPx().mantissa(PriceNULLDecoder.mantissaNullValue());
        newOrder.pegLimitPrice().mantissa(PriceNULLDecoder.mantissaNullValue());
        return FixpFraming.SBE_HEADER_LENGTH + newOrder.encodedLength();
    }

    private int encodeCancel(final FixOutboundMessage.OrderCancel c, final MutableDirectBuffer buffer,
                             final int offset) {
        final String clOrdId = c.clOrdId().value();
        final String origClOrdId = c.origClOrdId().value();
        requireLength("ClOrdID (11)", clOrdId, CLORDID_LENGTH);
        requireLength("OrigClOrdID (41)", origClOrdId, CLORDID_LENGTH);
        requireLength("Symbol (55)", c.instrument(), SYMBOL_LENGTH);
        cancel.wrapAndApplyHeader(buffer, offset, header);
        buffer.setMemory(cancel.offset(), OrderCancelRequestEncoder.BLOCK_LENGTH, (byte) 0);
        cancel.clOrdId(clOrdId)
                .origClOrdId(origClOrdId)
                .orderId(OrderCancelRequestEncoder.orderIdNullValue())
                .symbol(c.instrument())
                .side((byte) c.side().wireValue());
        return FixpFraming.SBE_HEADER_LENGTH + cancel.encodedLength();
    }

    private int encodeReplace(final FixOutboundMessage.OrderCancelReplaceRequest r,
                              final MutableDirectBuffer buffer, final int offset) {
        final String clOrdId = r.clOrdId().value();
        final String origClOrdId = r.origClOrdId().value();
        requireLength("ClOrdID (11)", clOrdId, CLORDID_LENGTH);
        requireLength("OrigClOrdID (41)", origClOrdId, CLORDID_LENGTH);
        requireLength("Symbol (55)", r.instrument(), SYMBOL_LENGTH);
        final long mantissa = priceOf(r.type(), r.instrument(), r.limitPriceTicks());
        replace.wrapAndApplyHeader(buffer, offset, header);
        buffer.setMemory(replace.offset(), OrderCancelReplaceRequestEncoder.BLOCK_LENGTH, (byte) 0);
        replace.clOrdId(clOrdId)
                .origClOrdId(origClOrdId)
                .orderId(OrderCancelReplaceRequestEncoder.orderIdNullValue())
                .symbol(r.instrument())
                .side((byte) r.side().wireValue())
                .ordType((byte) r.type().wireValue())
                .orderQty(r.quantity())
                .maxFloor(OrderCancelReplaceRequestEncoder.maxFloorNullValue())
                .minQty(OrderCancelReplaceRequestEncoder.minQtyNullValue())
                .pegOffsetValue(OrderCancelReplaceRequestEncoder.pegOffsetValueNullValue());
        replace.price().mantissa(mantissa);
        replace.stopPx().mantissa(PriceNULLDecoder.mantissaNullValue());
        replace.pegLimitPrice().mantissa(PriceNULLDecoder.mantissaNullValue());
        return FixpFraming.SBE_HEADER_LENGTH + replace.encodedLength();
    }

    /** The price's mantissa, or null for a market order; refused if it does not fit. */
    private long priceOf(final OrderType type, final String instrument, final long ticks) {
        if (type == OrderType.MARKET) {
            return PriceNULLDecoder.mantissaNullValue();
        }
        final PriceGrid.Tick tick = prices.require(instrument);
        final long mantissa;
        try {
            mantissa = tick.mantissa(ticks, EXPONENT);
        } catch (final ArithmeticException e) {
            throw new IllegalArgumentException("Price (44) of " + ticks + " ticks of " + instrument
                    + " does not fit a mantissa at exponent " + EXPONENT, e);
        }
        if (mantissa == PriceNULLDecoder.mantissaNullValue()) {
            throw new IllegalArgumentException("Price (44) of " + ticks + " ticks of " + instrument
                    + " is the null mantissa");
        }
        return mantissa;
    }

    private static void requireLength(final String field, final String value, final int limit) {
        if (!OeSbeV1Application.LIMITS.carries(value)) {
            throw new IllegalArgumentException(field + " has a character other than printable US-ASCII, which "
                    + OeSbeV1Application.NAME + "'s fields hold: " + value);
        }
        if (value.length() > limit) {
            throw new IllegalArgumentException(field + " is " + value.length() + " characters, more than the "
                    + limit + " " + OeSbeV1Application.NAME + " holds: " + value);
        }
    }

    // ---- In -------------------------------------------------------------------

    @Override
    public void onMessage(final long number, final int templateId, final int blockLength, final int version,
                          final DirectBuffer buffer, final int offset, final int length,
                          final OrderEntryEvents connector, final FixpCounters counters) {
        try {
            switch (templateId) {
                case EXECUTION_REPORT -> onExecutionReport(number, blockLength, version, buffer, offset, length,
                        connector, counters);
                case ORDER_CANCEL_REJECT -> onCancelReject(number, blockLength, version, buffer, offset, length,
                        connector, counters);
                case BUSINESS_MESSAGE_REJECT -> onBusinessReject(number, blockLength, version, buffer, offset,
                        length, connector, counters);
                case ORDER_MASS_CANCEL_REPORT -> requireBlock(blockLength, OrderMassCancelReportDecoder.BLOCK_LENGTH,
                        length, true, buffer, offset);
                default -> throw new MalformedException("template " + templateId + " is not one "
                        + OeSbeV1Application.NAME + " sends");
            }
        } catch (final RuntimeException e) {
            LOG.warn("FIXP message {} (template {}) could not be read and was dropped: {}; the message: {}", number,
                    templateId, e.getMessage(), hex(buffer, offset, length));
            counters.countDecodeFailure();
        }
    }

    private void onExecutionReport(final long number, final int blockLength, final int version,
                                   final DirectBuffer buffer, final int offset, final int length,
                                   final OrderEntryEvents connector, final FixpCounters counters) {
        requireBlock(blockLength, ExecutionReportDecoder.BLOCK_LENGTH, length, true, buffer, offset);
        final ExecutionReportDecoder d = executionReport.wrap(buffer, offset, blockLength, version);
        checkNumber(number, d.seqNum(), counters);
        final ClOrdId clOrdId = requiredId(d.clOrdId(), "ClOrdID (11)");
        final ClOrdId origClOrdId = optionalId(d.origClOrdId());
        final String instrument = symbol(buffer, offset + ExecutionReportDecoder.symbolEncodingOffset());
        final Side side = Side.fromWire((char) d.side());
        final ExecType execType = ExecType.fromWire((char) d.execType());
        final long lastQty = d.lastQty() == ExecutionReportDecoder.lastQtyNullValue() ? 0L : d.lastQty();
        final long lastPriceTicks = lastPriceTicks(d.lastPx(), instrument, counters);
        final boolean previouslyQuoted = d.ordType() == PREVIOUSLY_QUOTED;
        final long leaves = d.leavesQty();
        final long cum = d.cumQty();
        final String text = text(d.text());
        connector.onExecutionReport(new ExecutionReportEvent(connector.currentTime(), clOrdId, origClOrdId,
                instrument, side, execType, leaves, cum, lastQty, lastPriceTicks, text, previouslyQuoted));
    }

    private void onCancelReject(final long number, final int blockLength, final int version,
                                final DirectBuffer buffer, final int offset, final int length,
                                final OrderEntryEvents connector, final FixpCounters counters) {
        requireBlock(blockLength, OrderCancelRejectDecoder.BLOCK_LENGTH, length, true, buffer, offset);
        final OrderCancelRejectDecoder d = cancelReject.wrap(buffer, offset, blockLength, version);
        checkNumber(number, d.seqNum(), counters);
        final ClOrdId clOrdId = requiredId(d.clOrdId(), "ClOrdID (11)");
        final ClOrdId origClOrdId = optionalId(d.origClOrdId());
        final OrderCancelRejectEvent.ResponseTo responseTo =
                OrderCancelRejectEvent.ResponseTo.fromWire((char) d.cxlRejResponseTo());
        final int reason = d.cxlRejReason() == UINT16_NULL ? OrderCancelRejectEvent.NO_REASON : d.cxlRejReason();
        connector.onOrderCancelReject(clOrdId, origClOrdId, responseTo, reason, text(d.text()));
    }

    private void onBusinessReject(final long number, final int blockLength, final int version,
                                  final DirectBuffer buffer, final int offset, final int length,
                                  final OrderEntryEvents connector, final FixpCounters counters) {
        requireBlock(blockLength, BusinessMessageRejectDecoder.BLOCK_LENGTH, length, true, buffer, offset);
        final BusinessMessageRejectDecoder d = businessReject.wrap(buffer, offset, blockLength, version);
        checkNumber(number, d.seqNum(), counters);
        final long refSeqNum = d.refSeqNum();
        final String refMsgType = fixMsgType(d.refMsgType());
        final String refIdText = d.businessRejectRefId();
        final String refId = refIdText.isEmpty() ? null : refIdText;
        final int reason = d.businessRejectReason();
        final String text = text(d.text());
        LOG.info("FIXP message {}: the market refused our message {} (template {}, FIX {}): reason {}, {}",
                number, refSeqNum, d.refMsgType(), refMsgType, reason, text);
        connector.onBusinessReject(new BusinessRejectEvent(connector.currentTime(), refMsgType, refId, reason,
                text));
    }

    /** The FIX {@code MsgType} of a template the simulator sends, or the template's number. */
    static String fixMsgType(final int templateId) {
        return switch (templateId) {
            // FIX 4.4's own values, from its dictionary's codecs: a letter in quotes here could be a ticker.
            case NEW_ORDER_SINGLE -> NewOrderSingleDecoder.MESSAGE_TYPE_AS_STRING;
            case ORDER_CANCEL_REQUEST -> OrderCancelRequestDecoder.MESSAGE_TYPE_AS_STRING;
            case ORDER_CANCEL_REPLACE_REQUEST -> OrderCancelReplaceRequestDecoder.MESSAGE_TYPE_AS_STRING;
            case ORDER_MASS_CANCEL_REQUEST -> OrderMassCancelRequestDecoder.MESSAGE_TYPE_AS_STRING;
            default -> Integer.toString(templateId);
        };
    }

    /** Refuses a block shorter than the template's, or one (and its text) that overruns the frame. */
    private static void requireBlock(final int blockLength, final int templateBlock, final int length,
                                     final boolean hasText, final DirectBuffer buffer, final int offset) {
        if (blockLength < templateBlock) {
            throw new MalformedException("bad block length " + blockLength + ", below " + templateBlock);
        }
        final boolean fits = hasText
                ? FixpFraming.varDataFits(buffer, offset, blockLength, offset + length)
                : blockLength <= length;
        if (!fits) {
            throw new MalformedException("truncated message");
        }
    }

    private void checkNumber(final long number, final long seqNum, final FixpCounters counters) {
        if (seqNum == number) {
            return;
        }
        counters.countNumberMismatch();
        if (!mismatchLogged) {
            mismatchLogged = true;
            LOG.warn("FIXP message {} carries seqNum {}; the implicit number rules. Later ones on this "
                    + "connection are counted, not logged", number, seqNum);
        }
    }

    private long lastPriceTicks(final PriceNULLDecoder lastPx, final String instrument,
                                final FixpCounters counters) {
        final long mantissa = lastPx.mantissa();
        if (mantissa == PriceNULLDecoder.mantissaNullValue()) {
            return 0L;
        }
        final PriceGrid.Tick tick = prices.tick(instrument);
        if (tick != null) {
            return tick.ticksOfMantissa(mantissa, EXPONENT, "LastPx (31)", counters.offTick());
        }
        if (mantissa == 0L) {
            return 0L;
        }
        throw new MalformedException("no tick is known for " + instrument + ", so LastPx (31) cannot be read");
    }

    private static ClOrdId requiredId(final String value, final String field) {
        if (value.isEmpty()) {
            throw new MalformedException(field + " is required");
        }
        return new ClOrdId(value);
    }

    private static @Nullable ClOrdId optionalId(final String value) {
        return value.isEmpty() ? null : new ClOrdId(value);
    }

    private static @Nullable String text(final String value) {
        return value.isEmpty() ? null : value;
    }

    /** The symbol at the offset, as a string made once per symbol this codec has seen. */
    private String symbol(final DirectBuffer buffer, final int at) {
        int length = 0;
        while (length < SYMBOL_LENGTH && buffer.getByte(at + length) != 0) {
            length++;
        }
        for (final CachedSymbol cached : symbols) {
            if (cached.matches(buffer, at, length)) {
                return cached.symbol;
            }
        }
        final byte[] bytes = new byte[length];
        buffer.getBytes(at, bytes);
        final String symbol = new String(bytes, StandardCharsets.US_ASCII);
        if (symbols.size() < SYMBOLS_CACHED) {
            symbols.add(new CachedSymbol(bytes, symbol));
        }
        return symbol;
    }

    /** The frame in hexadecimal, for the log line of one that could not be read. */
    static String hex(final DirectBuffer buffer, final int offset, final int length) {
        final StringBuilder hex = new StringBuilder(length * 2);
        for (int i = 0; i < length; i++) {
            hex.append(Character.forDigit((buffer.getByte(offset + i) & BYTE_MASK) >> 4, 16))
                    .append(Character.forDigit(buffer.getByte(offset + i) & 0x0F, 16));
        }
        return hex.toString();
    }

    /** A message that cannot be read: a decode failure. */
    static final class MalformedException extends IllegalArgumentException {

        private static final long serialVersionUID = 1L;

        MalformedException(final String message) {
            super(message);
        }
    }

    /** A symbol seen before, and its bytes. */
    private static final class CachedSymbol {
        private final byte[] bytes;
        private final String symbol;

        private CachedSymbol(final byte[] bytesArg, final String symbolArg) {
            this.bytes = bytesArg;
            this.symbol = symbolArg;
        }

        private boolean matches(final DirectBuffer buffer, final int at, final int length) {
            if (bytes.length != length) {
                return false;
            }
            for (int i = 0; i < length; i++) {
                if (bytes[i] != buffer.getByte(at + i)) {
                    return false;
                }
            }
            return true;
        }
    }
}
