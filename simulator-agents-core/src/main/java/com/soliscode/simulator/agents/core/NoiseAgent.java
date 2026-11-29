/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agents.core;

import java.util.List;
import java.util.Objects;
import java.util.Random;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.ExecType;
import com.soliscode.simulator.agent.api.ExecutionReportEvent;
import com.soliscode.simulator.agent.api.MarketConnector;
import com.soliscode.simulator.agent.api.MarketConnectorState;
import com.soliscode.simulator.agent.api.MarketDataEvent;
import com.soliscode.simulator.agent.api.MarketDataSubscriptionRequest;
import com.soliscode.simulator.agent.api.OrderType;
import com.soliscode.simulator.agent.api.Side;
import com.soliscode.simulator.agent.api.StartContext;
import com.soliscode.simulator.agent.api.TimeInForce;
import com.soliscode.simulator.agent.api.WakeupContext;

/**
 * The baseline liquidity taker of ADR-005: no view and no memory. It
 * wakes at exponentially distributed intervals (a Poisson arrival
 * process) and, on each wakeup, submits a fixed-size order in a random
 * direction on its one instrument.
 *
 * <p>In its original form the order is a limit order at a constant
 * price, which rests until something crosses it; the Topology A smokes
 * (F-004) use two such agents at one price to produce trades. {@link
 * #withMarketOrders} gives a variant that sends market orders, so that
 * it trades against whatever is quoted.
 *
 * <p>Optionally subscribes to market data from {@code onStart} and
 * counts the {@link MarketDataEvent}s delivered; the events do not
 * influence its orders. As a {@link TradingAgent}, its orders and
 * position are tracked like any other kind's.
 */
public final class NoiseAgent extends LiquidityTakerAgent {

    private static final Logger LOG = LoggerFactory.getLogger(NoiseAgent.class);

    private final long stopAfterWakeups;
    private final long quantity;
    private final long limitPriceTicks;
    private final OrderType orderType;
    @Nullable private final MarketDataSubscriptionRequest subscription;

    private final AtomicLong wakeupCount = new AtomicLong();
    private final AtomicLong submittedOrders = new AtomicLong();
    private final AtomicLong receivedReports = new AtomicLong();
    private final AtomicLong receivedTrades = new AtomicLong();
    private final AtomicLong submitFailures = new AtomicLong();
    private final AtomicLong receivedMarketData = new AtomicLong();
    private final AtomicReference<@Nullable MarketDataEvent> lastMarketData = new AtomicReference<>();

    /**
     * Construct a noise agent that does not subscribe to market data.
     * Parameters are as for the nine-argument constructor.
     *
     * @param idArg               agent identifier
     * @param connectorArg        the agent's market connector
     * @param rngArg              source of randomness for side selection and inter-arrival sampling
     * @param arrivalRateHzArg    Poisson arrival rate in events per simulated second; must be {@code > 0}
     * @param stopAfterWakeupsArg stop self-scheduling after this many wakeups; {@code <= 0} never stops
     * @param instrumentArg       instrument symbol to trade
     * @param quantityArg         order quantity in shares; must be {@code > 0}
     * @param limitPriceTicksArg  limit price in wire-level integer ticks
     */
    public NoiseAgent(final AgentId idArg,
                      final MarketConnector connectorArg,
                      final Random rngArg,
                      final double arrivalRateHzArg,
                      final long stopAfterWakeupsArg,
                      final String instrumentArg,
                      final long quantityArg,
                      final long limitPriceTicksArg) {
        this(idArg, connectorArg, rngArg, arrivalRateHzArg, stopAfterWakeupsArg,
                instrumentArg, quantityArg, limitPriceTicksArg, null);
    }

    /**
     * Construct a noise agent that sends limit orders at a fixed price.
     *
     * @param idArg              agent identifier
     * @param connectorArg       the agent's market connector (typically
     *                           constructed via
     *                           {@code ArtioConnectorBootstrap.createSplitConnector})
     * @param rngArg             source of randomness for side selection
     *                           and Poisson inter-arrival sampling
     * @param arrivalRateHzArg   Poisson arrival rate in events per
     *                           simulated second; must be {@code > 0}
     * @param stopAfterWakeupsArg
     *                           stop self-scheduling after this many
     *                           wakeups have fired ({@code <= 0} means
     *                           "never stop"); a positive bound is
     *                           required so the smoke test can shut down
     *                           cleanly
     * @param instrumentArg      instrument symbol to trade
     * @param quantityArg        order quantity in shares; must be
     *                           {@code > 0}
     * @param limitPriceTicksArg limit price in wire-level integer ticks
     * @param subscriptionArg    market-data subscription to issue from
     *                           {@code onStart}, or {@code null} to
     *                           trade without market data
     */
    public NoiseAgent(final AgentId idArg,
                      final MarketConnector connectorArg,
                      final Random rngArg,
                      final double arrivalRateHzArg,
                      final long stopAfterWakeupsArg,
                      final String instrumentArg,
                      final long quantityArg,
                      final long limitPriceTicksArg,
                      final @Nullable MarketDataSubscriptionRequest subscriptionArg) {
        this(idArg, connectorArg, rngArg, arrivalRateHzArg, stopAfterWakeupsArg,
                instrumentArg, quantityArg, limitPriceTicksArg, subscriptionArg, OrderType.LIMIT);
    }

    private NoiseAgent(final AgentId idArg,
                       final MarketConnector connectorArg,
                       final Random rngArg,
                       final double arrivalRateHzArg,
                       final long stopAfterWakeupsArg,
                       final String instrumentArg,
                       final long quantityArg,
                       final long limitPriceTicksArg,
                       final @Nullable MarketDataSubscriptionRequest subscriptionArg,
                       final OrderType orderTypeArg) {
        super(idArg, connectorArg, List.of(Objects.requireNonNull(instrumentArg, "instrument")),
                rngArg, arrivalRateHzArg);
        if (quantityArg <= 0L) {
            throw new IllegalArgumentException(
                    "quantity must be positive, was: " + quantityArg);
        }
        this.stopAfterWakeups = stopAfterWakeupsArg;
        this.quantity = quantityArg;
        this.limitPriceTicks = limitPriceTicksArg;
        this.subscription = subscriptionArg;
        this.orderType = orderTypeArg;
    }

    /**
     * A noise agent that sends market orders, immediate-or-cancel,
     * instead of limit orders at a fixed price. Parameters are as for
     * the nine-argument constructor, without the price.
     *
     * @param idArg               agent identifier
     * @param connectorArg        the agent's market connector
     * @param rngArg              source of randomness for side selection and inter-arrival sampling
     * @param arrivalRateHzArg    Poisson arrival rate in events per simulated second; must be {@code > 0}
     * @param stopAfterWakeupsArg stop self-scheduling after this many wakeups; {@code <= 0} never stops
     * @param instrumentArg       instrument symbol to trade
     * @param quantityArg         order quantity in shares; must be {@code > 0}
     * @param subscriptionArg     market-data subscription to issue from {@code onStart}, or {@code null}
     * @return the agent
     */
    public static NoiseAgent withMarketOrders(final AgentId idArg,
                                              final MarketConnector connectorArg,
                                              final Random rngArg,
                                              final double arrivalRateHzArg,
                                              final long stopAfterWakeupsArg,
                                              final String instrumentArg,
                                              final long quantityArg,
                                              final @Nullable MarketDataSubscriptionRequest subscriptionArg) {
        return new NoiseAgent(idArg, connectorArg, rngArg, arrivalRateHzArg, stopAfterWakeupsArg,
                instrumentArg, quantityArg, 0L, subscriptionArg, OrderType.MARKET);
    }

    /**
     * Total wakeups dispatched to this agent.
     *
     * @return the count, safe to read from any thread
     */
    public long wakeupCount() {
        return wakeupCount.get();
    }

    /**
     * Total orders the agent attempted to submit (successful sends only).
     *
     * @return the count, safe to read from any thread
     */
    public long submittedOrders() {
        return submittedOrders.get();
    }

    /**
     * Total {@link ExecutionReportEvent}s delivered to the agent's mailbox.
     *
     * @return the count, safe to read from any thread
     */
    public long receivedReports() {
        return receivedReports.get();
    }

    /**
     * Count of inbound {@link ExecutionReportEvent}s with an {@link
     * ExecType} signalling an actual trade ({@link ExecType#TRADE},
     * {@link ExecType#FILL}, {@link ExecType#PARTIAL_FILL}). Distinct
     * from {@link #receivedReports} which counts all reports — useful
     * for assertions about the matching engine vs. the FIX session
     * layer.
     *
     * @return the count, safe to read from any thread
     */
    public long receivedTrades() {
        return receivedTrades.get();
    }

    /**
     * Total submit failures (typically the connector not being ready,
     * or back-pressure).
     *
     * @return the count, safe to read from any thread
     */
    public long submitFailures() {
        return submitFailures.get();
    }

    /**
     * Total {@link MarketDataEvent}s delivered to the agent's mailbox.
     *
     * @return the count, safe to read from any thread
     */
    public long receivedMarketData() {
        return receivedMarketData.get();
    }

    /**
     * The most recent {@link MarketDataEvent} delivered, or {@code null} if none yet.
     *
     * @return the latest update, or {@code null}
     */
    public @Nullable MarketDataEvent lastMarketData() {
        return lastMarketData.get();
    }

    @Override
    public void onStart(final StartContext ctx) {
        final MarketDataSubscriptionRequest request = subscription;
        if (request != null) {
            subscribe(request);
        }
        scheduleNextArrival();
    }

    @Override
    public void onWakeup(final WakeupContext ctx) {
        final long count = wakeupCount.incrementAndGet();
        // The next arrival is scheduled whatever this one does; see MarketMakerAgent.onWakeup.
        try {
            // An agent aware of the trading phases sends only while its instrument trades continuously, and in
            // extended hours only at some arrivals (T-0088).
            if (connector().state() == MarketConnectorState.READY && actsInContinuousTrading(0)) {
                final Side side = rng().nextBoolean() ? Side.BUY : Side.SELL;
                final TimeInForce timeInForce =
                        orderType == OrderType.MARKET ? TimeInForce.IMMEDIATE_OR_CANCEL : TimeInForce.DAY;
                if (submit(0, side, orderType, timeInForce, quantity, limitPriceTicks) != null) {
                    submittedOrders.incrementAndGet();
                } else {
                    submitFailures.incrementAndGet();
                    LOG.debug("Submit failed for agent {}; will retry on next wakeup", id());
                }
            }
        } finally {
            if (stopAfterWakeups <= 0 || count < stopAfterWakeups) {
                scheduleNextArrival();
            }
        }
    }

    @Override
    protected void afterExecutionReport(final ExecutionReportEvent e) {
        receivedReports.incrementAndGet();
        final ExecType execType = e.execType();
        if (execType == ExecType.TRADE
                || execType == ExecType.FILL
                || execType == ExecType.PARTIAL_FILL) {
            receivedTrades.incrementAndGet();
        }
        LOG.debug("Agent {} received {} for {} (cumQty={} leavesQty={})",
                id(), execType, e.clOrdId(), e.cumQty(), e.leavesQty());
    }

    @Override
    protected void afterMarketData(final MarketDataEvent e) {
        receivedMarketData.incrementAndGet();
        lastMarketData.set(e);
    }
}
