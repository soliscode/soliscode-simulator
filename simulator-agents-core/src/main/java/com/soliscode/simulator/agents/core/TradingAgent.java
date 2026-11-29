/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agents.core;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;

import org.agrona.collections.Object2IntHashMap;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.simulator.agent.api.Agent;
import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.BusinessRejectEvent;
import com.soliscode.simulator.agent.api.CancelRequest;
import com.soliscode.simulator.agent.api.ClOrdId;
import com.soliscode.simulator.agent.api.ConnectorNotReadyException;
import com.soliscode.simulator.agent.api.DealerQuote;
import com.soliscode.simulator.agent.api.ExecType;
import com.soliscode.simulator.agent.api.ExecutionReportEvent;
import com.soliscode.simulator.agent.api.LifecycleState;
import com.soliscode.simulator.agent.api.MarketConnector;
import com.soliscode.simulator.agent.api.MarketConnectorState;
import com.soliscode.simulator.agent.api.MarketDataEvent;
import com.soliscode.simulator.agent.api.MarketDataSubscriptionRequest;
import com.soliscode.simulator.agent.api.Order;
import com.soliscode.simulator.agent.api.OrderCancelRejectEvent;
import com.soliscode.simulator.agent.api.OrderType;
import com.soliscode.simulator.agent.api.QuoteAcceptance;
import com.soliscode.simulator.agent.api.QuoteCounter;
import com.soliscode.simulator.agent.api.QuoteId;
import com.soliscode.simulator.agent.api.QuoteReqId;
import com.soliscode.simulator.agent.api.QuoteStatusReqId;
import com.soliscode.simulator.agent.api.ReplaceRequest;
import com.soliscode.simulator.agent.api.RfqRequest;
import com.soliscode.simulator.agent.api.SessionStateEvent;
import com.soliscode.simulator.agent.api.Side;
import com.soliscode.simulator.agent.api.StopContext;
import com.soliscode.simulator.agent.api.TimeInForce;
import com.soliscode.simulator.agent.api.TradingStatusEvent;
import com.soliscode.simulator.agent.api.TradingStatusEvent.Phase;
import com.soliscode.simulator.agents.core.OrderTracker.TrackedOrder;

/**
 * Base for every agent that trades (ADR-005, F-005). It owns the state
 * any trading strategy needs and keeps it in step with the market:
 *
 * <ul>
 *   <li><b>Working orders</b> — every order the agent has sent and that
 *       has not finished, with its filled and working quantity,
 *       followed through fills, cancels, replaces, and rejects;</li>
 *   <li><b>Position and P&amp;L</b> per instrument, at average cost;</li>
 *   <li><b>The market</b> per instrument — the latest book and last
 *       trade from market data.</li>
 * </ul>
 *
 * <p>The agent's instruments are fixed at construction. Per-instrument
 * state lives in arrays indexed by {@link #indexOf}, and updating any
 * of this state allocates nothing in steady state (ADR-002). Sending an
 * order still creates the request object the connector's API takes.
 *
 * <p>This class implements the {@link Agent} handlers that carry
 * trading information and declares them {@code final}; a subclass
 * reacts through the hooks instead — {@link #onFill}, {@link
 * #onOrderClosed}, {@link #onReconnected}, and the {@code after...}
 * methods, each called once this class's state is up to date.
 *
 * <p>All state is changed only from the agent's handlers, which the
 * kernel runs one at a time, on whichever of its pool's threads, and
 * holds no lock. What may be read from another thread while the agent
 * runs (T-0155) is published: the counters, here and in each kind, are
 * atomic, and the per-instrument figures ({@link #position}, the P&amp;L,
 * {@link #boughtQuantity} and {@link #soldQuantity}, {@link #phase},
 * {@link #inClosingCall} and {@link #inReopeningCall}, {@link
 * #bestBid}, {@link #bestAsk}, {@link #lastTradePrice} and {@link
 * #markTimesTwo}) are each written with release and read with acquire.
 * Each is seen as the handlers last wrote it, and each is one figure
 * the handlers made: a phase and the kind of its call are one word, the
 * mark is worked out from one update's prices, and the unrealised P&amp;L
 * from a position and its cost read as a pair, though the mark it
 * values them at is read on its own. Two figures read one after the
 * other are not a set taken at one moment. The rest is the handlers' own: the
 * working orders ({@link #openOrderCount}, {@link #openOrder}, {@link
 * #workingQuantity}, {@link #bestWorkingPrice}, {@link #isStranded},
 * {@link #strandedOrderCount}, {@link #rfqAnswersDue}), the depth of
 * the book beyond its best prices, and {@link #phaseKnown}, which
 * changes what it reads. Another thread reads those only once the
 * kernel says the agent's handlers are done for good ({@code
 * AgentKernel.isDone}), after its last. Its {@link #state()} alone is
 * not enough: an agent failed for its backlog is {@code FAILED} at
 * once, while it may still be inside a handler, with its stop to come.
 */
public abstract class TradingAgent extends Agent {

    /** Returned by price queries when there is no such price. */
    public static final long NO_PRICE = Long.MIN_VALUE;

    /**
     * How long, in simulated time, an agent aware of phases waits for the
     * market to say an instrument's phase before it takes the instrument to
     * trade continuously (T-0088): the market's answer to the connector's
     * status request normally comes within it. The answer comes in
     * wall-clock time, so a run at an accelerated rate gives it less: each
     * instrument the wait runs out for is counted ({@link #phasesAssumed}).
     */
    public static final long PHASE_WAIT_NANOS = 2_000_000_000L;

    /**
     * How long, in simulated time, an order may wait for the report
     * that finished it before it counts as stranded. A run waits as long,
     * of wall-clock time, for the final reports of the orders its agents
     * cancelled as they stopped (T-0077).
     */
    public static final long FINAL_REPORT_PATIENCE_NANOS = 2_000_000_000L;

    /** Book levels kept per side for each instrument. */
    protected static final int MAX_DEPTH = 10;

    private static final Logger LOG = LoggerFactory.getLogger(TradingAgent.class);

    /** FIX 4.4 {@code CxlRejReason}: too late to cancel — the order is already finished. */
    private static final int CXL_REJ_TOO_LATE = 0;
    /** FIX 4.4 {@code CxlRejReason}: unknown order. */
    private static final int CXL_REJ_UNKNOWN_ORDER = 1;
    private static final int NOT_AN_INSTRUMENT = -1;
    private static final MarketConnectorState[] STATES = MarketConnectorState.values();
    private static final Phase[] PHASES = Phase.values();
    /** In a published phase: the call is the closing call. */
    private static final int CLOSING_CALL_BIT = 1;
    /** In a published phase: the call reopens the instrument. */
    private static final int REOPENING_CALL_BIT = 2;
    /** A published phase holds the phase's code, its place in {@link #PHASES}, above its two call bits. */
    private static final int PHASE_SHIFT = 2;

    private final MarketConnector connector;
    private final String[] instruments;
    private final Object2IntHashMap<String> instrumentIndex = new Object2IntHashMap<>(NOT_AN_INSTRUMENT);
    private final OrderTracker orders = new OrderTracker();
    private final PositionBook positions;

    private final long[][] bidPrices;
    private final long[][] bidSizes;
    private final long[][] askPrices;
    private final long[][] askSizes;
    private final int[] bidLevels;
    private final int[] askLevels;
    private final long[] lastTradePrice;
    private final long[] lastTradeQuantity;
    /*
     * What other threads may read (T-0155), each written with release by the handlers once they have
     * changed what it is made of, and read with acquire: the best bid and ask, the last trade, and the
     * phase with its two call bits in one word, so that a phase and what kind of call it is are read
     * together. The arrays above and below are the handlers' alone.
     */
    private final AtomicLongArray bestBids;
    private final AtomicLongArray bestAsks;
    private final AtomicLongArray lastTrades;
    /** Twice the mark, worked out from one update's prices, so that it is never a mix of two. */
    private final AtomicLongArray marks;
    private final AtomicIntegerArray publishedPhases;
    private final Phase[] phases;
    /** Whether each instrument has traded in its regular session since it was last closed. */
    private final boolean[] tradedSinceClosed;
    /** Whether each instrument's call is the closing call. */
    private final boolean[] closingCall;
    /** Whether the market has said each instrument's phase (T-0088). */
    private final boolean[] phaseHeard;
    /** When an aware agent first asked whether it knew a phase: its wait for the market to say starts then. */
    private long phaseWaitFrom = Long.MIN_VALUE;
    /** Whether each instrument was taken to trade continuously because the wait for its phase ran out. */
    private final boolean[] phaseAssumed;
    /**
     * How many instruments were, for the run's summary: written by the
     * agent's handlers alone, read from any thread.
     */
    private final AtomicInteger phasesAssumed = new AtomicInteger();
    /** Whether market data has been seen for each instrument: its first last-trade is a baseline, not a trade. */
    private final boolean[] seenMarketData;
    /** Whether each instrument's call reopens it after a halt, or is otherwise intraday. */
    private final boolean[] reopeningCall;
    private volatile PhaseBehaviour phaseBehaviour = PhaseBehaviour.UNAWARE;

    private boolean degradedSinceReady;
    /** The {@code orderEntryReconnected} of the {@code READY} that ended the latest drop (T-0131, F-003 R-25). */
    private boolean orderEntryReconnected;
    private final AtomicLong sendFailures = new AtomicLong();
    private final AtomicLong quotesTimed = new AtomicLong();
    private final AtomicLong sendsRefusedWhileStopping = new AtomicLong();
    private final AtomicLong duplicateFillReports = new AtomicLong();
    private final AtomicLong untrackedReports = new AtomicLong();
    private final AtomicLong untrackedFills = new AtomicLong();
    private final AtomicLong ordersGoneAtMarket = new AtomicLong();
    private final RfqFills rfqIds = new RfqFills();
    /** Whether it has sent a list, whose lines may be filled under its id and instrument (T-0119). */
    private boolean sentLists;
    private final AtomicLong rfqFills = new AtomicLong();
    private final AtomicLong businessRejects = new AtomicLong();

    /**
     * Creates the agent with no orders, no position, and no market view in any instrument.
     *
     * @param idArg          agent identifier
     * @param connectorArg   the agent's market connector
     * @param instrumentsArg the instruments this agent trades; fixed for
     *                       the agent's life, at least one, no duplicates
     */
    protected TradingAgent(final AgentId idArg,
                           final MarketConnector connectorArg,
                           final List<String> instrumentsArg) {
        super(idArg);
        this.connector = Objects.requireNonNull(connectorArg, "connector");
        Objects.requireNonNull(instrumentsArg, "instruments");
        if (instrumentsArg.isEmpty()) {
            throw new IllegalArgumentException("a trading agent needs at least one instrument");
        }
        this.instruments = instrumentsArg.toArray(String[]::new);
        for (int i = 0; i < instruments.length; i++) {
            final String instrument = Objects.requireNonNull(instruments[i], "instrument");
            if (instrumentIndex.containsKey(instrument)) {
                throw new IllegalArgumentException("duplicate instrument: " + instrument);
            }
            instrumentIndex.put(instrument, i);
        }
        final int n = instruments.length;
        this.positions = new PositionBook(n);
        this.bidPrices = new long[n][MAX_DEPTH];
        this.bidSizes = new long[n][MAX_DEPTH];
        this.askPrices = new long[n][MAX_DEPTH];
        this.askSizes = new long[n][MAX_DEPTH];
        this.bidLevels = new int[n];
        this.askLevels = new int[n];
        this.lastTradePrice = new long[n];
        this.lastTradeQuantity = new long[n];
        this.bestBids = noPrices(n);
        this.bestAsks = noPrices(n);
        this.lastTrades = noPrices(n);
        this.marks = noPrices(n);
        this.phases = new Phase[n];
        Arrays.fill(phases, Phase.TRADING);
        this.publishedPhases = new AtomicIntegerArray(n);
        for (int i = 0; i < n; i++) {
            publishedPhases.set(i, phaseCode(Phase.TRADING) << PHASE_SHIFT);
        }
        this.tradedSinceClosed = new boolean[n];
        this.closingCall = new boolean[n];
        this.seenMarketData = new boolean[n];
        this.phaseHeard = new boolean[n];
        this.phaseAssumed = new boolean[n];
        this.reopeningCall = new boolean[n];
    }

    /**
     * How the agent acts on the market's trading phases (T-0088). Set
     * before the agent starts; {@link PhaseBehaviour#UNAWARE} until then.
     *
     * @param behaviour how the agent is to act on phases
     */
    public final void setPhaseBehaviour(final PhaseBehaviour behaviour) {
        this.phaseBehaviour = Objects.requireNonNull(behaviour, "behaviour");
    }

    /**
     * How the agent acts on the market's trading phases.
     *
     * @return the agent's phase behaviour
     */
    public final PhaseBehaviour phaseBehaviour() {
        return phaseBehaviour;
    }

    /**
     * The instrument's trading phase, as the market last said: {@link
     * Phase#TRADING} until it says otherwise, and always for an agent
     * that is not aware of phases.
     *
     * @param instrument the instrument's index
     * @return the phase, or {@link Phase#TRADING}
     */
    public final Phase phase(final int instrument) {
        return phaseBehaviour.aware() ? PHASES[publishedPhases.getAcquire(instrument) >>> PHASE_SHIFT] : Phase.TRADING;
    }

    /**
     * Whether an agent may act on the instrument's phase (T-0088): always
     * for one not aware of phases; for an aware one, once the market has
     * said the phase, or once {@link #PHASE_WAIT_NANOS} of simulated time
     * has passed since it first asked without the market saying, after
     * which it takes the instrument to trade continuously, and counts it
     * ({@link #phasesAssumed}). Until then an aware agent sends nothing for
     * it, so that it does not quote or take an instrument that is in fact
     * closed or in a call.
     *
     * @param instrument the instrument's index
     * @return whether the agent may act on the instrument's phase
     */
    public final boolean phaseKnown(final int instrument) {
        if (!phaseBehaviour.aware() || phaseHeard[instrument]) {
            return true;
        }
        final long now = kernel().currentTime();
        if (phaseWaitFrom == Long.MIN_VALUE) {
            phaseWaitFrom = now;
        }
        if (now - phaseWaitFrom < PHASE_WAIT_NANOS) {
            return false;
        }
        if (!phaseAssumed[instrument]) {
            phaseAssumed[instrument] = true;
            if (phasesAssumed.incrementAndGet() == 1) {
                LOG.warn("Agent {}: the market had not said the phase of {} within {} ms of simulated time; taking "
                        + "it to trade continuously, though it may be closed or in a call. Any other instrument the "
                        + "wait runs out for is taken the same way, and the run's summary counts them", id(),
                        instruments[instrument], PHASE_WAIT_NANOS / 1_000_000L);
            }
        }
        return true;
    }

    /**
     * How many of its instruments an agent aware of phases took to trade
     * continuously because the market had not said their phase within
     * {@link #PHASE_WAIT_NANOS} (T-0088), each counted once, whether or not
     * the market said it later. Safe to read from any thread.
     *
     * @return the number of instruments taken to trade continuously
     */
    public final int phasesAssumed() {
        return phasesAssumed.get();
    }

    /**
     * Whether the instrument is in its closing call: as the market said
     * by {@code TradingSessionSubID}, or, if it did not say, a call after
     * the instrument has traded in its regular session since it was last
     * closed: the market said it was trading, or a trade was seen arriving
     * while it was taken to be trading or in a call. A trade seen in a call
     * is a cross, or, after a reconnect, the restored market data showing
     * that the instrument traded while the sessions were down.
     *
     * @param instrument the instrument's index
     * @return whether the instrument is in its closing call
     */
    public final boolean inClosingCall(final int instrument) {
        return inCall(instrument, CLOSING_CALL_BIT);
    }

    /**
     * Whether the instrument is in a call that reopens it: one entered
     * from a halt, or that the market says is an intraday auction ({@code
     * TradingSessionSubID} 6). Neither the opening nor the closing call.
     *
     * @param instrument the instrument's index
     * @return whether the instrument is in a call that reopens it
     */
    public final boolean inReopeningCall(final int instrument) {
        return inCall(instrument, REOPENING_CALL_BIT);
    }

    /** Whether the instrument is in a call of the kind the bit says, phase and bit read as one. */
    private boolean inCall(final int instrument, final int bit) {
        if (!phaseBehaviour.aware()) {
            return false;
        }
        final int published = publishedPhases.getAcquire(instrument);
        return PHASES[published >>> PHASE_SHIFT] == Phase.CALL && (published & bit) != 0;
    }

    /**
     * Line up settings given per instrument with the agent's
     * instruments, in the agent's order. Every instrument must have a
     * setting and every setting an instrument: a missing one would
     * otherwise surface as a wrong price much later, and a spare one is
     * most likely a misspelt symbol.
     *
     * @param <T>         the type of a setting
     * @param kind        the agent kind, for the error message
     * @param instruments the agent's instruments
     * @param settings    one setting for each of them, by symbol
     * @return the settings, in the order of {@code instruments}
     * @throws IllegalArgumentException naming the instrument at fault
     */
    protected static <T> List<T> perInstrument(final String kind,
                                               final List<String> instruments,
                                               final Map<String, ? extends T> settings) {
        Objects.requireNonNull(instruments, "instruments");
        Objects.requireNonNull(settings, "settings");
        final List<T> ordered = new ArrayList<>(instruments.size());
        for (final String instrument : instruments) {
            final T setting = settings.get(instrument);
            if (setting == null) {
                throw new IllegalArgumentException(kind + " has no parameters for instrument " + instrument);
            }
            ordered.add(setting);
        }
        for (final String instrument : settings.keySet()) {
            if (!instruments.contains(instrument)) {
                throw new IllegalArgumentException(kind + " was given parameters for instrument " + instrument
                        + ", which it does not trade; its instruments are " + instruments);
            }
        }
        return ordered;
    }

    // ---- instruments -------------------------------------------------------

    /**
     * How many instruments the agent trades.
     *
     * @return the number of instruments, at least one
     */
    public final int instrumentCount() {
        return instruments.length;
    }

    /**
     * The symbol of one of the agent's instruments.
     *
     * @param index the instrument's index, from zero
     * @return its symbol
     */
    public final String instrument(final int index) {
        return instruments[index];
    }

    /**
     * Index of the instrument in this agent's set, or {@code -1} if the agent does not trade it.
     *
     * @param instrument the symbol
     * @return its index, or {@code -1}
     */
    public final int indexOf(final String instrument) {
        return instrumentIndex.getValue(instrument);
    }

    // ---- position and P&L --------------------------------------------------

    /**
     * Signed position: positive long, negative short.
     *
     * @param instrument the instrument's index
     * @return the position
     */
    public final long position(final int instrument) {
        return positions.position(instrument);
    }

    /**
     * Signed position in the named instrument; zero for one the agent does not trade.
     *
     * @param instrument the symbol
     * @return the position, or zero
     */
    public final long position(final String instrument) {
        final int index = indexOf(instrument);
        return index < 0 ? 0L : positions.position(index);
    }

    /**
     * P&amp;L booked by fills that reduced the position, in ticks times shares.
     *
     * @param instrument the instrument's index
     * @return the realised P&amp;L
     */
    public final long realisedPnl(final int instrument) {
        return positions.realisedPnl(instrument);
    }

    /**
     * P&amp;L on the open position marked at the market: the mid if both
     * sides are quoted, otherwise the last trade. Zero when flat or when
     * there is nothing to mark against.
     *
     * @param instrument the instrument's index
     * @return the unrealised P&amp;L, or zero
     */
    public final long unrealisedPnl(final int instrument) {
        final long mark = markTimesTwo(instrument);
        return mark == NO_PRICE ? 0L : positions.unrealisedPnl(instrument, mark);
    }

    /**
     * Total quantity bought in the instrument since the agent started.
     *
     * @param instrument the instrument's index
     * @return the quantity bought
     */
    public final long boughtQuantity(final int instrument) {
        return positions.boughtQuantity(instrument);
    }

    /**
     * Total quantity sold in the instrument since the agent started.
     *
     * @param instrument the instrument's index
     * @return the quantity sold
     */
    public final long soldQuantity(final int instrument) {
        return positions.soldQuantity(instrument);
    }

    // ---- working orders ----------------------------------------------------

    /**
     * How many orders the agent has working.
     *
     * @return the number of working orders
     */
    public final int openOrderCount() {
        return orders.openCount();
    }

    /**
     * The {@code index}-th working order, in no particular order; {@code 0 <= index < openOrderCount()}.
     *
     * @param index the order's place, from zero
     * @return a view of the order
     */
    public final OpenOrder openOrder(final int index) {
        return orders.openAt(index);
    }

    /**
     * Quantity still working on one side of one instrument, across all the agent's orders.
     *
     * @param instrument the instrument's index
     * @param side the side
     * @return the working quantity
     */
    public final long workingQuantity(final int instrument, final Side side) {
        final boolean buy = PositionBook.isBuy(side);
        long total = 0L;
        for (int i = 0; i < orders.openCount(); i++) {
            final TrackedOrder order = orders.openAt(i);
            if (order.instrumentIndex() == instrument && PositionBook.isBuy(order.side()) == buy) {
                total += order.leavesQty();
            }
        }
        return total;
    }

    /**
     * Quantity the agent has working at one price on one side of one instrument, across all its orders.
     *
     * @param instrument the instrument's index
     * @param side the side
     * @param priceTicks the price, in ticks
     * @return the working quantity at that price
     */
    public final long workingQuantityAt(final int instrument, final Side side, final long priceTicks) {
        final boolean buy = PositionBook.isBuy(side);
        long total = 0L;
        for (int i = 0; i < orders.openCount(); i++) {
            final TrackedOrder order = orders.openAt(i);
            if (order.instrumentIndex() == instrument && order.priceTicks() == priceTicks
                    && PositionBook.isBuy(order.side()) == buy) {
                total += order.leavesQty();
            }
        }
        return total;
    }

    /**
     * The most aggressive price the agent has a limit order working at
     * on one side of one instrument — its highest bid or its lowest ask
     * — or {@link #NO_PRICE} if it has none. An order with a replace in
     * flight could be at either price by the time anything else reaches
     * the market, so it counts at the price the market last confirmed
     * and at the price the replace asks for.
     *
     * @param instrument the instrument's index
     * @param side the side
     * @return the most aggressive working price, in ticks, or {@link #NO_PRICE}
     */
    public final long bestWorkingPrice(final int instrument, final Side side) {
        final boolean buy = PositionBook.isBuy(side);
        long best = NO_PRICE;
        for (int i = 0; i < orders.openCount(); i++) {
            final TrackedOrder order = orders.openAt(i);
            if (order.instrumentIndex() == instrument && PositionBook.isBuy(order.side()) == buy
                    && order.leavesQty() > 0L) {
                best = moreAggressive(buy, best, order.priceTicks());
                best = moreAggressive(buy, best, order.pendingReplacePriceTicks());
            }
        }
        return best;
    }

    /** The better of a best-so-far and a candidate price; a candidate of zero or less is no price. */
    private static long moreAggressive(final boolean buy, final long best, final long candidate) {
        if (candidate <= 0L) {
            return best;
        }
        if (best == NO_PRICE) {
            return candidate;
        }
        return buy ? Math.max(best, candidate) : Math.min(best, candidate);
    }

    /**
     * Whether a working order is stranded: the market has refused a
     * request for it as too late, saying it is finished, yet no report
     * finishing it has arrived within {@link
     * #FINAL_REPORT_PATIENCE_NANOS}. The market will accept no cancel
     * or replace for such an order, so the agent cannot manage it. It
     * stays tracked — if it does fill or cancel later, that is counted
     * — but a strategy should stop treating it as its own to steer.
     *
     * @param order a view of one of the agent's orders
     * @return whether the order is stranded
     */
    public final boolean isStranded(final OpenOrder order) {
        final TrackedOrder tracked = orders.findById(order.clOrdId());
        return tracked != null && tracked == order
                && tracked.isStranded(kernel().currentTime(), FINAL_REPORT_PATIENCE_NANOS);
    }

    /**
     * Number of working orders that are {@linkplain #isStranded stranded}.
     *
     * @return the number of stranded orders
     */
    public final int strandedOrderCount() {
        final long now = kernel().currentTime();
        int stranded = 0;
        for (int i = 0; i < orders.openCount(); i++) {
            if (orders.openAt(i).isStranded(now, FINAL_REPORT_PATIENCE_NANOS)) {
                stranded++;
            }
        }
        return stranded;
    }

    // ---- market view -------------------------------------------------------

    /** A published price for each of {@code n} instruments, each {@link #NO_PRICE} until written. */
    private static AtomicLongArray noPrices(final int n) {
        final AtomicLongArray prices = new AtomicLongArray(n);
        for (int i = 0; i < n; i++) {
            prices.set(i, NO_PRICE);
        }
        return prices;
    }

    /**
     * Best bid from the latest market data, or {@link #NO_PRICE}. Includes the agent's own orders.
     *
     * @param instrument the instrument's index
     * @return the best bid, in ticks, or {@link #NO_PRICE}
     */
    public final long bestBid(final int instrument) {
        return bestBids.getAcquire(instrument);
    }

    /**
     * Best ask from the latest market data, or {@link #NO_PRICE}. Includes the agent's own orders.
     *
     * @param instrument the instrument's index
     * @return the best ask, in ticks, or {@link #NO_PRICE}
     */
    public final long bestAsk(final int instrument) {
        return bestAsks.getAcquire(instrument);
    }

    /**
     * Number of bid levels held, at most {@link #MAX_DEPTH}.
     *
     * @param instrument the instrument's index
     * @return the number of bid levels
     */
    public final int bidLevelCount(final int instrument) {
        return bidLevels[instrument];
    }

    /**
     * Number of ask levels held, at most {@link #MAX_DEPTH}.
     *
     * @param instrument the instrument's index
     * @return the number of ask levels
     */
    public final int askLevelCount(final int instrument) {
        return askLevels[instrument];
    }

    /**
     * The price of one bid level from the latest market data.
     *
     * @param instrument the instrument's index
     * @param level      the level, from zero for the best, below {@link #bidLevelCount}
     * @return the price, in ticks
     */
    public final long bidPrice(final int instrument, final int level) {
        return bidPrices[instrument][level];
    }

    /**
     * The size of one bid level from the latest market data.
     *
     * @param instrument the instrument's index
     * @param level      the level, from zero for the best, below {@link #bidLevelCount}
     * @return the quantity shown
     */
    public final long bidSize(final int instrument, final int level) {
        return bidSizes[instrument][level];
    }

    /**
     * The price of one ask level from the latest market data.
     *
     * @param instrument the instrument's index
     * @param level      the level, from zero for the best, below {@link #askLevelCount}
     * @return the price, in ticks
     */
    public final long askPrice(final int instrument, final int level) {
        return askPrices[instrument][level];
    }

    /**
     * The size of one ask level from the latest market data.
     *
     * @param instrument the instrument's index
     * @param level      the level, from zero for the best, below {@link #askLevelCount}
     * @return the quantity shown
     */
    public final long askSize(final int instrument, final int level) {
        return askSizes[instrument][level];
    }

    /**
     * Price of the last trade reported in market data, or {@link #NO_PRICE} if none has been.
     *
     * @param instrument the instrument's index
     * @return the last trade's price, in ticks, or {@link #NO_PRICE}
     */
    public final long lastTradePrice(final int instrument) {
        return lastTrades.getAcquire(instrument);
    }

    /**
     * Twice the price to mark the instrument at: the sum of best bid and
     * ask when both exist, else twice the last trade, else {@link
     * #NO_PRICE}. Doubled so that a mid between two integer prices stays
     * an integer.
     *
     * @param instrument the instrument's index
     * @return twice the mark, in ticks, or {@link #NO_PRICE}
     */
    public final long markTimesTwo(final int instrument) {
        return marks.getAcquire(instrument);
    }

    // ---- diagnostics -------------------------------------------------------

    /**
     * Orders, cancels, and replaces the connector refused to send.
     *
     * @return the count, safe to read from any thread
     */
    public final long sendFailures() {
        return sendFailures.get();
    }

    /**
     * Orders and replaces the agent tried to send once it was being
     * stopped, and so did not. A report on one of its orders can still
     * reach a stopping agent, and a strategy's reaction to it must not
     * put new orders into the market.
     *
     * @return the count, safe to read from any thread
     */
    public final long sendsRefusedWhileStopping() {
        return sendsRefusedWhileStopping.get();
    }

    /**
     * Fill reports ignored because they repeated a fill already counted.
     *
     * @return the count, safe to read from any thread
     */
    public final long duplicateFillReports() {
        return duplicateFillReports.get();
    }

    /**
     * Execution reports for orders this agent was not tracking. Some
     * are expected: the market can confirm a replace after reporting
     * the fill that finished the replaced order.
     *
     * @return the count, safe to read from any thread
     */
    public final long untrackedReports() {
        return untrackedReports.get();
    }

    /**
     * Fills applied to the position for orders this agent was not
     * tracking. Not expected in normal running: each one is a fill
     * whose quantity could not be checked against an order.
     *
     * @return the count, safe to read from any thread
     */
    public final long untrackedFills() {
        return untrackedFills.get();
    }

    /**
     * Orders the agent believed were working that the market turned out no longer to have.
     *
     * @return the count, safe to read from any thread
     */
    public final long ordersGoneAtMarket() {
        return ordersGoneAtMarket.get();
    }

    /**
     * RFQ fills applied to the position (T-0087, F-005 R-15).
     *
     * @return the count, safe to read from any thread
     */
    public final long rfqFills() {
        return rfqFills.get();
    }

    /**
     * Business rejects ({@code BusinessMessageReject}, 35=j) the market sent this agent (T-0087).
     *
     * @return the count, safe to read from any thread
     */
    public final long businessRejects() {
        return businessRejects.get();
    }

    /**
     * The ids of the RFQ messages this agent is owed an answer for, read
     * by a run once the agent has stopped (T-0087, F-005 R-15): an
     * acceptance sent and not answered, a quote withdrawn and not
     * confirmed. A run waits for them before logging out, as it waits for
     * orders' final reports. Empty unless a kind says otherwise.
     *
     * @return the ids still owed an answer
     */
    public List<ClOrdId> rfqAnswersDue() {
        return List.of();
    }

    // ---- order entry, for subclasses ---------------------------------------

    /**
     * The agent's connector, for what this class does not send for it.
     *
     * @return the connector the agent was built with
     */
    protected final MarketConnector connector() {
        return connector;
    }

    /**
     * Send an order and start tracking it.
     *
     * @param instrument  index of the instrument in this agent's set
     * @param side        the order's side
     * @param type        the order's type
     * @param timeInForce how long the order is to work
     * @param quantity    the order quantity
     * @param priceTicks  limit price; ignored for a market order
     * @return the working order, or {@code null} if the connector did
     *         not send it — it was not ready, or was back-pressured
     */
    protected final @Nullable OpenOrder submit(final int instrument,
                                               final Side side,
                                               final OrderType type,
                                               final TimeInForce timeInForce,
                                               final long quantity,
                                               final long priceTicks) {
        if (isWindingDown()) {
            sendsRefusedWhileStopping.incrementAndGet();
            return null;
        }
        final String symbol = instruments[instrument];
        final ClOrdId id;
        try {
            id = connector.submit(new Order(symbol, side, type, timeInForce, quantity, priceTicks, null));
        } catch (final ConnectorNotReadyException e) {
            sendFailures.incrementAndGet();
            return null;
        }
        return orders.add(id, instrument, symbol, side, type == OrderType.MARKET ? 0L : priceTicks, quantity);
    }

    /**
     * Ask the market to cancel a working order. The order stays tracked
     * until the market confirms.
     *
     * @param order the order to cancel
     * @return {@code true} if the request was sent; {@code false} if
     *         the order is not working, already has a request in
     *         flight, or the connector did not send
     */
    protected final boolean cancel(final OpenOrder order) {
        final TrackedOrder tracked = workingAndIdle(order);
        if (tracked == null) {
            return false;
        }
        return sendCancel(tracked);
    }

    /**
     * Ask the market to restate a working limit order.
     *
     * @param order         the order to restate
     * @param newQuantity   the new total order quantity, which must
     *                      exceed what has already filled
     * @param newPriceTicks the new limit price
     * @return {@code true} if the request was sent
     */
    protected final boolean replace(final OpenOrder order, final long newQuantity, final long newPriceTicks) {
        final TrackedOrder tracked = workingAndIdle(order);
        if (tracked == null) {
            return false;
        }
        if (isWindingDown()) {
            sendsRefusedWhileStopping.incrementAndGet();
            return false;
        }
        final ClOrdId requestId;
        try {
            requestId = connector.replace(new ReplaceRequest(
                    tracked.clOrdId(), tracked.instrument(), tracked.side(), OrderType.LIMIT,
                    newQuantity, newPriceTicks));
        } catch (final ConnectorNotReadyException e) {
            sendFailures.incrementAndGet();
            return false;
        }
        orders.setPending(tracked, requestId, true, newQuantity, newPriceTicks);
        return true;
    }

    /**
     * Ask the market to cancel every working order that has no request
     * in flight.
     *
     * @return the number of cancels sent
     */
    protected final int cancelAllOpenOrders() {
        int sent = 0;
        for (int i = 0; i < orders.openCount(); i++) {
            final TrackedOrder order = orders.openAt(i);
            if (!order.hasPendingRequest() && sendCancel(order)) {
                sent++;
            }
        }
        return sent;
    }

    /**
     * Subscribe to market data.
     *
     * @param request what to subscribe to
     * @return {@code true} if the request was sent
     */
    protected final boolean subscribe(final MarketDataSubscriptionRequest request) {
        try {
            connector.subscribe(request);
            return true;
        } catch (final ConnectorNotReadyException e) {
            sendFailures.incrementAndGet();
            LOG.warn("Agent {} could not subscribe to market data ({}); continuing without it",
                    id(), e.getMessage());
            return false;
        }
    }

    /**
     * Subscribe to every instrument this agent trades, in one request.
     *
     * @param depth         book levels to ask for
     * @param includeTrades whether to ask for trades
     * @param incremental   whether to ask for incremental updates
     * @return {@code true} if the request was sent
     */
    protected final boolean subscribeToInstruments(final int depth,
                                                   final boolean includeTrades,
                                                   final boolean incremental) {
        return subscribe(new MarketDataSubscriptionRequest(List.of(instruments), depth, includeTrades, incremental));
    }

    // ---- RFQ, for subclasses (T-0087) ---------------------------------------

    /**
     * Ask dealers for quotes in an instrument.
     *
     * @param instrument the instrument's index
     * @param side       the side the agent would trade on
     * @param quantity   the quantity to quote for
     * @return the request's id, or {@code null} if it was not sent
     */
    protected final @Nullable QuoteReqId requestQuote(final int instrument, final Side side, final long quantity) {
        return requestQuote(instrument, side, quantity, List.of());
    }

    /**
     * Ask for quotes, naming the dealers to ask (T-0122, F-005 R-20); none
     * asks whom the market asks. As {@link #requestQuote(int, Side, long)}
     * otherwise. A null side asks two-way (T-0124, F-005 R-21).
     *
     * @param instrument the instrument's index
     * @param side       the side the agent would trade on, or {@code null} for two-way
     * @param quantity   the quantity to quote for
     * @param dealers    the party ids of the dealers to ask, or none
     * @return the request's id, or {@code null} if it was not sent
     */
    protected final @Nullable QuoteReqId requestQuote(final int instrument, final @Nullable Side side,
                                                      final long quantity,
                                                      final List<String> dealers) {
        return requestQuote(instrument, side, quantity, dealers, 0L);
    }

    /**
     * Ask for quotes, giving the dealers {@code windowNanos} to answer in
     * (T-0129, F-005 R-24), sent as {@code ExpireTime}; 0 for the market's
     * own window. As {@link #requestQuote(int, Side, long, List)} otherwise.
     *
     * @param instrument the instrument's index
     * @param side        the side the agent would trade on, or {@code null} for two-way
     * @param quantity    the quantity to quote for
     * @param dealers     the party ids of the dealers to ask, or none
     * @param windowNanos the dealers' time to answer, or 0
     * @return the request's id, or {@code null} if it was not sent
     */
    protected final @Nullable QuoteReqId requestQuote(final int instrument, final @Nullable Side side,
                                                      final long quantity,
                                                      final List<String> dealers,
                                                      final long windowNanos) {
        if (isWindingDown()) {
            sendsRefusedWhileStopping.incrementAndGet();
            return null;
        }
        try {
            final QuoteReqId id = connector.requestQuote(new RfqRequest(instruments[instrument], side, quantity,
                    dealers, windowNanos));
            // A venue that executes the best quote itself fills under the request's id.
            rfqIds.expect(id.value());
            return id;
        } catch (final ConnectorNotReadyException e) {
            sendFailures.incrementAndGet();
            return null;
        }
    }

    /**
     * Ask for quotes on a list of lines in one request (T-0119, F-005
     * R-19). A venue that executes the best quote itself fills each line
     * under the list's id, so a fill is expected under the id and each
     * line's instrument. A connector that sends no list is counted as a
     * send failure, as one not ready is.
     *
     * @param lines the list's lines
     * @return the list's id, or {@code null} if it was not sent
     */
    protected final @Nullable QuoteReqId requestQuoteList(final List<RfqRequest> lines) {
        if (isWindingDown()) {
            sendsRefusedWhileStopping.incrementAndGet();
            return null;
        }
        try {
            final QuoteReqId id = connector.requestQuoteList(lines);
            sentLists = true;
            rfqIds.expect(id.value());
            for (final RfqRequest line : lines) {
                rfqIds.expect(lineKey(id.value(), line.instrument()));
            }
            return id;
        } catch (final ConnectorNotReadyException | UnsupportedOperationException e) {
            sendFailures.incrementAndGet();
            return null;
        }
    }

    /**
     * Accept a quote shown.
     *
     * @param quote      the quote's id
     * @param instrument the instrument's index
     * @param side       the side the agent trades on
     * @param quantity   the quantity to trade
     * @return the acceptance's id, under which its fill comes, or {@code null} if it was not sent
     */
    protected final @Nullable ClOrdId acceptQuote(final QuoteId quote, final int instrument, final Side side,
                                                 final long quantity) {
        if (isWindingDown()) {
            sendsRefusedWhileStopping.incrementAndGet();
            return null;
        }
        try {
            final ClOrdId id = connector.acceptQuote(new QuoteAcceptance(quote, instruments[instrument], side,
                    quantity));
            rfqIds.expect(id.value());
            return id;
        } catch (final ConnectorNotReadyException e) {
            sendFailures.incrementAndGet();
            return null;
        }
    }

    /**
     * Counter a quote shown at the agent's own price (T-0121, F-005 R-22).
     * A connector that takes no counters is counted as a send failure, as
     * one not ready is.
     *
     * @param quote      the quote's id
     * @param instrument the instrument's index
     * @param side       the side the agent trades on
     * @param quantity   the quantity to trade
     * @param priceTicks the agent's price, in ticks
     * @return the counter's id, under which its fill comes if the dealer accepts, or {@code null} if not sent
     */
    protected final @Nullable ClOrdId counterQuote(final QuoteId quote, final int instrument, final Side side,
                                                  final long quantity, final long priceTicks) {
        if (isWindingDown()) {
            sendsRefusedWhileStopping.incrementAndGet();
            return null;
        }
        try {
            final ClOrdId id = connector.counterQuote(new QuoteCounter(quote, instruments[instrument], side, quantity,
                    priceTicks));
            rfqIds.expect(id.value());
            return id;
        } catch (final ConnectorNotReadyException | UnsupportedOperationException e) {
            sendFailures.incrementAndGet();
            return null;
        }
    }

    /**
     * Accept a counter on one of the agent's own quotes (T-0121): its fill
     * comes under the quote's id, already expected. Allowed while stopping.
     *
     * @param ownQuote   the id of the agent's quote that was countered
     * @param instrument the instrument's index
     * @param priceTicks the counter's price, in ticks
     * @return the accept's id, or {@code null} if it was not sent
     */
    protected final @Nullable ClOrdId acceptCounter(final QuoteId ownQuote, final int instrument,
                                                   final long priceTicks) {
        try {
            return connector.acceptCounter(ownQuote, instruments[instrument], priceTicks);
        } catch (final ConnectorNotReadyException | UnsupportedOperationException e) {
            sendFailures.incrementAndGet();
            return null;
        }
    }

    /**
     * Decline a counter on one of the agent's own quotes (T-0121). Allowed while stopping. Returns whether sent.
     *
     * @param ownQuote   the id of the agent's quote that was countered
     * @param instrument the instrument's index
     * @return whether it was sent
     */
    protected final boolean declineCounter(final QuoteId ownQuote, final int instrument) {
        try {
            connector.declineCounter(ownQuote, instruments[instrument]);
            return true;
        } catch (final ConnectorNotReadyException | UnsupportedOperationException e) {
            sendFailures.incrementAndGet();
            return false;
        }
    }

    /**
     * Re-quote in answer to a counter (T-0121): a revision naming the
     * counter, one-way on the requester's side or, with a null side, two-way.
     *
     * @param request         the request the counter is on
     * @param instrument      the instrument's index
     * @param requesterSide   the requester's side, or {@code null} for two-way
     * @param bidPriceTicks   the bid, in ticks; for one-way, the price
     * @param offerPriceTicks the offer, in ticks; for one-way, as the bid
     * @param quantity        the quantity quoted
     * @param counterId       the id of the counter answered
     * @return the quote's id, or {@code null} if it was not sent
     */
    protected final @Nullable QuoteId sendReQuote(final QuoteReqId request, final int instrument,
                                                  final @Nullable Side requesterSide, final long bidPriceTicks,
                                                  final long offerPriceTicks, final long quantity,
                                                  final String counterId) {
        if (isWindingDown()) {
            sendsRefusedWhileStopping.incrementAndGet();
            return null;
        }
        return send(new DealerQuote(request, instruments[instrument], requesterSide, bidPriceTicks, offerPriceTicks,
                quantity, counterId));
    }

    /**
     * Pass on a quote shown, ending its request. Allowed while stopping. Returns whether it was sent.
     *
     * @param quote      the quote's id
     * @param instrument the instrument's index
     * @return whether it was sent
     */
    protected final boolean passQuote(final QuoteId quote, final int instrument) {
        try {
            connector.passQuote(quote, instruments[instrument]);
            return true;
        } catch (final ConnectorNotReadyException e) {
            sendFailures.incrementAndGet();
            return false;
        }
    }

    /**
     * Quote, or revise a quote, in answer to an invitation.
     *
     * @param request       the invitation's id
     * @param instrument    the instrument's index
     * @param requesterSide the side the requester trades on
     * @param priceTicks    the price, in ticks
     * @param quantity      the quantity quoted
     * @return the quote's id, under which a fill of it comes, or {@code null} if it was not sent
     */
    protected final @Nullable QuoteId sendQuote(final QuoteReqId request, final int instrument,
                                                final Side requesterSide, final long priceTicks,
                                                final long quantity) {
        if (isWindingDown()) {
            sendsRefusedWhileStopping.incrementAndGet();
            return null;
        }
        return send(new DealerQuote(request, instruments[instrument], requesterSide, priceTicks, quantity));
    }

    /**
     * Quote, or revise a quote, on both sides, in answer to a two-way
     * invitation (T-0124, F-005 R-21).
     *
     * @param request         the invitation's id
     * @param instrument      the instrument's index
     * @param bidPriceTicks   the bid, in ticks
     * @param offerPriceTicks the offer, in ticks
     * @param quantity        the quantity quoted on each side
     * @return the quote's id, under which a fill of it comes, or {@code null} if it was not sent
     */
    protected final @Nullable QuoteId sendTwoWayQuote(final QuoteReqId request, final int instrument,
                                                      final long bidPriceTicks, final long offerPriceTicks,
                                                      final long quantity) {
        if (isWindingDown()) {
            sendsRefusedWhileStopping.incrementAndGet();
            return null;
        }
        return send(DealerQuote.twoWay(request, instruments[instrument], bidPriceTicks, offerPriceTicks, quantity));
    }

    /**
     * How long {@code quote} is to be good from its sending, in
     * nanoseconds, sent as {@code ValidUntilTime} (T-0129, F-005 R-24); 0,
     * the default, for none. Asked of every quote, revision and re-quote
     * the helpers send.
     *
     * @param quote the quote about to be sent
     * @return its life in nanoseconds, or 0 for none
     */
    protected long quoteLifeNanos(final DealerQuote quote) {
        return 0L;
    }

    /**
     * Quotes, revisions and re-quotes it sent with a life (T-0129, F-005 R-24).
     *
     * @return the count, safe to read from any thread
     */
    public final long quotesTimed() {
        return quotesTimed.get();
    }

    private @Nullable QuoteId send(final DealerQuote quote) {
        try {
            final long life = quoteLifeNanos(quote);
            final QuoteId id = connector.sendQuote(life > 0L ? quote.withLife(life) : quote);
            if (life > 0L) {
                quotesTimed.incrementAndGet();
            }
            rfqIds.expect(id.value());
            return id;
        } catch (final ConnectorNotReadyException e) {
            sendFailures.incrementAndGet();
            return null;
        }
    }

    /**
     * Ask where everything of the session's in an instrument stands
     * (T-0131, F-005 R-18): a {@code QuoteStatusRequest}. Refused while
     * stopping, as a new request is: the stop abandons a recovery.
     *
     * @param instrument the instrument's index
     * @return the status request's id, which each report of the answer carries, or {@code null} if it was not sent
     */
    protected final @Nullable QuoteStatusReqId requestQuoteStatus(final int instrument) {
        if (isWindingDown()) {
            sendsRefusedWhileStopping.incrementAndGet();
            return null;
        }
        try {
            return connector.requestQuoteStatus(instruments[instrument]);
        } catch (final ConnectorNotReadyException e) {
            sendFailures.incrementAndGet();
            return null;
        }
    }

    /**
     * Whether the {@code READY} that ended the latest drop came after the
     * order-entry session (in shared mode the one session) logged on
     * again (T-0131, F-003 R-25). Read it in {@link #onReconnected}: false
     * there means only the market-data session dropped.
     *
     * @return whether order entry logged on again in the latest reconnect
     */
    protected final boolean orderEntryReconnected() {
        return orderEntryReconnected;
    }

    /**
     * Withdraw a quote. Allowed while stopping. Returns whether it was sent.
     *
     * @param request    the request the quote answered
     * @param quote      the quote's id
     * @param instrument the instrument's index
     * @return whether it was sent
     */
    protected final boolean withdrawQuote(final QuoteReqId request, final QuoteId quote, final int instrument) {
        try {
            connector.withdrawQuote(request, quote, instruments[instrument]);
            return true;
        } catch (final ConnectorNotReadyException e) {
            sendFailures.incrementAndGet();
            return false;
        }
    }

    /**
     * Decline an invitation, in an instrument this agent may not trade (a
     * venue invites every dealer). Allowed while stopping. Returns whether it was sent.
     *
     * @param request    the invitation's id
     * @param instrument the invitation's symbol
     * @return whether it was sent
     */
    protected final boolean declineRequest(final QuoteReqId request, final String instrument) {
        try {
            connector.declineRequest(request, instrument);
            return true;
        } catch (final ConnectorNotReadyException e) {
            sendFailures.incrementAndGet();
            return false;
        }
    }

    /**
     * An RFQ fill has been applied to the agent's position (T-0087).
     *
     * @param instrument the instrument's index
     * @param side       the agent's side of the fill
     * @param quantity   the quantity filled
     * @param priceTicks the fill's price, in ticks
     * @param clOrdId the report's id: an acceptance's, a quote's, or a request's
     */
    protected void onRfqFill(final int instrument,
                             final Side side,
                             final long quantity,
                             final long priceTicks,
                             final ClOrdId clOrdId) { }

    /**
     * Called after this class has counted a business reject (T-0087).
     *
     * @param e the reject
     */
    protected void afterBusinessReject(final BusinessRejectEvent e) { }

    // ---- hooks, for subclasses ---------------------------------------------

    /**
     * A fill has been applied to the agent's position.
     *
     * @param instrument the instrument's index
     * @param side       the agent's side of the fill
     * @param quantity   the quantity filled
     * @param priceTicks the fill's price, in ticks
     * @param order the order that filled, or {@code null} if the fill
     *              was for an order this agent was not tracking
     */
    protected void onFill(final int instrument,
                          final Side side,
                          final long quantity,
                          final long priceTicks,
                          final @Nullable OpenOrder order) { }

    /**
     * A working order has finished: filled, cancelled, rejected,
     * expired, or found to be gone from the market. The view is valid
     * for the duration of this call and not after.
     *
     * @param order the order that has finished
     */
    protected void onOrderClosed(final OpenOrder order) { }

    /**
     * The connector is {@code READY} again after having been {@code
     * DEGRADED}. The default cancels every working order. The market
     * resends what it reported while the session was down, if it keeps
     * the session's numbers (F-003 R-20), but a request sent just before
     * the drop may never have reached it, and a market that starts the
     * session afresh resends nothing, so the agent cannot know which of
     * its orders still exist, and each cancel is
     * answered either way — a confirmation for an order that was still
     * working, a reject for one that was not, on which it is dropped.
     * Outside a reconnect, a "too late" reject does not drop the order:
     * the report that finished it is on its way and closes it.
     */
    protected void onReconnected() {
        for (int i = 0; i < orders.openCount(); i++) {
            final TrackedOrder order = orders.openAt(i);
            // A request in flight when the session dropped will never be answered.
            orders.clearPending(order);
            order.markReconciling();
            sendCancel(order);
        }
    }

    /**
     * Called after this class has processed an execution report.
     *
     * @param e the report
     */
    protected void afterExecutionReport(final ExecutionReportEvent e) { }

    /**
     * Called after this class has processed a cancel reject.
     *
     * @param e the reject
     */
    protected void afterOrderCancelReject(final OrderCancelRejectEvent e) { }

    /**
     * Called after this class has taken a market-data update into its market view.
     *
     * @param e the update
     */
    protected void afterMarketData(final MarketDataEvent e) { }

    /**
     * Called after this class has recorded a change of an instrument's
     * trading phase, for an agent aware of phases (T-0088).
     *
     * @param instrument the instrument's index
     * @param phase      the instrument's new phase
     */
    protected void afterTradingPhase(final int instrument, final Phase phase) { }

    /**
     * Called after this class has processed a connector state change.
     *
     * @param state the new state, or {@code null} if the event named
     *              one this version does not know
     */
    protected void afterSessionState(final @Nullable MarketConnectorState state) { }

    // ---- Agent handlers ----------------------------------------------------

    @Override
    public final void onExecutionReport(final ExecutionReportEvent e) {
        if (e.previouslyQuoted() || rfqIds.knows(e.clOrdId().value())) {
            // An RFQ report: no order carries its id (T-0087, F-005 R-15).
            applyRfqReport(e);
            afterExecutionReport(e);
            return;
        }
        final TrackedOrder order = orders.find(e);
        if (order == null) {
            untrackedReports.incrementAndGet();
        }
        switch (e.execType()) {
            case NEW, PENDING_NEW -> {
                if (order != null) {
                    order.acknowledge(e.leavesQty());
                }
            }
            case TRADE, FILL, PARTIAL_FILL -> applyFill(order, e);
            case REPLACED -> {
                if (order != null) {
                    orders.applyReplace(order, e.clOrdId(), e.leavesQty());
                }
            }
            case CANCELED, REJECTED, EXPIRED, DONE_FOR_DAY -> {
                if (order != null) {
                    closeOrder(order);
                }
            }
            default -> {
                // Pending and informational reports change nothing this class tracks.
            }
        }
        afterExecutionReport(e);
    }

    @Override
    public final void onOrderCancelReject(final OrderCancelRejectEvent e) {
        TrackedOrder order = orders.findByPendingRequest(e.clOrdId());
        if (order == null) {
            order = orders.findById(e.origClOrdId());
        }
        if (order != null) {
            orders.clearPending(order);
            final boolean unknown = e.rejectReason() == CXL_REJ_UNKNOWN_ORDER;
            final boolean finished = e.rejectReason() == CXL_REJ_TOO_LATE;
            if (unknown || (finished && order.isReconciling())) {
                // The market has no such working order, and no report is coming
                // to say why: either it never knew the order, or the reports
                // were sent while the session was down. It is gone.
                ordersGoneAtMarket.incrementAndGet();
                LOG.warn("Agent {}: order {} is no longer at the market ({}){}", id(), order.clOrdId(), e.text(),
                        order.isReconciling() ? "; found on reconnect" : "");
                closeOrder(order);
            } else if (finished) {
                // The order finished just as the request went out. The fill or
                // cancel that finished it comes from another part of the market
                // and can arrive after this reject; it will close the order.
                LOG.info("Agent {}: request {} for order {} refused as too late ({}); awaiting the order's "
                        + "final report, leaves={} cum={}", id(), e.clOrdId(), order.clOrdId(), e.text(),
                        order.leavesQty(), order.cumQty());
                order.markAwaitingFinalReport(kernel().currentTime());
            }
        }
        afterOrderCancelReject(e);
    }

    @Override
    public final void onMarketData(final MarketDataEvent e) {
        final int instrument = indexOf(e.instrument());
        if (instrument >= 0) {
            bidLevels[instrument] = copyLevels(e.bids(), bidPrices[instrument], bidSizes[instrument]);
            askLevels[instrument] = copyLevels(e.asks(), askPrices[instrument], askSizes[instrument]);
            if (e.lastTradeQty() > 0L) {
                // A market may say nothing of an instrument in continuous trading (T-0088): a trade seen
                // arriving while it is taken to trade in its regular session counts as trading since it
                // was last closed, so that the next call is the closing one. So does one seen in a call: a
                // cross, or, in the market data restored after a reconnect, which comes before the answer to
                // the status request, a trade made while the sessions were down, which a drop in the
                // opening call and a return in the closing call would otherwise leave taken for the opening.
                final Phase held = phases[instrument];
                if (seenMarketData[instrument] && (held == Phase.TRADING || held == Phase.CALL)
                        && (e.lastTradePriceTicks() != lastTradePrice[instrument]
                                || e.lastTradeQty() != lastTradeQuantity[instrument])) {
                    tradedSinceClosed[instrument] = true;
                }
                lastTradePrice[instrument] = e.lastTradePriceTicks();
                lastTradeQuantity[instrument] = e.lastTradeQty();
                lastTrades.setRelease(instrument, e.lastTradePriceTicks());
            }
            seenMarketData[instrument] = true;
            bestBids.setRelease(instrument, bidLevels[instrument] == 0 ? NO_PRICE : bidPrices[instrument][0]);
            bestAsks.setRelease(instrument, askLevels[instrument] == 0 ? NO_PRICE : askPrices[instrument][0]);
            final long mark;
            if (bidLevels[instrument] > 0 && askLevels[instrument] > 0) {
                mark = bidPrices[instrument][0] + askPrices[instrument][0];
            } else {
                mark = lastTradeQuantity[instrument] == 0L ? NO_PRICE : 2L * lastTradePrice[instrument];
            }
            marks.setRelease(instrument, mark);
        }
        afterMarketData(e);
    }

    /**
     * Records the instrument's trading phase (T-0088). A status that is
     * news rather than a change of phase, or one FIX 4.4 does not define,
     * changes nothing.
     */
    @Override
    public final void onTradingStatus(final TradingStatusEvent e) {
        final int instrument = indexOf(e.instrument());
        final Phase phase = e.phase();
        if (instrument < 0 || phase == Phase.INFORMATION || phase == Phase.UNKNOWN) {
            return;
        }
        final Phase previous = phases[instrument];
        phaseHeard[instrument] = true;
        phases[instrument] = phase;
        if (phase == Phase.TRADING) {
            tradedSinceClosed[instrument] = true;
        } else if (phase == Phase.CLOSED) {
            tradedSinceClosed[instrument] = false;
        } else if (phase == Phase.CALL) {
            recordCall(instrument, e, previous);
        } else if (phase == Phase.EXTENDED && TradingStatusEvent.PRE_TRADING.equals(e.tradingSessionSubId())) {
            // Pre-market: a new trading day has begun, whether or not the market said it closed.
            tradedSinceClosed[instrument] = false;
        }
        publishedPhases.setRelease(instrument, (phaseCode(phase) << PHASE_SHIFT)
                | (closingCall[instrument] ? CLOSING_CALL_BIT : 0)
                | (reopeningCall[instrument] ? REOPENING_CALL_BIT : 0));
        if (phaseBehaviour.aware()) {
            afterTradingPhase(instrument, phase);
        }
    }

    /** Records what kind of call the instrument has entered, from the market's word or, without it, its history. */
    private void recordCall(final int instrument, final TradingStatusEvent e, final Phase previous) {
        if (e.saysOpening() || e.saysClosing() || e.saysIntradayAuction()
                || TradingStatusEvent.PRE_TRADING.equals(e.tradingSessionSubId())) {
            // The market's word decides; a call in the pre-trading session is the opening one, of a new day.
            reopeningCall[instrument] = e.saysIntradayAuction();
            closingCall[instrument] = e.saysClosing();
            if (TradingStatusEvent.PRE_TRADING.equals(e.tradingSessionSubId())) {
                tradedSinceClosed[instrument] = false;
            }
        } else {
            // Without it: a call after a halt reopens the instrument, and one call following another keeps
            // what it was; otherwise it is the close's if the instrument has traded since it was closed.
            reopeningCall[instrument] = previous == Phase.HALTED
                    || (previous == Phase.CALL && reopeningCall[instrument]);
            closingCall[instrument] = !reopeningCall[instrument] && tradedSinceClosed[instrument];
        }
    }

    /** A phase's code in a published phase: its place in {@link #PHASES}, which decodes it. */
    private static int phaseCode(final Phase phase) {
        for (int code = 0; code < PHASES.length; code++) {
            if (PHASES[code] == phase) {
                return code;
            }
        }
        throw new IllegalArgumentException("not a phase: " + phase);
    }

    @Override
    public final void onSessionState(final SessionStateEvent e) {
        final MarketConnectorState state = parseState(e.newState());
        if (state == MarketConnectorState.DEGRADED) {
            degradedSinceReady = true;
        } else if (state == MarketConnectorState.READY && degradedSinceReady) {
            degradedSinceReady = false;
            orderEntryReconnected = e.orderEntryReconnected();
            onReconnected();
        }
        afterSessionState(state);
    }

    @Override
    public final void onBusinessReject(final BusinessRejectEvent e) {
        businessRejects.incrementAndGet();
        LOG.debug("Agent {}: business reject of {} {} ({}): {}", id(), e.refMsgType(), e.refId(), e.reason(),
                e.text());
        afterBusinessReject(e);
    }

    /** Cancels the agent's working orders. A subclass that overrides this should call {@code super}. */
    @Override
    public void onStop(final StopContext ctx) {
        cancelAllOpenOrders();
    }

    // ---- internals ---------------------------------------------------------

    /**
     * Whether the kernel is stopping this agent, or has stopped or failed it. Cancels are still allowed then.
     *
     * @return whether the agent is stopping, stopped or failed
     */
    protected final boolean isWindingDown() {
        final LifecycleState state = state();
        return state == LifecycleState.STOPPING || state == LifecycleState.STOPPED
                || state == LifecycleState.FAILED;
    }

    private void applyFill(final @Nullable TrackedOrder order, final ExecutionReportEvent e) {
        final int instrument = indexOf(e.instrument());
        final long quantity;
        if (order == null) {
            // Nothing to measure against; take the report's own fill quantity.
            quantity = e.lastQty();
            untrackedFills.incrementAndGet();
        } else {
            // A fill may arrive under the id of a cancel or replace still awaiting
            // its answer. That says nothing about the answer: the market can report
            // such a fill and then refuse the request, after which the order is
            // known by its old id again. So the order keeps its id until told.
            // Measured from the cumulative quantity, so a report sent twice
            // — as a market may after a reconnect — is counted once.
            quantity = e.cumQty() - order.cumQty();
            if (quantity <= 0L) {
                duplicateFillReports.incrementAndGet();
                return;
            }
            order.fill(e.cumQty(), e.leavesQty());
        }
        if (quantity > 0L && instrument >= 0) {
            positions.applyFill(instrument, e.side(), quantity, e.lastPriceTicks());
            onFill(instrument, e.side(), quantity, e.lastPriceTicks(), order);
        }
        if (order != null && e.leavesQty() == 0L) {
            closeOrder(order);
        }
    }

    private void applyRfqReport(final ExecutionReportEvent e) {
        final ExecType type = e.execType();
        if (type != ExecType.TRADE && type != ExecType.FILL && type != ExecType.PARTIAL_FILL) {
            // A refused acceptance, or a status: nothing of the position changes.
            return;
        }
        // A list's line filled under the list's id is measured by the id and its instrument (T-0119).
        String key = e.clOrdId().value();
        if (sentLists) {
            final String line = lineKey(key, e.instrument());
            if (rfqIds.knows(line)) {
                key = line;
            }
        }
        final long quantity = rfqIds.take(key, e.cumQty());
        if (quantity <= 0L) {
            duplicateFillReports.incrementAndGet();
            return;
        }
        final int instrument = indexOf(e.instrument());
        if (instrument < 0) {
            untrackedFills.incrementAndGet();
            return;
        }
        rfqFills.incrementAndGet();
        positions.applyFill(instrument, e.side(), quantity, e.lastPriceTicks());
        onRfqFill(instrument, e.side(), quantity, e.lastPriceTicks(), e.clOrdId());
    }

    /** The key a list's line is filled under, the list's id and the line's instrument. */
    private static String lineKey(final String id, final String instrument) {
        return id + '\u0000' + instrument;
    }

    private void closeOrder(final TrackedOrder order) {
        onOrderClosed(order);
        orders.close(order);
    }

    private boolean sendCancel(final TrackedOrder order) {
        final ClOrdId requestId;
        try {
            requestId = connector.cancel(new CancelRequest(
                    order.clOrdId(), order.instrument(), order.side(), Math.max(1L, order.quantity())));
        } catch (final ConnectorNotReadyException e) {
            sendFailures.incrementAndGet();
            return false;
        }
        orders.setPending(order, requestId, false, 0L, 0L);
        return true;
    }

    /** The tracked order behind a view, if it is still working and has no request in flight. */
    private @Nullable TrackedOrder workingAndIdle(final OpenOrder order) {
        final TrackedOrder tracked = orders.findById(order.clOrdId());
        if (tracked == null || tracked != order || tracked.hasPendingRequest()) {
            return null;
        }
        return tracked;
    }

    private static int copyLevels(final List<MarketDataEvent.DepthLevel> levels,
                                  final long[] prices,
                                  final long[] sizes) {
        final int n = Math.min(levels.size(), MAX_DEPTH);
        for (int i = 0; i < n; i++) {
            final MarketDataEvent.DepthLevel level = levels.get(i);
            prices[i] = level.priceTicks();
            sizes[i] = level.quantity();
        }
        return n;
    }

    private static @Nullable MarketConnectorState parseState(final String name) {
        for (final MarketConnectorState state : STATES) {
            if (state.name().equals(name)) {
                return state;
            }
        }
        return null;
    }
}
