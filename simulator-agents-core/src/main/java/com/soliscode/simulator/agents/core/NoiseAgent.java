package com.soliscode.simulator.agents.core;

import java.util.Objects;
import java.util.Random;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.simulator.agent.api.Agent;
import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.ConnectorNotReadyException;
import com.soliscode.simulator.agent.api.ExecType;
import com.soliscode.simulator.agent.api.ExecutionReportEvent;
import com.soliscode.simulator.agent.api.MarketConnector;
import com.soliscode.simulator.agent.api.MarketConnectorState;
import com.soliscode.simulator.agent.api.MarketDataEvent;
import com.soliscode.simulator.agent.api.MarketDataSubscriptionRequest;
import com.soliscode.simulator.agent.api.Order;
import com.soliscode.simulator.agent.api.OrderType;
import com.soliscode.simulator.agent.api.Side;
import com.soliscode.simulator.agent.api.StartContext;
import com.soliscode.simulator.agent.api.TimeInForce;
import com.soliscode.simulator.agent.api.WakeupContext;

/**
 * Minimal noise agent. Self-schedules its next wakeup at exponentially
 * distributed inter-arrival times (Poisson arrival process) and, on
 * each wakeup, submits a random-direction limit order on the configured
 * instrument via its {@link MarketConnector}. Counts the
 * {@link ExecutionReportEvent}s the connector delivers back.
 *
 * <p>Optionally subscribes to market data from {@code onStart} and
 * counts the {@link MarketDataEvent}s delivered; the events do not
 * influence its orders.
 *
 * <p>v1 behaviour is intentionally light — random {@link Side}, fixed
 * {@link OrderType#LIMIT} at a constant price, fixed quantity. Used by
 * the Topology A embedded-market smoke (F-004) to drive the first real
 * end-to-end FIX round-trip against the sibling market.
 */
public final class NoiseAgent extends Agent {

    private static final Logger LOG = LoggerFactory.getLogger(NoiseAgent.class);

    private final MarketConnector connector;
    private final Random rng;
    private final double arrivalRateHz;
    private final long stopAfterWakeups;
    private final String instrument;
    private final long quantity;
    private final long limitPriceTicks;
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
     * Construct a noise agent.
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
        super(idArg);
        this.connector = Objects.requireNonNull(connectorArg, "connector");
        this.rng = Objects.requireNonNull(rngArg, "rng");
        if (arrivalRateHzArg <= 0.0) {
            throw new IllegalArgumentException(
                    "arrivalRateHz must be positive, was: " + arrivalRateHzArg);
        }
        if (quantityArg <= 0L) {
            throw new IllegalArgumentException(
                    "quantity must be positive, was: " + quantityArg);
        }
        this.arrivalRateHz = arrivalRateHzArg;
        this.stopAfterWakeups = stopAfterWakeupsArg;
        this.instrument = Objects.requireNonNull(instrumentArg, "instrument");
        this.quantity = quantityArg;
        this.limitPriceTicks = limitPriceTicksArg;
        this.subscription = subscriptionArg;
    }

    /** Total wakeups dispatched to this agent. */
    public long wakeupCount() {
        return wakeupCount.get();
    }

    /** Total orders the agent attempted to submit (successful sends only). */
    public long submittedOrders() {
        return submittedOrders.get();
    }

    /** Total {@link ExecutionReportEvent}s delivered to the agent's mailbox. */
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
     */
    public long receivedTrades() {
        return receivedTrades.get();
    }

    /**
     * Total submit failures (typically {@link ConnectorNotReadyException}
     * due to transient state or back-pressure).
     */
    public long submitFailures() {
        return submitFailures.get();
    }

    /** Total {@link MarketDataEvent}s delivered to the agent's mailbox. */
    public long receivedMarketData() {
        return receivedMarketData.get();
    }

    /** The most recent {@link MarketDataEvent} delivered, or {@code null} if none yet. */
    public @Nullable MarketDataEvent lastMarketData() {
        return lastMarketData.get();
    }

    @Override
    public void onStart(final StartContext ctx) {
        final MarketDataSubscriptionRequest request = subscription;
        if (request != null) {
            try {
                connector.subscribe(request);
            } catch (final ConnectorNotReadyException e) {
                LOG.warn("Agent {} could not subscribe to market data ({}); continuing without it",
                        id(), e.getMessage());
            }
        }
        scheduleNext();
    }

    @Override
    public void onWakeup(final WakeupContext ctx) {
        final long count = wakeupCount.incrementAndGet();

        if (connector.state() == MarketConnectorState.READY) {
            final Side side = rng.nextBoolean() ? Side.BUY : Side.SELL;
            final Order order = new Order(
                    instrument, side, OrderType.LIMIT, TimeInForce.DAY,
                    quantity, limitPriceTicks, null);
            try {
                connector.submit(order);
                submittedOrders.incrementAndGet();
            } catch (final ConnectorNotReadyException e) {
                submitFailures.incrementAndGet();
                LOG.debug("Submit failed for agent {} ({}); will retry on next wakeup",
                        id(), e.getMessage());
            }
        }

        if (stopAfterWakeups <= 0 || count < stopAfterWakeups) {
            scheduleNext();
        }
    }

    @Override
    public void onExecutionReport(final ExecutionReportEvent e) {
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
    public void onMarketData(final MarketDataEvent e) {
        receivedMarketData.incrementAndGet();
        lastMarketData.set(e);
    }

    private void scheduleNext() {
        final double seconds = sampleExponential();
        final long delayNanos = Math.max(1L, (long) (seconds * 1_000_000_000L));
        kernel().scheduleWakeup(id(), delayNanos, "next");
    }

    private double sampleExponential() {
        final double u = 1.0 - rng.nextDouble();
        return -Math.log(u) / arrivalRateHz;
    }
}
