package com.soliscode.simulator.connector;

import java.util.List;

import org.jspecify.annotations.Nullable;

import com.soliscode.simulator.agent.api.ClOrdId;
import com.soliscode.simulator.agent.api.OrderType;
import com.soliscode.simulator.agent.api.Side;
import com.soliscode.simulator.agent.api.TimeInForce;

/**
 * Outbound FIX-message payload, produced by {@link ArtioMarketConnector}
 * and handed to a {@link SessionSender} for wire encoding. Sealed —
 * one variant per FIX message type the connector emits.
 *
 * <p>v1 covers {@code NewOrderSingle} (35=D), {@code OrderCancelRequest}
 * (35=F), {@code OrderCancelReplaceRequest} (35=G), and {@code
 * MarketDataRequest} (35=V).
 */
public sealed interface FixOutboundMessage
        permits FixOutboundMessage.NewOrder,
                FixOutboundMessage.OrderCancel,
                FixOutboundMessage.OrderCancelReplaceRequest,
                FixOutboundMessage.MarketDataRequest {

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

    enum SubscriptionType {
        /** FIX {@code SubscriptionRequestType=1} — subscribe. */
        SUBSCRIBE,
        /** FIX {@code SubscriptionRequestType=2} — unsubscribe. */
        UNSUBSCRIBE,
        /** FIX {@code SubscriptionRequestType=0} — snapshot only. */
        SNAPSHOT
    }
}
