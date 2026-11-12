package com.soliscode.simulator.connector;

import java.util.List;

import org.jspecify.annotations.Nullable;

import com.soliscode.simulator.agent.api.ClOrdId;
import com.soliscode.simulator.agent.api.OrderType;
import com.soliscode.simulator.agent.api.QuoteId;
import com.soliscode.simulator.agent.api.QuoteReqId;
import com.soliscode.simulator.agent.api.QuoteStatusReqId;
import com.soliscode.simulator.agent.api.RfqEvent;
import com.soliscode.simulator.agent.api.RfqRequest;
import com.soliscode.simulator.agent.api.Side;
import com.soliscode.simulator.agent.api.TimeInForce;

/**
 * Outbound FIX-message payload, produced by {@link ArtioMarketConnector}
 * and handed to a {@link SessionSender} for wire encoding. Sealed —
 * one variant per FIX message type the connector emits.
 *
 * <p>v1 covers {@code NewOrderSingle} (35=D), {@code OrderCancelRequest}
 * (35=F), {@code OrderCancelReplaceRequest} (35=G), {@code
 * MarketDataRequest} (35=V), and {@code SecurityStatusRequest} (35=e,
 * T-0088).
 */
public sealed interface FixOutboundMessage
        permits FixOutboundMessage.NewOrder,
                FixOutboundMessage.OrderCancel,
                FixOutboundMessage.OrderCancelReplaceRequest,
                FixOutboundMessage.MarketDataRequest,
                FixOutboundMessage.SecurityStatusRequest,
                FixOutboundMessage.QuoteRequest,
                FixOutboundMessage.QuoteResponse,
                FixOutboundMessage.Quote,
                FixOutboundMessage.QuoteCancel,
                FixOutboundMessage.QuoteRequestReject,
                FixOutboundMessage.QuoteStatusRequest {

    record NewOrder(
            ClOrdId clOrdId,
            String instrument,
            Side side,
            OrderType type,
            TimeInForce tif,
            long quantity,
            long limitPriceTicks,
            @Nullable String account
    ) implements FixOutboundMessage { }

    record OrderCancel(
            ClOrdId clOrdId,
            ClOrdId origClOrdId,
            String instrument,
            Side side,
            long quantity
    ) implements FixOutboundMessage { }

    /**
     * Restates a working order. {@code quantity} is the new total order
     * quantity; {@code limitPriceTicks} is ignored for market orders.
     */
    record OrderCancelReplaceRequest(
            ClOrdId clOrdId,
            ClOrdId origClOrdId,
            String instrument,
            Side side,
            OrderType type,
            long quantity,
            long limitPriceTicks
    ) implements FixOutboundMessage { }

    record MarketDataRequest(
            String mdReqId,
            List<String> instruments,
            int depth,
            boolean includeTrades,
            boolean incremental,
            SubscriptionType subscriptionType
    ) implements FixOutboundMessage {
        public MarketDataRequest {
            instruments = List.copyOf(instruments);
        }
    }

    /**
     * Asks for an instrument's trading status (T-0088): the market
     * answers with a {@code SecurityStatus}. {@link
     * SubscriptionType#SUBSCRIBE} ({@code SubscriptionRequestType=1})
     * asks for where it stands and for every change after; {@link
     * SubscriptionType#SNAPSHOT} ({@code SubscriptionRequestType=0})
     * only for where it stands, for an instrument whose changes are
     * already subscribed to on the session.
     */
    record SecurityStatusRequest(String securityStatusReqId, String instrument, SubscriptionType subscriptionType)
            implements FixOutboundMessage { }

    /**
     * A requester's request for quotes (35=R): one line, an instrument, a
     * side and a whole quantity (T-0087), or a list of lines, each its own
     * {@code NoRelatedSym} entry, in order (T-0119, F-003 R-26).
     */
    record QuoteRequest(QuoteReqId request, List<RfqRequest> lines) implements FixOutboundMessage {

        public QuoteRequest {
            lines = List.copyOf(lines);
            if (lines.isEmpty()) {
                throw new IllegalArgumentException("a request has at least one line");
            }
        }

        /** A single request. */
        public QuoteRequest(final QuoteReqId requestArg, final String instrumentArg, final Side sideArg,
                            final long quantityArg) {
            this(requestArg, List.of(new RfqRequest(instrumentArg, sideArg, quantityArg)));
        }
    }

    /**
     * A requester's answer to a quote shown (35=AJ, T-0087), naming the
     * market's quote: {@code QuoteRespType} 1 accepts it, with the side
     * and quantity; 6 passes on it, with neither. FIX 4.4's {@code
     * QuoteResponse} has no {@code QuoteReqID}, and none is written.
     */
    record QuoteResponse(String quoteRespId, QuoteId quote, int responseType, String instrument,
                         @Nullable Side side, long quantity) implements FixOutboundMessage {

        /** FIX {@code QuoteRespType} 1, Hit/Lift. */
        static final int HIT_LIFT = 1;
        /** FIX {@code QuoteRespType} 6, Pass. */
        static final int PASS = 6;
    }

    /**
     * A dealer's quote, or revision (35=S, T-0087): on the side the
     * requester can trade on, or, two-way, both (T-0124, F-003 R-28). A
     * side without a price, {@link RfqEvent#NO_PRICE}, is not written.
     */
    record Quote(QuoteReqId request, QuoteId quote, String instrument, long bidPriceTicks, long offerPriceTicks,
                 long quantity) implements FixOutboundMessage {

        /** A one-way quote, the price on the requester's side. */
        Quote(final QuoteReqId requestArg, final QuoteId quoteArg, final String instrumentArg,
              final Side requesterSideArg, final long priceTicksArg, final long quantityArg) {
            this(requestArg, quoteArg, instrumentArg,
                    requesterSideArg == Side.SELL ? priceTicksArg : RfqEvent.NO_PRICE,
                    requesterSideArg == Side.SELL ? RfqEvent.NO_PRICE : priceTicksArg, quantityArg);
        }
    }

    /** A dealer's withdrawal of one quote (35=Z, {@code QuoteCancelType} 1, Cancel for Symbol, T-0087). */
    record QuoteCancel(QuoteReqId request, QuoteId quote, String instrument) implements FixOutboundMessage { }

    /** A dealer declining an invitation (35=AG, {@code QuoteRequestRejectReason} 10, Pass, T-0087). */
    record QuoteRequestReject(QuoteReqId request, String instrument) implements FixOutboundMessage { }

    /**
     * A request for where everything of the session's in one instrument
     * stands (35=a, T-0131, F-003 R-24): no {@code QuoteID}, and {@code
     * SubscriptionRequestType} 0, Snapshot.
     */
    record QuoteStatusRequest(QuoteStatusReqId statusRequest, String instrument) implements FixOutboundMessage { }

    enum SubscriptionType {
        /** FIX {@code SubscriptionRequestType=1} — subscribe. */
        SUBSCRIBE,
        /** FIX {@code SubscriptionRequestType=2} — unsubscribe. */
        UNSUBSCRIBE,
        /** FIX {@code SubscriptionRequestType=0} — snapshot only. */
        SNAPSHOT
    }
}
