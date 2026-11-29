/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agents.core;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.concurrent.atomic.AtomicIntegerArray;

import org.agrona.collections.IntArrayList;
import org.agrona.collections.Object2IntHashMap;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.BusinessRejectEvent;
import com.soliscode.simulator.agent.api.ClOrdId;
import com.soliscode.simulator.agent.api.ExecType;
import com.soliscode.simulator.agent.api.ExecutionReportEvent;
import com.soliscode.simulator.agent.api.MarketConnector;
import com.soliscode.simulator.agent.api.MarketConnectorState;
import com.soliscode.simulator.agent.api.PrivateSignal;
import com.soliscode.simulator.agent.api.QuoteEvent;
import com.soliscode.simulator.agent.api.QuoteId;
import com.soliscode.simulator.agent.api.QuoteReqId;
import com.soliscode.simulator.agent.api.QuoteRequestEvent;
import com.soliscode.simulator.agent.api.QuoteRequestRejectEvent;
import com.soliscode.simulator.agent.api.QuoteStatusEvent;
import com.soliscode.simulator.agent.api.QuoteStatusReqId;
import com.soliscode.simulator.agent.api.RfqEvent;
import com.soliscode.simulator.agent.api.RfqRequest;
import com.soliscode.simulator.agent.api.Side;
import com.soliscode.simulator.agent.api.StartContext;
import com.soliscode.simulator.agent.api.StopContext;
import com.soliscode.simulator.agent.api.WakeupContext;
import com.soliscode.simulator.agents.core.RfqShownQuotes.Shown;

/**
 * A client that asks dealers for prices and trades with the best, as an
 * asset manager does on a dealer-to-client venue (T-0087, F-005 R-16).
 *
 * <p>At the arrivals of a Poisson process it asks for quotes in one of
 * its instruments, at most one request open in each. {@code quoteWait}
 * after asking it chooses the best live quote for its side and accepts it
 * if the price is within {@code maxCostTicks} of its estimate of the
 * value, or passes on it; with no quote by then, it chooses {@code
 * quoteGather} after the first that comes, so that quotes shown together
 * are chosen among. With none at all it sends nothing: FIX 4.4 passes on
 * a quote, and the market ends the request. Its estimate comes from its
 * private observations of the fundamental value ({@code ValueEstimates}).
 * It reads no market data and acts on no trading phase.
 *
 * <p>After its order-entry session comes back it asks the market where
 * its open requests stand, takes up those the market reports open, and
 * ends the rest ({@code RfqRecovery}, T-0131, F-005 R-18).
 *
 * <p>Given a {@link Panel}, it names the dealers it asks on each request,
 * drawn from its panel by relationship and by each dealer's record with
 * it during the run (T-0122, F-005 R-20); without one it names none.
 */
public class RfqRequesterAgent extends RfqRequesterCounts {

    static final String ARRIVAL_TAG = "rfq-arrival";
    static final String CHOOSE_TAG = "rfq-choose";
    /** Fewest dealers a request asks when its settings give none (F-005 R-20). */
    static final int DEFAULT_DEALERS_MIN = 3;
    /** Most dealers a request asks when its settings give none. */
    static final int DEFAULT_DEALERS_MAX = 5;

    private static final Logger LOG = LoggerFactory.getLogger(RfqRequesterAgent.class);
    private static final double NANOS_PER_SECOND = 1_000_000_000.0;
    private static final long NONE = Long.MIN_VALUE;
    private static final int MISSING = -1;
    private static final char KEY_SEPARATOR = '\u0000';

    private final Random rng;
    private final Timing timing;
    private final Lists lists;
    private final Parameters[] parameters;
    private final ValueEstimates values;

    // Dealer selection (T-0122, F-005 R-20), by each dealer's index in the panel.
    private final Panel panel;
    /** Its panel's weights and records, by which it chooses whom to ask (T-0122). */
    private final RfqDealerChoice choice;
    private final Object2IntHashMap<String> byParty = new Object2IntHashMap<>(MISSING);
    /** The panel dealers each instrument's request named. */
    private final List<IntArrayList> namedDealers;
    /** Whether the market refused the instrument's request, which leaves the record as it was. */
    private final boolean[] refusedByMarket;

    // Two-way (T-0124, F-005 R-21).
    private final TwoWay twoWay;
    /** Each instrument's chance a single request is two-way: its size and bid-offer are fixed. */
    private final double[] twoWayChance;
    /** Whether the instrument's open request was asked two-way. */
    private final boolean[] askedTwoWay;

    // Counters (T-0121, F-005 R-22).
    private final Counters counters;
    /** Each instrument's chance a single request's best quote within the margin is countered. */
    private final double[] counterChance;
    /** The same, for a list's line, at its line size. */
    private final double[] lineCounterChance;
    /** The instrument's request's counter while it is unanswered: its id, the request's fill if accepted. */
    private final @Nullable ClOrdId[] counter;
    /** The quote the counter names. */
    private final @Nullable QuoteId[] countered;
    /** Whether the request has countered: it counters at most once. */
    private final boolean[] counterUsed;
    /** When the countered quote was reported removed or expired, while no re-quote has come; NONE otherwise. */
    private final long[] counterGoneAt;
    private final Object2IntHashMap<String> byCounter = new Object2IntHashMap<>(MISSING);

    // One request per instrument, at most.
    private final @Nullable QuoteReqId[] request;
    /** Whether a request is open in each instrument, 1 or 0, for {@link #hasOpenRequest}: any thread's (T-0155). */
    private final AtomicIntegerArray requestOpen;
    private final Side[] side;
    private final long[] size;
    private final long[] sentAt;
    private final long[] chooseAt;
    private final @Nullable ClOrdId[] acceptance;
    private final @Nullable QuoteId[] accepted;
    private final List<RfqShownQuotes> shown;
    /** Whether the instrument's request is a list's line (T-0119, F-005 R-19). */
    private final boolean[] inList;
    /** The instruments each request holds: one for a single request, a list's lines for a list. */
    private final Map<String, IntArrayList> byRequest = new HashMap<>();
    /** A line's own QuoteID, from its acknowledgement, by which a report without its instrument may name it. */
    private final @Nullable String[] lineQuote;
    private final Object2IntHashMap<String> byLineQuote = new Object2IntHashMap<>(MISSING);
    private final Object2IntHashMap<String> byQuote = new Object2IntHashMap<>(MISSING);
    private final Object2IntHashMap<String> byAcceptance = new Object2IntHashMap<>(MISSING);


    /** The recovery after a reconnect of order entry, while one runs. */
    private @Nullable RfqRecovery recovery;

    /**
     * A requester in several instruments, each with its own settings.
     *
     * @param idArg                  the agent's identity
     * @param connectorArg           the agent's connection to the market
     * @param instrumentsArg         the instruments it trades, by index
     * @param rngArg                 its source of randomness
     * @param timingArg              its timing, the same for all its instruments
     * @param parametersByInstrument settings for each instrument, by symbol; exactly the instruments in
     *                               {@code instrumentsArg}
     */
    public RfqRequesterAgent(final AgentId idArg,
                             final MarketConnector connectorArg,
                             final List<String> instrumentsArg,
                             final Random rngArg,
                             final Timing timingArg,
                             final Map<String, Parameters> parametersByInstrument) {
        this(idArg, connectorArg, instrumentsArg, rngArg, timingArg, Lists.NONE, parametersByInstrument);
    }

    /**
     * A requester that sends some of its requests as lists (T-0119, F-005 R-19).
     *
     * @param idArg                  the agent's identity
     * @param connectorArg           the agent's connection to the market
     * @param instrumentsArg         the instruments it trades, by index
     * @param rngArg                 its source of randomness
     * @param timingArg              its timing, the same for all its instruments
     * @param listsArg               how many of its requests are lists, and their shape; {@link Lists#NONE} for none
     * @param parametersByInstrument settings for each instrument, by symbol; exactly the instruments in
     *                               {@code instrumentsArg}
     */
    public RfqRequesterAgent(final AgentId idArg,
                             final MarketConnector connectorArg,
                             final List<String> instrumentsArg,
                             final Random rngArg,
                             final Timing timingArg,
                             final Lists listsArg,
                             final Map<String, Parameters> parametersByInstrument) {
        this(idArg, connectorArg, instrumentsArg, rngArg, timingArg, listsArg, Panel.NONE, parametersByInstrument);
    }

    /**
     * A requester that chooses the dealers it asks from its panel (T-0122, F-005 R-20).
     *
     * @param idArg                  the agent's identity
     * @param connectorArg           the agent's connection to the market
     * @param instrumentsArg         the instruments it trades, by index
     * @param rngArg                 its source of randomness
     * @param timingArg              its timing, the same for all its instruments
     * @param listsArg               how many of its requests are lists, and their shape; {@link Lists#NONE} for none
     * @param panelArg               its panel, in rank order; {@link Panel#NONE} to name no dealer
     * @param parametersByInstrument settings for each instrument, by symbol; exactly the instruments in
     *                               {@code instrumentsArg}
     */
    public RfqRequesterAgent(final AgentId idArg,
                             final MarketConnector connectorArg,
                             final List<String> instrumentsArg,
                             final Random rngArg,
                             final Timing timingArg,
                             final Lists listsArg,
                             final Panel panelArg,
                             final Map<String, Parameters> parametersByInstrument) {
        this(idArg, connectorArg, instrumentsArg, rngArg, timingArg, listsArg, panelArg, TwoWay.NONE,
                parametersByInstrument);
    }

    /**
     * A requester that sometimes asks two-way (T-0124, F-005 R-21).
     *
     * @param idArg                  the agent's identity
     * @param connectorArg           the agent's connection to the market
     * @param instrumentsArg         the instruments it trades, by index
     * @param rngArg                 its source of randomness
     * @param timingArg              its timing, the same for all its instruments
     * @param listsArg               how many of its requests are lists, and their shape; {@link Lists#NONE} for none
     * @param panelArg               its panel, in rank order; {@link Panel#NONE} to name no dealer
     * @param twoWayArg              how often it asks two-way; {@link TwoWay#NONE} for never. With a share,
     *                               every instrument's {@code bidOfferBps} must be above 0
     * @param parametersByInstrument settings for each instrument, by symbol; exactly the instruments in
     *                               {@code instrumentsArg}
     */
    public RfqRequesterAgent(final AgentId idArg,
                             final MarketConnector connectorArg,
                             final List<String> instrumentsArg,
                             final Random rngArg,
                             final Timing timingArg,
                             final Lists listsArg,
                             final Panel panelArg,
                             final TwoWay twoWayArg,
                             final Map<String, Parameters> parametersByInstrument) {
        this(idArg, connectorArg, instrumentsArg, rngArg, timingArg, listsArg, panelArg, twoWayArg, Counters.NONE,
                parametersByInstrument);
    }

    /**
     * A requester that sometimes counters a quote (T-0121, F-005 R-22).
     *
     * @param idArg                  the agent's identity
     * @param connectorArg           the agent's connection to the market
     * @param instrumentsArg         the instruments it trades, by index
     * @param rngArg                 its source of randomness
     * @param timingArg              its timing, the same for all its instruments
     * @param listsArg               how many of its requests are lists, and their shape; {@link Lists#NONE} for none
     * @param panelArg               its panel, in rank order; {@link Panel#NONE} to name no dealer
     * @param twoWayArg              how often it asks two-way; {@link TwoWay#NONE} for never. With a share,
     *                               every instrument's {@code bidOfferBps} must be above 0
     * @param countersArg            how often it counters; {@link Counters#NONE} for never. With a share, every
     *                               instrument's {@code bidOfferBps} and {@code counterMarginTicks} must be above 0
     * @param parametersByInstrument settings for each instrument, by symbol; exactly the instruments in
     *                               {@code instrumentsArg}
     * @throws IllegalArgumentException if the settings do not fit together, naming what is at fault
     */
    public RfqRequesterAgent(final AgentId idArg,
                             final MarketConnector connectorArg,
                             final List<String> instrumentsArg,
                             final Random rngArg,
                             final Timing timingArg,
                             final Lists listsArg,
                             final Panel panelArg,
                             final TwoWay twoWayArg,
                             final Counters countersArg,
                             final Map<String, Parameters> parametersByInstrument) {
        super(idArg, connectorArg, instrumentsArg);
        this.counters = Objects.requireNonNull(countersArg, "counters");
        this.panel = Objects.requireNonNull(panelArg, "panel");
        this.twoWay = Objects.requireNonNull(twoWayArg, "twoWay");
        this.rng = Objects.requireNonNull(rngArg, "rng");
        this.timing = Objects.requireNonNull(timingArg, "timing");
        this.lists = Objects.requireNonNull(listsArg, "lists");
        if (lists.share() > 0.0 && lists.chooseAfterNanos() >= timing.requestTimeoutNanos()) {
            throw new IllegalArgumentException("a list's quoteWait or window must be shorter than requestTimeout");
        }
        this.parameters = perInstrument("RfqRequesterAgent", instrumentsArg, parametersByInstrument)
                .toArray(Parameters[]::new);
        requireWindowsWithinTimeout(parameters, instrumentsArg, timing);
        final int n = parameters.length;
        final ValueModel[] models = new ValueModel[n];
        for (int i = 0; i < n; i++) {
            models[i] = parameters[i].value();
        }
        this.values = new ValueEstimates(models);
        this.request = new QuoteReqId[n];
        this.requestOpen = new AtomicIntegerArray(n);
        this.side = new Side[n];
        this.size = new long[n];
        this.sentAt = new long[n];
        this.chooseAt = new long[n];
        this.acceptance = new ClOrdId[n];
        this.accepted = new QuoteId[n];
        this.shown = new ArrayList<>(n);
        this.inList = new boolean[n];
        this.lineQuote = new String[n];
        for (int i = 0; i < n; i++) {
            shown.add(new RfqShownQuotes());
            chooseAt[i] = NONE;
        }
        this.choice = new RfqDealerChoice(panel);
        for (int d = 0; d < panel.partyIds().size(); d++) {
            byParty.put(panel.partyIds().get(d), d);
        }
        this.namedDealers = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            namedDealers.add(new IntArrayList());
        }
        this.refusedByMarket = new boolean[n];
        this.twoWayChance = twoWayChances(twoWay, parameters, instrumentsArg);
        this.askedTwoWay = new boolean[n];
        this.counterChance = new double[n];
        this.lineCounterChance = new double[n];
        this.counter = new ClOrdId[n];
        this.countered = new QuoteId[n];
        this.counterUsed = new boolean[n];
        this.counterGoneAt = new long[n];
        for (int i = 0; i < n; i++) {
            counterGoneAt[i] = NONE;
            if (counters.share() > 0.0 && !(parameters[i].bidOfferBps() > 0.0
                    && parameters[i].counterMarginTicks() > 0.0)) {
                throw new IllegalArgumentException("countering needs a bid-offer and a margin above 0 for "
                        + instrumentsArg.get(i));
            }
            counterChance[i] = counters.chance(parameters[i].orderSize(), parameters[i].bidOfferBps());
            lineCounterChance[i] = counters.chance(parameters[i].listOrderSize(), parameters[i].bidOfferBps());
        }
    }

    /** Each instrument's response window must end before the request is forgotten (T-0129). */
    private static void requireWindowsWithinTimeout(final Parameters[] parameters, final List<String> instruments,
                                                    final Timing timing) {
        for (int i = 0; i < parameters.length; i++) {
            if (parameters[i].responseWindowNanos() >= timing.requestTimeoutNanos()) {
                throw new IllegalArgumentException("the window for " + instruments.get(i)
                        + " must be shorter than requestTimeout");
            }
        }
    }

    /** Each instrument's chance a single request is two-way (T-0124), which needs a bid-offer above 0 if any is. */
    private static double[] twoWayChances(final TwoWay twoWay, final Parameters[] parameters,
                                          final List<String> instruments) {
        final double[] chances = new double[parameters.length];
        for (int i = 0; i < parameters.length; i++) {
            if (twoWay.share() > 0.0 && !(parameters[i].bidOfferBps() > 0.0)) {
                throw new IllegalArgumentException("asking two-way needs a bid-offer above 0 for "
                        + instruments.get(i));
            }
            chances[i] = twoWay.chance(parameters[i].orderSize(), parameters[i].bidOfferBps());
        }
        return chances;
    }

    /**
     * The chance a single request's best quote within the margin is countered (T-0121).
     *
     * @param instrument the instrument's index
     * @return the chance, from 0 to 1
     */
    public final double counterChance(final int instrument) {
        return counterChance[instrument];
    }

    /**
     * The chance a single request in the instrument is two-way (T-0124, F-005 R-21).
     *
     * @param instrument the instrument's index
     * @return the chance, from 0 to 1
     */
    public final double twoWayChance(final int instrument) {
        return twoWayChance[instrument];
    }

    /** {@return its panel (T-0122), in rank order; empty without one} */
    public final Panel panel() {
        return panel;
    }

    /**
     * A panel dealer's record with it so far (T-0122, F-005 R-20); null for
     * a party id not in its panel.
     *
     * @param partyId the dealer's party id
     * @return its record, or {@code null}
     */
    public final @Nullable DealerRecord record(final String partyId) {
        final int d = byParty.getValue(partyId);
        return d == MISSING ? null : choice.record(d);
    }

    /**
     * Whether a request of its own is open in the instrument.
     *
     * @param instrument the instrument's index
     * @return whether a request is open in it
     */
    public final boolean hasOpenRequest(final int instrument) {
        return requestOpen.getAcquire(instrument) != 0;
    }

    /**
     * Its estimate of the instrument's value, in ticks.
     *
     * @param instrument the instrument's index
     * @return the estimate, in ticks
     */
    public final double estimate(final int instrument) {
        return values.estimate(instrument);
    }

    @Override
    public List<ClOrdId> rfqAnswersDue() {
        final List<ClOrdId> due = new ArrayList<>();
        for (final ClOrdId id : acceptance) {
            if (id != null) {
                due.add(id);
            }
        }
        // A counter is owed its answer, as an acceptance is (T-0121, F-005 R-22).
        for (final ClOrdId id : counter) {
            if (id != null) {
                due.add(id);
            }
        }
        return due;
    }

    // ---- handlers -----------------------------------------------------------

    @Override
    public void onStart(final StartContext ctx) {
        scheduleNextArrival();
    }

    @Override
    public void onPrivateSignal(final PrivateSignal signal) {
        if (!PrivateSignal.FUNDAMENTAL_OBSERVATION.equals(signal.category())) {
            return;
        }
        final int instrument = indexOf(signal.instrument());
        if (instrument >= 0) {
            values.observe(instrument, signal.value(), signal.deliveredAt());
        }
    }

    @Override
    public void onWakeup(final WakeupContext ctx) {
        final long now = kernel().currentTime();
        if (CHOOSE_TAG.equals(ctx.reasonTag())) {
            chooseDue(now);
            return;
        }
        if (RfqRecovery.STATUS_TAG.equals(ctx.reasonTag())) {
            endRecovery(now);
            return;
        }
        // The next arrival is scheduled whatever this one does; see MarketMakerAgent.onWakeup.
        try {
            forgetStale(now);
            chooseDue(now);
            arrive(now);
        } finally {
            scheduleNextArrival();
        }
    }

    @Override
    public void onRfq(final RfqEvent e) {
        switch (e) {
            case QuoteEvent q -> onQuote(q);
            case QuoteStatusEvent s -> {
                final QuoteStatusReqId asked = s.statusRequest();
                if (asked != null) {
                    // An answer to a status request goes to the recovery, and to nothing else.
                    onAnswer(s, asked);
                } else {
                    onQuoteStatus(s);
                }
            }
            case QuoteRequestRejectEvent r -> {
                // The lines it names, or, naming none, every line the request holds (T-0119, F-005 R-19).
                final IntArrayList refused = r.instruments().isEmpty() ? slots(r.request()) : new IntArrayList();
                for (final String instrument : r.instruments()) {
                    final int i = slot(r.request(), instrument);
                    if (i != MISSING) {
                        refused.addInt(i);
                    }
                }
                for (int k = 0; k < refused.size(); k++) {
                    final int i = refused.getInt(k);
                    count(inList[i], listLinesRefused, requestsRefused);
                    LOG.debug("Agent {}: request {} in {} refused ({}): {}", id(), r.request(), instrument(i),
                            r.reason(), r.text());
                    refusedByMarket[i] = true;
                    end(i);
                }
            }
            case QuoteRequestEvent invitation -> {
                // A session the market lets quote as well as request is invited too; a requester does not quote.
                invitationsDeclined.incrementAndGet();
                declineRequest(invitation.request(), invitation.instrument());
            }
            default -> {
                // A QuoteResponse is a dealer's news.
            }
        }
    }

    @Override
    protected void onRfqFill(final int instrument, final Side fillSide, final long quantity, final long priceTicks,
                             final ClOrdId clOrdId) {
        int i = byAcceptance.getValue(clOrdId.value());
        final int byItsCounter = i == MISSING ? byCounter.getValue(clOrdId.value()) : MISSING;
        if (byItsCounter != MISSING) {
            // The dealer accepted its counter: traded at the counter's price (T-0121, F-005 R-22).
            countersAccepted.incrementAndGet();
            i = byItsCounter;
        } else if (i != MISSING && acceptedRequote(i)) {
            requotesTraded.incrementAndGet();
        }
        if (i == MISSING) {
            // A venue that executes the best quote itself fills under the request's id, a list's in the line's
            // instrument.
            final QuoteReqId held = request[instrument];
            i = held != null && held.value().equals(clOrdId.value()) ? instrument : MISSING;
        }
        if (i != MISSING) {
            if (inList[i]) {
                listLinesTraded.incrementAndGet();
            } else {
                traded.incrementAndGet();
                if (askedTwoWay[i]) {
                    twoWayTraded.incrementAndGet();
                }
            }
            end(i);
        }
    }

    @Override
    protected void afterExecutionReport(final ExecutionReportEvent e) {
        // By its id: FIX 4.4 makes OrdType optional, so the mark may be missing.
        if (e.execType() != ExecType.REJECTED) {
            return;
        }
        final int i = byAcceptance.getValue(e.clOrdId().value());
        if (i == MISSING) {
            final int byItsCounter = byCounter.getValue(e.clOrdId().value());
            if (byItsCounter != MISSING) {
                // A venue that refuses a counter as it refuses an acceptance (T-0121, F-005 R-22).
                counterRefused(byItsCounter, e.text());
            }
            return;
        }
        count(inList[i], listAcceptancesRefused, acceptancesRefused);
        LOG.debug("Agent {}: acceptance {} refused: {}", id(), e.clOrdId(), e.text());
        final QuoteId refused = accepted[i];
        if (refused != null) {
            markNotLive(i, refused);
        }
        clearAcceptance(i);
        choose(i);
    }

    @Override
    protected void afterBusinessReject(final BusinessRejectEvent e) {
        final String ref = e.refId();
        if (ref == null) {
            return;
        }
        final RfqRecovery r = recovery;
        if (r != null && r.instrumentAskedUnder(ref) >= 0) {
            statusRefused.incrementAndGet();
            LOG.debug("Agent {}: status request {} refused by the market ({}): {}", id(), ref, e.reason(),
                    e.text());
            refusedAsk(r, r.instrumentAskedUnder(ref));
            return;
        }
        final int byItsCounter = byCounter.getValue(ref);
        if (byItsCounter != MISSING) {
            counterRefused(byItsCounter, e.text());
            return;
        }
        // A request's id names every line it holds; an acceptance's, its one line.
        final IntArrayList named = slots(new QuoteReqId(ref));
        // A reject naming the request refused it, which leaves the record as it was (F-005 R-20).
        final boolean namesRequest = !named.isEmpty();
        final int accepting = byAcceptance.getValue(ref);
        if (named.isEmpty() && accepting != MISSING) {
            named.addInt(accepting);
        }
        for (int k = 0; k < named.size(); k++) {
            LOG.debug("Agent {}: {} refused by the market ({}): {}", id(), ref, e.reason(), e.text());
            refusedByMarket[named.getInt(k)] = namesRequest;
            end(named.getInt(k));
        }
    }

    /**
     * After its order-entry session comes back it asks where each open
     * request stands, one status request per instrument, and holds them
     * until the answers settle them (F-005 R-18). A drop of market data
     * alone loses nothing of RFQ's: it does nothing then, and a recovery
     * running goes on. A drop of order entry during the wait replaces the
     * running recovery with a new one, which asks about every request open
     * then; the old one's late answers are ignored.
     */
    @Override
    protected void onReconnected() {
        super.onReconnected();
        if (!orderEntryReconnected() || isWindingDown()) {
            return;
        }
        final RfqRecovery r = new RfqRecovery();
        for (int i = 0; i < instrumentCount(); i++) {
            final QuoteReqId id = request[i];
            if (id != null) {
                r.hold(itemKey(i), i);
            }
        }
        recovery = null;
        if (r.isEmpty()) {
            return;
        }
        recovery = r;
        for (final int instrument : r.instruments()) {
            final QuoteStatusReqId id = requestQuoteStatus(instrument);
            if (id == null) {
                statusRefused.incrementAndGet();
                refusedAsk(r, instrument);
            } else {
                statusRequests.incrementAndGet();
                r.asked(id, instrument);
            }
        }
        if (!r.askedAny()) {
            recovery = null;
            return;
        }
        r.endsAt(kernel().currentTime() + timing.statusWaitNanos());
        kernel().scheduleWakeup(timing.statusWaitNanos(), RfqRecovery.STATUS_TAG);
    }

    @Override
    public void onStop(final StopContext ctx) {
        // The stop wins: the recovery is abandoned, and every request is passed on as at any stop.
        recovery = null;
        super.onStop(ctx);
        for (int i = 0; i < instrumentCount(); i++) {
            // An acceptance or a counter in flight is left to its answer, which the run waits for.
            if (request[i] != null && acceptance[i] == null && counter[i] == null) {
                final QuoteId quote = quoteToPass(i);
                if (quote != null && passQuote(quote, i)) {
                    countPassed(i);
                }
            }
        }
    }

    // ---- internals ----------------------------------------------------------

    private void scheduleNextArrival() {
        final double seconds = -Math.log(1.0 - rng.nextDouble()) / timing.requestRateHz();
        final long delayNanos = Math.max(1L, (long) (seconds * NANOS_PER_SECOND));
        kernel().scheduleWakeup(delayNanos, ARRIVAL_TAG);
    }

    private void arrive(final long now) {
        if (connector().state() != MarketConnectorState.READY) {
            return;
        }
        final int free = freeCount();
        if (free == 0) {
            return;
        }
        // No draw for a list unless the agent sends them, so a scenario without lists draws as before.
        if (lists.share() > 0.0 && rng.nextDouble() < lists.share()) {
            final int length = lists.linesMin() + rng.nextInt(lists.linesMax() - lists.linesMin() + 1);
            if (free >= 2 && sendList(now, Math.min(length, free), free)) {
                return;
            }
        }
        final int instrument = freeAt(rng.nextInt(free));
        final Side want = sideWithin(instrument, parameters[instrument].orderSize());
        if (want != null) {
            sendRequest(now, instrument, want);
        }
    }

    /** Whether it may ask in the instrument: no request of its is open there, and it has observed the value. */
    private boolean isFree(final int i) {
        return request[i] == null && values.observations(i) > 0L;
    }

    private int freeCount() {
        int free = 0;
        for (int i = 0; i < instrumentCount(); i++) {
            if (isFree(i)) {
                free++;
            }
        }
        return free;
    }

    /** The {@code pick}-th free instrument, from zero. */
    private int freeAt(final int pick) {
        int left = pick;
        for (int i = 0; i < instrumentCount(); i++) {
            if (isFree(i) && left-- == 0) {
                return i;
            }
        }
        return MISSING;
    }

    /** A side drawn at random, or the other if that one would take it past its limit; null if both would. */
    private @Nullable Side sideWithin(final int instrument, final long quantity) {
        final Side drawn = rng.nextBoolean() ? Side.BUY : Side.SELL;
        if (within(instrument, drawn, quantity)) {
            return drawn;
        }
        final Side other = drawn == Side.BUY ? Side.SELL : Side.BUY;
        return within(instrument, other, quantity) ? other : null;
    }

    /** A single request in the instrument, on its side, two-way at its chance. */
    private void sendRequest(final long now, final int instrument, final Side want) {
        final Parameters p = parameters[instrument];
        final IntArrayList dealers = choice.choose(rng, p.dealersMin(), p.dealersMax());
        // Two-way (T-0124, F-005 R-21): a draw only when it asks any, so that a scenario without draws as before.
        final boolean both = twoWay.share() > 0.0 && rng.nextDouble() < twoWayChance[instrument];
        // With a window (T-0129, F-005 R-24) it chooses at the window's end, in place of quoteWait.
        final long window = p.responseWindowNanos();
        final long wait = window > 0L ? window : timing.quoteWaitNanos();
        final QuoteReqId id = requestQuote(instrument, both ? null : want, p.orderSize(), choice.partyIds(dealers),
                window);
        if (id == null) {
            return;
        }
        requestsSent.incrementAndGet();
        if (both) {
            twoWaySent.incrementAndGet();
        }
        if (window > 0L) {
            windowsAsked.incrementAndGet();
        }
        dealersNamed.addAndGet(dealers.size());
        choice.countNamed(dealers);
        open(instrument, id, want, p.orderSize(), now, wait, false);
        // Its side is its own still: it chooses, and accepts, on it.
        askedTwoWay[instrument] = both;
        namedDealers.get(instrument).addAll(dealers);
        kernel().scheduleWakeup(wait, CHOOSE_TAG);
    }

    /**
     * A list of {@code length} lines from the {@code free} instruments, each
     * on a side within its limit (T-0119, F-005 R-19). A list left with one
     * line is not sent here: the caller sends a single request.
     *
     * @return whether it sent a list, or found the list left with no line, so that nothing else is to be sent
     */
    private boolean sendList(final long now, final int length, final int free) {
        // The free instruments, then a partial Fisher-Yates shuffle for the list's.
        final int[] candidates = new int[free];
        int c = 0;
        for (int i = 0; i < instrumentCount(); i++) {
            if (isFree(i)) {
                candidates[c++] = i;
            }
        }
        final List<RfqRequest> lines = new ArrayList<>(length);
        final IntArrayList picked = new IntArrayList();
        final List<Side> sides = new ArrayList<>(length);
        for (int k = 0; k < length; k++) {
            final int j = k + rng.nextInt(free - k);
            final int instrument = candidates[j];
            candidates[j] = candidates[k];
            candidates[k] = instrument;
            final long quantity = parameters[instrument].listOrderSize();
            final Side want = sideWithin(instrument, quantity);
            if (want == null) {
                continue;
            }
            lines.add(new RfqRequest(instrument(instrument), want, quantity, List.of(), lists.windowNanos()));
            picked.addInt(instrument);
            sides.add(want);
        }
        if (lines.size() < 2) {
            // One line is sent as a single request by the caller; none sends nothing.
            return lines.isEmpty();
        }
        final IntArrayList dealers = listDealers(picked);
        final List<RfqRequest> sent = dealers.isEmpty() ? lines : withDealers(lines, choice.partyIds(dealers));
        final QuoteReqId id = requestQuoteList(sent);
        if (id == null) {
            return true;
        }
        listsSent.incrementAndGet();
        listDealersNamed.addAndGet(dealers.size());
        for (int k = 0; k < picked.size(); k++) {
            listLinesSent.incrementAndGet();
            if (lists.windowNanos() > 0L) {
                windowsAsked.incrementAndGet();
            }
            choice.countNamed(dealers);
            open(picked.getInt(k), id, sides.get(k), lines.get(k).quantity(), now, lists.chooseAfterNanos(), true);
            namedDealers.get(picked.getInt(k)).addAll(dealers);
        }
        kernel().scheduleWakeup(lists.chooseAfterNanos(), CHOOSE_TAG);
        return true;
    }

    /** One set of dealers for a list, within the lowest bounds of its lines (T-0122, F-005 R-20). */
    private IntArrayList listDealers(final IntArrayList picked) {
        int dealersMin = Integer.MAX_VALUE;
        int dealersMax = Integer.MAX_VALUE;
        for (int k = 0; k < picked.size(); k++) {
            dealersMin = Math.min(dealersMin, parameters[picked.getInt(k)].dealersMin());
            dealersMax = Math.min(dealersMax, parameters[picked.getInt(k)].dealersMax());
        }
        return choice.choose(rng, dealersMin, dealersMax);
    }

    private static List<RfqRequest> withDealers(final List<RfqRequest> lines, final List<String> dealers) {
        final List<RfqRequest> out = new ArrayList<>(lines.size());
        for (final RfqRequest line : lines) {
            out.add(new RfqRequest(line.instrument(), line.side(), line.quantity(), dealers, line.windowNanos()));
        }
        return out;
    }

    /**
     * The request in the instrument is over: one invitation for each dealer
     * it named, and its credit, unless the market refused it (T-0122,
     * F-005 R-20). The credit is 1 for the best price shown, falling to 0 a
     * whole {@code max_cost} worse, and 0 with no quote of its; a quote
     * naming no panel dealer counts towards the best and credits no one.
     */
    private void settleRecord(final int i) {
        final IntArrayList asked = namedDealers.get(i);
        if (request[i] == null || refusedByMarket[i] || asked.isEmpty()) {
            return;
        }
        final boolean buying = side[i] == Side.BUY;
        final RfqShownQuotes quotes = shown.get(i);
        final long best = quotes.bestPrice(buying, RfqShownQuotes.ANY_DEALER);
        final double scale = Math.max(1.0, parameters[i].maxCostTicks());
        for (int k = 0; k < asked.size(); k++) {
            final int d = asked.getInt(k);
            final long own = quotes.bestPrice(buying, d);
            double credit = 0.0;
            if (own != RfqShownQuotes.NONE) {
                final double gap = buying ? own - best : best - own;
                credit = 1.0 - Math.min(1.0, gap / scale);
            }
            choice.invited(d, credit);
        }
    }

    /** A request, or a list's line, open in the instrument from now. */
    private void open(final int instrument, final QuoteReqId id, final Side want, final long quantity, final long now,
                      final long waitNanos, final boolean line) {
        request[instrument] = id;
        requestOpen.setRelease(instrument, 1);
        side[instrument] = want;
        size[instrument] = quantity;
        sentAt[instrument] = now;
        chooseAt[instrument] = now + waitNanos;
        inList[instrument] = line;
        byRequest.computeIfAbsent(id.value(), k -> new IntArrayList()).addInt(instrument);
    }

    /**
     * The slot an event under {@code id} is about: a single request's one
     * slot, whatever instrument it names, as before lists; a list's line by
     * its instrument; else {@link #MISSING}.
     */
    private int slot(final QuoteReqId id, final @Nullable String instrument) {
        final IntArrayList held = byRequest.get(id.value());
        if (held != null && held.size() == 1 && !inList[held.getInt(0)]) {
            return held.getInt(0);
        }
        if (instrument == null) {
            // A list's lines are each named.
            return MISSING;
        }
        final int i = indexOf(instrument);
        final QuoteReqId there = i < 0 ? null : request[i];
        return there != null && there.equals(id) ? i : MISSING;
    }

    /** Every slot the request holds: its one, or a list's lines; a copy, as ending them changes the map. */
    private IntArrayList slots(final QuoteReqId id) {
        final IntArrayList held = byRequest.get(id.value());
        final IntArrayList copy = new IntArrayList();
        if (held != null) {
            copy.addAll(held);
        }
        return copy;
    }

    private void countPassed(final int i) {
        count(inList[i], listLinesPassed, passed);
    }

    private void countEndedByMarket(final int i) {
        count(inList[i], listLinesEndedByMarket, endedByMarket);
    }

    private boolean within(final int instrument, final Side s, final long quantity) {
        final long after = position(instrument) + (s == Side.BUY ? quantity : -quantity);
        return Math.abs(after) <= parameters[instrument].maxPosition();
    }

    private void onQuote(final QuoteEvent q) {
        final int i = slot(q.request(), q.instrument());
        if (i == MISSING) {
            return;
        }
        // A re-quote answering its counter (T-0121, F-005 R-22): the counter is answered, usable quote or not.
        final ClOrdId mine = counter[i];
        final boolean requote = mine != null && mine.value().equals(q.counter());
        if (requote) {
            countersRequoted.incrementAndGet();
            clearCounter(i);
        }
        final long price = q.priceFor(side[i]);
        if (!q.tradeable() || price == RfqEvent.NO_PRICE
                || (askedTwoWay[i] && !bothSides(q.bidPriceTicks(), q.offerPriceTicks()))) {
            // A request for market asks for both sides: a one-sided answer to it is ignored (T-0124, F-005 R-21).
            if (requote) {
                choose(i);
            }
            return;
        }
        show(i, q, price, requote);
        if (requote) {
            // It chooses at once among what is live, the re-quote with them.
            choose(i);
            return;
        }
        if (chooseAt[i] == NONE && acceptance[i] == null && counter[i] == null) {
            // Its wait had passed with nothing to choose from: gather what comes with this one, then choose.
            gather(i, kernel().currentTime());
        }
    }

    /** Choose {@code quoteGather} from now, among what comes in the meantime. */
    private void gather(final int i, final long now) {
        chooseAt[i] = now + timing.quoteGatherNanos();
        kernel().scheduleWakeup(timing.quoteGatherNanos(), CHOOSE_TAG);
    }

    /** Hold a quote shown for the request, live, and count it, and the request's first. */
    private void show(final int i, final QuoteEvent q, final long price, final boolean requote) {
        final RfqShownQuotes quotes = shown.get(i);
        if (quotes.isEmpty()) {
            count(inList[i], listLinesQuoted, requestsQuoted);
        }
        final String dealer = q.dealer();
        quotes.add(q.quote(), price, dealer == null ? MISSING : byParty.getValue(dealer), requote);
        count(inList[i], listQuotesShown, quotesShown);
        byQuote.put(q.quote().value(), i);
    }

    private void onQuoteStatus(final QuoteStatusEvent s) {
        final QuoteId quote = s.quote();
        if (counterStatus(s)) {
            return;
        }
        if (quote != null && aboutQuoteShown(s, quote)) {
            return;
        }
        final QuoteReqId req = s.request();
        if (req == null) {
            return;
        }
        // About a line, by its instrument; naming none, about every line the request holds (T-0119).
        final IntArrayList about = new IntArrayList();
        if (s.instrument() == null) {
            about.addAll(slots(req));
        } else {
            final int i = slot(req, s.instrument());
            if (i != MISSING) {
                about.addInt(i);
            }
        }
        for (int k = 0; k < about.size(); k++) {
            final int i = about.getInt(k);
            if (quote != null && s.status() == QuoteStatusEvent.Status.ACCEPTED && s.instrument() != null
                    && inList[i] && lineQuote[i] == null) {
                // A line's acknowledgement: keep its own QuoteID.
                lineQuote[i] = quote.value();
                byLineQuote.put(quote.value(), i);
            }
            endedByTheMarket(i, s.status());
        }
    }

    /**
     * A report about a quote it was shown, which one revised, withdrawn or expired is no longer live, or under a
     * line's own QuoteID, with or without its instrument (T-0119). Returns whether it was either.
     */
    private boolean aboutQuoteShown(final QuoteStatusEvent s, final QuoteId quote) {
        final int byItsQuote = byQuote.getValue(quote.value());
        if (byItsQuote != MISSING) {
            if (s.status() == QuoteStatusEvent.Status.REMOVED_FROM_MARKET
                    || s.status() == QuoteStatusEvent.Status.EXPIRED) {
                countExpired(byItsQuote, quote, s.status());
                markNotLive(byItsQuote, quote);
            }
            return true;
        }
        final int byItsLine = byLineQuote.getValue(quote.value());
        if (byItsLine != MISSING) {
            endedByTheMarket(byItsLine, s.status());
            return true;
        }
        return false;
    }

    /**
     * A report about a counter (T-0121, F-005 R-22): 0 ends it, the quote
     * standing; 5 refuses it; 6 or 7 on its quote waits for a re-quote.
     * Returns whether nothing else is to be made of the report.
     */
    private boolean counterStatus(final QuoteStatusEvent s) {
        final String responseId = s.responseId();
        int i = responseId == null ? MISSING : byCounter.getValue(responseId);
        final QuoteId quote = s.quote();
        if (i == MISSING && responseId == null && quote != null) {
            final int byItsQuote = byQuote.getValue(quote.value());
            i = byItsQuote != MISSING && quote.equals(countered[byItsQuote]) ? byItsQuote : MISSING;
        }
        if (i == MISSING || counter[i] == null) {
            return false;
        }
        return switch (s.status()) {
            case ACCEPTED -> {
                LOG.debug("Agent {}: counter {} ended, the quote standing: {}", id(), counter[i], s.text());
                countersDeclined.incrementAndGet();
                clearCounter(i);
                choose(i);
                yield true;
            }
            case REJECTED -> {
                counterRefused(i, s.text());
                yield true;
            }
            case REMOVED_FROM_MARKET, EXPIRED -> quote != null && counteredGone(i, quote, s.status());
            default -> false;
        };
    }

    /**
     * The quote a counter names reported removed or expired: a re-quote comes as this, then the new quote; a
     * withdrawal as this alone. Returns whether it was the countered quote.
     */
    private boolean counteredGone(final int i, final QuoteId quote, final QuoteStatusEvent.Status status) {
        if (!quote.equals(countered[i])) {
            return false;
        }
        countExpired(i, quote, status);
        markNotLive(i, quote);
        if (counterGoneAt[i] == NONE) {
            counterGoneAt[i] = kernel().currentTime();
            kernel().scheduleWakeup(timing.quoteGatherNanos(), CHOOSE_TAG);
        }
        return true;
    }

    private void endedByTheMarket(final int i, final QuoteStatusEvent.Status status) {
        switch (status) {
            case CANCELED_ALL, REMOVED_FROM_MARKET, EXPIRED -> {
                countEndedByMarket(i);
                end(i);
            }
            default -> {
                // 0 acknowledges the request; anything else changes nothing here.
            }
        }
    }

    private void chooseDue(final long now) {
        for (int i = 0; i < instrumentCount(); i++) {
            if (counter[i] != null && counterGoneAt[i] != NONE && now - counterGoneAt[i] >= timing.quoteGatherNanos()) {
                // Its countered quote went, and no re-quote has come since: the dealer withdrew it, or it expired.
                countersRefused.incrementAndGet();
                clearCounter(i);
                choose(i);
                continue;
            }
            if (request[i] != null && acceptance[i] == null && counter[i] == null && chooseAt[i] != NONE
                    && chooseAt[i] <= now) {
                choose(i);
            }
        }
    }

    /** Accept the best live quote within the cost, or pass on it; with none shown, wait for the first. */
    private void choose(final int i) {
        if (isHeld(i)) {
            // Nothing is sent about a request the recovery has not settled; it chooses once settled.
            if (chooseAt[i] == NONE) {
                chooseAt[i] = kernel().currentTime();
            }
            return;
        }
        final RfqShownQuotes quotes = shown.get(i);
        if (quotes.isEmpty()) {
            chooseAt[i] = NONE;
            return;
        }
        final Shown best = best(i);
        if (best != null && acceptsOrCounters(i, best)) {
            return;
        }
        final QuoteId quote = best != null ? best.quote() : quotes.latest();
        if (passQuote(quote, i)) {
            countPassed(i);
            end(i);
        }
    }

    /**
     * Accept the best live quote if it is within its limit, or after a re-quote within the reach it countered
     * within (R-22); else counter it, at its chance, if it is within its margin. Returns whether it did either.
     */
    private boolean acceptsOrCounters(final int i, final Shown best) {
        final double past = pastLimit(i, best.price());
        final double margin = parameters[i].counterMarginTicks();
        if (past <= 0.0 || (counterUsed[i] && best.requote() && past <= margin)) {
            accept(i, best);
            return true;
        }
        if (counters.share() > 0.0 && !counterUsed[i] && past <= margin) {
            final double chance = inList[i] ? lineCounterChance[i] : counterChance[i];
            // A draw only for a quote within its margin, so that a scenario without counters draws as before.
            final long price = counterPrice(i, best.price());
            if (price >= 1L && rng.nextDouble() < chance) {
                // Sent, or refused by the connector and chosen for again at the next arrival, as an acceptance.
                sendCounter(i, best, price);
                return true;
            }
        }
        return false;
    }

    /** Accept a quote: sent, or refused by the connector and chosen for again at the next arrival. */
    private void accept(final int i, final Shown best) {
        final ClOrdId id = acceptQuote(best.quote(), i, side[i], size[i]);
        if (id == null) {
            return;
        }
        count(inList[i], listAcceptancesSent, acceptancesSent);
        acceptance[i] = id;
        accepted[i] = best.quote();
        byAcceptance.put(id.value(), i);
        chooseAt[i] = NONE;
    }

    /** How far, in ticks, a price is past the request's limit: above it buying, below it selling; 0 or less within. */
    private double pastLimit(final int i, final long price) {
        final double estimate = values.estimate(i);
        final double cost = parameters[i].maxCostTicks();
        return side[i] == Side.BUY ? price - (estimate + cost) : (estimate - cost) - price;
    }

    /** A counter's price (F-005 R-22), rounded in its own favour, a tick better than the quote; 0 for none. */
    private long counterPrice(final int i, final long quotePrice) {
        final boolean buying = side[i] == Side.BUY;
        final double limit = buying ? values.estimate(i) + parameters[i].maxCostTicks()
                : values.estimate(i) - parameters[i].maxCostTicks();
        final double target = limit + counters.fraction() * (quotePrice - limit);
        final long price = buying ? Math.min((long) Math.floor(target), quotePrice - 1L)
                : Math.max((long) Math.ceil(target), quotePrice + 1L);
        return Math.max(0L, price);
    }

    /** Counter the best quote at {@code price}; a send the connector refuses leaves the request as it was. */
    private void sendCounter(final int i, final Shown best, final long price) {
        final ClOrdId id = counterQuote(best.quote(), i, side[i], size[i], price);
        if (id == null) {
            return;
        }
        countersSent.incrementAndGet();
        if (inList[i]) {
            listCountersSent.incrementAndGet();
        }
        counter[i] = id;
        countered[i] = best.quote();
        counterUsed[i] = true;
        byCounter.put(id.value(), i);
        chooseAt[i] = NONE;
    }

    /** The counter is over, refused or its quote gone; it chooses at once. */
    private void counterRefused(final int i, final @Nullable String text) {
        LOG.debug("Agent {}: counter {} refused: {}", id(), counter[i], text);
        countersRefused.incrementAndGet();
        clearCounter(i);
        choose(i);
    }

    private void clearCounter(final int i) {
        final ClOrdId id = counter[i];
        if (id != null) {
            byCounter.removeKey(id.value());
        }
        counter[i] = null;
        countered[i] = null;
        counterGoneAt[i] = NONE;
    }

    /** Whether the quote the request's acceptance names was a re-quote. */
    private boolean acceptedRequote(final int i) {
        final QuoteId quote = accepted[i];
        return quote != null && shown.get(i).isRequote(quote);
    }

    /** The best live quote for the request's side, the earliest of equals; null if none is live. */
    private @Nullable Shown best(final int i) {
        return shown.get(i).best(side[i] == Side.BUY);
    }

    private @Nullable QuoteId quoteToPass(final int i) {
        final Shown best = best(i);
        if (best != null) {
            return best.quote();
        }
        final RfqShownQuotes quotes = shown.get(i);
        return quotes.isEmpty() ? null : quotes.latest();
    }

    /** A quote shown it held live that the market says expired, its life past (T-0129, F-005 R-24), counted once. */
    private void countExpired(final int i, final QuoteId quote, final QuoteStatusEvent.Status status) {
        if (status == QuoteStatusEvent.Status.EXPIRED && shown.get(i).isLive(quote)) {
            quotesExpired.incrementAndGet();
        }
    }

    private void markNotLive(final int i, final QuoteId quote) {
        shown.get(i).setLive(quote, false);
    }

    private void forgetStale(final long now) {
        for (int i = 0; i < instrumentCount(); i++) {
            if (request[i] != null && !isHeld(i) && now - sentAt[i] > timing.requestTimeoutNanos()) {
                count(inList[i], listLinesForgotten, forgotten);
                LOG.warn("Agent {}: request {} not ended by the market after {} ms; forgetting it", id(),
                        request[i], timing.requestTimeoutNanos() / 1_000_000L);
                end(i);
            }
        }
    }

    // ---- recovery after a reconnect (T-0131, F-005 R-18) ---------------------

    /** Whether the instrument's request is one the recovery holds unsettled. */
    private boolean isHeld(final int i) {
        final RfqRecovery r = recovery;
        return r != null && request[i] != null && r.isHeld(itemKey(i));
    }

    /** An answer to a status request: settles what it decides, if it is the current recovery's. */
    private void onAnswer(final QuoteStatusEvent s, final QuoteStatusReqId asked) {
        final RfqRecovery r = recovery;
        if (r == null) {
            return;
        }
        final int askedIn = r.instrumentAskedUnder(asked.value());
        if (askedIn < 0) {
            // An answer to a recovery abandoned.
            return;
        }
        if (s.status() == QuoteStatusEvent.Status.REJECTED) {
            statusRefused.incrementAndGet();
            LOG.debug("Agent {}: status request {} refused: {}", id(), asked, s.text());
            refusedAsk(r, askedIn);
            return;
        }
        final QuoteId quote = s.quote();
        final int byItsQuote = quote == null ? MISSING : byQuote.getValue(quote.value());
        final int i = byItsQuote != MISSING ? byItsQuote : answerSlot(s, quote);
        if (i == MISSING) {
            if (s.status() == QuoteStatusEvent.Status.QUOTE_NOT_FOUND) {
                // Nothing of its is open in the instrument.
                for (final String key : r.unsettledIn(askedIn)) {
                    notReported(itemSlot(r, key));
                }
            }
            return;
        }
        answerAbout(r, i, s, quote, byItsQuote != MISSING);
    }

    /** The slot an answer names other than by a quote it was shown: by a line's own QuoteID (R-19), or by request. */
    private int answerSlot(final QuoteStatusEvent s, final @Nullable QuoteId quote) {
        final QuoteReqId req = s.request();
        // A line's own QuoteID names it, with or without its instrument (R-19).
        final int byItsLine = quote == null ? MISSING : byLineQuote.getValue(quote.value());
        return byItsLine != MISSING ? byItsLine : req == null ? MISSING : slot(req, s.instrument());
    }

    /**
     * An answer about the request in slot {@code i}: about a quote it was shown ({@code shownBefore}), about one
     * it was not, or about the request. Settles the request if the recovery holds it, then acts on the answer.
     */
    private void answerAbout(final RfqRecovery r, final int i, final QuoteStatusEvent s,
                             final @Nullable QuoteId quote, final boolean shownBefore) {
        final boolean aboutQuote = shownBefore || (quote != null && priceOn(s, side[i]) != RfqEvent.NO_PRICE
                && (!askedTwoWay[i] || bothSides(s.bidPriceTicks(), s.offerPriceTicks())));
        final QuoteReqId held = request[i];
        if (held == null || !r.holds(itemKey(i))) {
            // About a request made since the reconnect: not an item.
            return;
        }
        final String key = itemKey(i);
        if (r.isHeld(key) && !takeUp(r, key, i, held, s.status(), aboutQuote)) {
            return;
        }
        if (aboutQuote && quote != null) {
            answeredQuote(i, quote, s, !shownBefore);
        } else if (endsRequest(s.status())) {
            // Taken up, then ended by the market: as the same report unasked, and no loss.
            countEndedByMarket(i);
            end(i);
            return;
        }
        // Otherwise 0 confirms the request; anything else changes nothing.
        chooseIfDue(i);
    }

    /**
     * An answer about a request the recovery holds unsettled: a 0 takes it up, from when its live quotes are
     * exactly those answered 0; a "not found" not about a quote ends it. Returns whether it was taken up.
     */
    private boolean takeUp(final RfqRecovery r, final String key, final int i, final QuoteReqId held,
                           final QuoteStatusEvent.Status status, final boolean aboutQuote) {
        if (status == QuoteStatusEvent.Status.QUOTE_NOT_FOUND && !aboutQuote) {
            notReported(i);
            return false;
        }
        if (status != QuoteStatusEvent.Status.ACCEPTED) {
            // A 4, 6 or 7 does not end it yet: a later 0 may still take it up.
            return false;
        }
        r.settle(key);
        requestsRecovered.incrementAndGet();
        LOG.debug("Agent {}: request {} reported open after the reconnect; taken up", id(), held);
        shown.get(i).noneLive();
        return true;
    }

    /** An answer about a quote: a 0 has it live, shown again if it was not shown before; anything else not. */
    private void answeredQuote(final int i, final QuoteId quote, final QuoteStatusEvent s, final boolean notShown) {
        if (s.status() != QuoteStatusEvent.Status.ACCEPTED) {
            markNotLive(i, quote);
        } else if (notShown) {
            if (s.tradeable()) {
                // What the market shows again, not a new quote: not counted as shown; it names no dealer.
                shown.get(i).add(quote, priceOn(s, side[i]), MISSING, false);
                byQuote.put(quote.value(), i);
            }
        } else {
            markLive(i, quote);
        }
    }

    /** Whether a status ends a request: canceled, removed from the market, or expired. */
    private static boolean endsRequest(final QuoteStatusEvent.Status status) {
        return switch (status) {
            case CANCELED_ALL, REMOVED_FROM_MARKET, EXPIRED -> true;
            default -> false;
        };
    }

    /** Once a request is taken up: choose at once if its time has passed and a quote is live, else at its time. */
    private void chooseIfDue(final int i) {
        if (request[i] == null || acceptance[i] != null || counter[i] != null || isHeld(i)) {
            return;
        }
        final long now = kernel().currentTime();
        final boolean live = best(i) != null;
        if (chooseAt[i] != NONE) {
            if (chooseAt[i] <= now) {
                if (live) {
                    choose(i);
                } else {
                    // Nothing live to choose from: wait for the first quote, as after a wait with none.
                    chooseAt[i] = NONE;
                }
            }
        } else if (live) {
            // Its wait had passed with nothing to choose from: gather from this one, then choose.
            gather(i, now);
        }
    }

    /** The wait is over: what no answer took up is ended, and the recovery with it. */
    private void endRecovery(final long now) {
        final RfqRecovery r = recovery;
        if (r == null || now < r.endsAt()) {
            // An earlier recovery's wakeup, or none running.
            return;
        }
        for (final String key : r.unsettled()) {
            notReported(itemSlot(r, key));
        }
        recovery = null;
    }

    /** Not reported open: ended, counted lost and ended by the market; its acceptance is no longer owed. */
    private void notReported(final int i) {
        if (i == MISSING || request[i] == null) {
            return;
        }
        requestsLost.incrementAndGet();
        countEndedByMarket(i);
        LOG.debug("Agent {}: request {} not reported open after the reconnect; ending it", id(), request[i]);
        end(i);
    }

    /** The market will not say: as before T-0131, pass on a quote it holds, and end the request, lost. */
    private void refusedAsk(final RfqRecovery r, final int instrument) {
        for (final String key : r.unsettledIn(instrument)) {
            final int i = itemSlot(r, key);
            if (i == MISSING) {
                continue;
            }
            r.forget(key);
            final QuoteId quote = quoteToPass(i);
            if (quote != null && passQuote(quote, i)) {
                countPassed(i);
            }
            requestsLost.incrementAndGet();
            end(i);
        }
    }

    private void markLive(final int i, final QuoteId quote) {
        shown.get(i).setLive(quote, true);
    }

    private static boolean bothSides(final long bidPriceTicks, final long offerPriceTicks) {
        return bidPriceTicks != RfqEvent.NO_PRICE && offerPriceTicks != RfqEvent.NO_PRICE;
    }

    /** The answer's price on the requester's side: a buyer takes the offer, a seller the bid. */
    private static long priceOn(final QuoteStatusEvent s, final Side requesterSide) {
        return requesterSide == Side.BUY ? s.offerPriceTicks() : s.bidPriceTicks();
    }

    private void clearAcceptance(final int i) {
        final ClOrdId id = acceptance[i];
        if (id != null) {
            byAcceptance.removeKey(id.value());
        }
        acceptance[i] = null;
        accepted[i] = null;
    }

    /** The request is over on the agent's side: forget it, and the ids it went by. */
    private void end(final int i) {
        settleRecord(i);
        namedDealers.get(i).clear();
        refusedByMarket[i] = false;
        final QuoteReqId id = request[i];
        final RfqRecovery r = recovery;
        if (r != null && id != null) {
            r.forget(itemKey(i));
        }
        if (id != null) {
            final IntArrayList held = byRequest.get(id.value());
            if (held != null) {
                held.removeInt(i);
                if (held.isEmpty()) {
                    byRequest.remove(id.value());
                }
            }
        }
        final String own = lineQuote[i];
        if (own != null) {
            byLineQuote.removeKey(own);
            lineQuote[i] = null;
        }
        final RfqShownQuotes quotes = shown.get(i);
        for (int k = 0; k < quotes.size(); k++) {
            byQuote.removeKey(quotes.quoteAt(k).value());
        }
        quotes.clear();
        clearAcceptance(i);
        clearCounter(i);
        counterUsed[i] = false;
        request[i] = null;
        requestOpen.setRelease(i, 0);
        chooseAt[i] = NONE;
        inList[i] = false;
        askedTwoWay[i] = false;
    }

    /** The recovery's key for the instrument's request: a list's lines share an id, so the slot is part of it. */
    private String itemKey(final int i) {
        final QuoteReqId id = Objects.requireNonNull(request[i], "request");
        return id.value() + KEY_SEPARATOR + i;
    }

    /** The slot an item's key names, if the slot still holds that request; else {@link #MISSING}. */
    private int itemSlot(final RfqRecovery r, final String key) {
        final int i = r.instrumentOf(key);
        return i >= 0 && request[i] != null && itemKey(i).equals(key) ? i : MISSING;
    }

    /**
     * A panel dealer's record with the requester (T-0122, F-005 R-20).
     *
     * @param named       the requests and lines that named it, counted as they were sent
     * @param invitations those of them that ended, other than refused
     * @param credit      the credit it earned over them, each from 0 to 1
     */
    public record DealerRecord(long named, long invitations, double credit) {

        /**
         * (credit + 1) / (invitations + 2): ½ for a dealer not yet asked.
         *
         * @return the dealer's score, from 0 to 1
         */
        public double score() {
            return (credit + 1.0) / (invitations + 2.0);
        }
    }

    /**
     * The dealers a requester may ask, in rank order, and how it weighs them
     * (T-0122, F-005 R-20).
     *
     * @param partyIds      each dealer's party id, none repeated or blank; empty for none
     * @param concentration the dealer of rank r weighs 1 / r to this power; 0 or more
     * @param recordWeight  the power of a dealer's record in its weight; 0 or more
     */
    public record Panel(List<String> partyIds, double concentration, double recordWeight) {

        /** The largest concentration and record weight: beyond it a dealer's weight could underflow. */
        public static final double MOST_POWER = 10.0;
        /** No panel: the requester names no dealer. */
        public static final Panel NONE = new Panel(List.of(), 0.0, 1.0);

        /**
         * Copies the party ids and checks the panel.
         *
         * @param partyIds      each dealer's party id, none repeated or blank
         * @param concentration from 0 to {@link #MOST_POWER}
         * @param recordWeight  from 0 to {@link #MOST_POWER}
         * @throws IllegalArgumentException if a party id is repeated or blank, or a power is out of range
         */
        public Panel {
            partyIds = List.copyOf(partyIds);
            if (new HashSet<>(partyIds).size() != partyIds.size()) {
                throw new IllegalArgumentException("a dealer is on the panel twice: " + partyIds);
            }
            for (final String id : partyIds) {
                if (id.isBlank()) {
                    throw new IllegalArgumentException("a dealer's party id must not be blank");
                }
            }
            if (!(concentration >= 0.0 && concentration <= MOST_POWER)) {
                throw new IllegalArgumentException("concentration must be from 0 to " + MOST_POWER + ", was: "
                        + concentration);
            }
            if (!(recordWeight >= 0.0 && recordWeight <= MOST_POWER)) {
                throw new IllegalArgumentException("recordWeight must be from 0 to " + MOST_POWER + ", was: "
                        + recordWeight);
            }
        }
    }

    /**
     * The agent's timing, the same for all its instruments.
     *
     * @param requestRateHz       mean requests per simulated second
     * @param quoteWaitNanos      how long after a request it chooses
     * @param quoteGatherNanos    with no quote by then, how long after the first it chooses
     * @param requestTimeoutNanos after how long a request the market has not ended is forgotten
     * @param statusWaitNanos     after a reconnect of order entry, how long it listens to the answers to its
     *                            status requests before ending what was not reported open (F-005 R-18)
     */
    public record Timing(double requestRateHz, long quoteWaitNanos, long quoteGatherNanos,
                         long requestTimeoutNanos, long statusWaitNanos) {

        /**
         * Checks the timing.
         *
         * @param requestRateHz       positive, finite
         * @param quoteWaitNanos      positive
         * @param quoteGatherNanos    positive
         * @param requestTimeoutNanos longer than {@code quoteWaitNanos}
         * @param statusWaitNanos     positive, shorter than {@code requestTimeoutNanos}
         * @throws IllegalArgumentException if a time is out of range
         */
        public Timing {
            if (!(requestRateHz > 0.0) || Double.isInfinite(requestRateHz)) {
                throw new IllegalArgumentException("requestRateHz must be positive, was: " + requestRateHz);
            }
            if (quoteWaitNanos <= 0L || quoteGatherNanos <= 0L) {
                throw new IllegalArgumentException("quoteWait and quoteGather must be positive");
            }
            if (requestTimeoutNanos <= quoteWaitNanos) {
                throw new IllegalArgumentException("requestTimeout must be longer than quoteWait");
            }
            if (statusWaitNanos <= 0L || statusWaitNanos >= requestTimeoutNanos) {
                throw new IllegalArgumentException("statusWait must be positive and shorter than requestTimeout");
            }
        }
    }

    /**
     * A requester's settings for one instrument.
     *
     * @param value        the value's process and the agent's observation noise
     * @param orderSize    size of each request
     * @param maxPosition  largest position, long or short, it will build
     * @param maxCostTicks how far past its estimate it accepts a price: above it buying, below it selling
     * @param listOrderSize size of each line of a list (T-0119)
     * @param dealersMin   fewest dealers a request asks, with a panel (T-0122)
     * @param dealersMax   most dealers a request asks, at least {@code dealersMin}
     * @param bidOfferBps  the instrument's typical bid-offer to a client, in bp of its price, which its chance of
     *                     asking two-way rises with (T-0124, F-005 R-21); 0 or more, and above 0 for two-way
     * @param counterMarginTicks how far past its limit a best quote may be for it to counter (T-0121, F-005 R-22);
     *                     0 or more, and above 0 for counters
     * @param responseWindowNanos the window it gives dealers to answer in (T-0129, F-005 R-24), sent as {@code
     *                     ExpireTime}, at whose end it chooses in place of {@code quoteWait}; 0 for none
     */
    public record Parameters(ValueModel value, long orderSize, long maxPosition, double maxCostTicks,
                             long listOrderSize, int dealersMin, int dealersMax, double bidOfferBps,
                             double counterMarginTicks, long responseWindowNanos) {

        /**
         * Settings without a response window (T-0121's fields).
         *
         * @param valueArg              the value's process and the agent's observation noise
         * @param orderSizeArg          size of each request
         * @param maxPositionArg        largest position, long or short, it will build
         * @param maxCostTicksArg       how far past its estimate it accepts a price
         * @param listOrderSizeArg      size of each line of a list
         * @param dealersMinArg         fewest dealers a request asks
         * @param dealersMaxArg         most dealers a request asks
         * @param bidOfferBpsArg        the instrument's typical bid-offer, in bp
         * @param counterMarginTicksArg how far past its limit a best quote may be for it to counter
         */
        public Parameters(final ValueModel valueArg, final long orderSizeArg, final long maxPositionArg,
                          final double maxCostTicksArg, final long listOrderSizeArg, final int dealersMinArg,
                          final int dealersMaxArg, final double bidOfferBpsArg, final double counterMarginTicksArg) {
            this(valueArg, orderSizeArg, maxPositionArg, maxCostTicksArg, listOrderSizeArg, dealersMinArg,
                    dealersMaxArg, bidOfferBpsArg, counterMarginTicksArg, 0L);
        }

        /**
         * Settings without counters' margin (T-0124's fields).
         *
         * @param valueArg         the value's process and the agent's observation noise
         * @param orderSizeArg     size of each request
         * @param maxPositionArg   largest position, long or short, it will build
         * @param maxCostTicksArg  how far past its estimate it accepts a price
         * @param listOrderSizeArg size of each line of a list
         * @param dealersMinArg    fewest dealers a request asks
         * @param dealersMaxArg    most dealers a request asks
         * @param bidOfferBpsArg   the instrument's typical bid-offer, in bp
         */
        public Parameters(final ValueModel valueArg, final long orderSizeArg, final long maxPositionArg,
                          final double maxCostTicksArg, final long listOrderSizeArg, final int dealersMinArg,
                          final int dealersMaxArg, final double bidOfferBpsArg) {
            this(valueArg, orderSizeArg, maxPositionArg, maxCostTicksArg, listOrderSizeArg, dealersMinArg,
                    dealersMaxArg, bidOfferBpsArg, 0.0);
        }

        /**
         * Settings without two-way's bid-offer (T-0122's fields).
         *
         * @param valueArg         the value's process and the agent's observation noise
         * @param orderSizeArg     size of each request
         * @param maxPositionArg   largest position, long or short, it will build
         * @param maxCostTicksArg  how far past its estimate it accepts a price
         * @param listOrderSizeArg size of each line of a list
         * @param dealersMinArg    fewest dealers a request asks
         * @param dealersMaxArg    most dealers a request asks
         */
        public Parameters(final ValueModel valueArg, final long orderSizeArg, final long maxPositionArg,
                          final double maxCostTicksArg, final long listOrderSizeArg, final int dealersMinArg,
                          final int dealersMaxArg) {
            this(valueArg, orderSizeArg, maxPositionArg, maxCostTicksArg, listOrderSizeArg, dealersMinArg,
                    dealersMaxArg, 0.0);
        }

        /**
         * Checks the settings.
         *
         * @param value               the value's process and the agent's observation noise
         * @param orderSize           positive, at most {@code maxPosition}
         * @param maxPosition         at least each size
         * @param maxCostTicks        zero or positive, finite
         * @param listOrderSize       positive, at most {@code maxPosition}
         * @param dealersMin          at least 1
         * @param dealersMax          at least {@code dealersMin}
         * @param bidOfferBps         zero or positive, finite
         * @param counterMarginTicks  zero or positive, finite
         * @param responseWindowNanos not negative
         * @throws IllegalArgumentException if a setting is out of range
         */
        public Parameters {
            Objects.requireNonNull(value, "value");
            if (orderSize <= 0L || maxPosition < orderSize) {
                throw new IllegalArgumentException("orderSize must be positive and no larger than maxPosition");
            }
            if (listOrderSize <= 0L || maxPosition < listOrderSize) {
                throw new IllegalArgumentException("listOrderSize must be positive and no larger than maxPosition");
            }
            requireZeroOrPositive("maxCostTicks", maxCostTicks);
            if (dealersMin < 1 || dealersMax < dealersMin) {
                throw new IllegalArgumentException("dealersMin must be at least 1 and at most dealersMax, were: "
                        + dealersMin + " and " + dealersMax);
            }
            requireZeroOrPositive("bidOfferBps", bidOfferBps);
            requireZeroOrPositive("counterMarginTicks", counterMarginTicks);
            if (responseWindowNanos < 0L) {
                throw new IllegalArgumentException("responseWindowNanos must not be negative, was: "
                        + responseWindowNanos);
            }
        }

        /**
         * Settings with T-0119's fields and dealer selection's defaults, 3 to 5 dealers.
         *
         * @param valueArg         the value's process and the agent's observation noise
         * @param orderSizeArg     size of each request
         * @param maxPositionArg   largest position, long or short, it will build
         * @param maxCostTicksArg  how far past its estimate it accepts a price
         * @param listOrderSizeArg size of each line of a list
         */
        public Parameters(final ValueModel valueArg, final long orderSizeArg, final long maxPositionArg,
                          final double maxCostTicksArg, final long listOrderSizeArg) {
            this(valueArg, orderSizeArg, maxPositionArg, maxCostTicksArg, listOrderSizeArg, DEFAULT_DEALERS_MIN,
                    DEFAULT_DEALERS_MAX);
        }

        /**
         * Settings with a list's line the size of a single request (T-0087's fields).
         *
         * @param valueArg        the value's process and the agent's observation noise
         * @param orderSizeArg    size of each request
         * @param maxPositionArg  largest position, long or short, it will build
         * @param maxCostTicksArg how far past its estimate it accepts a price
         */
        public Parameters(final ValueModel valueArg, final long orderSizeArg, final long maxPositionArg,
                          final double maxCostTicksArg) {
            this(valueArg, orderSizeArg, maxPositionArg, maxCostTicksArg, orderSizeArg);
        }

        /** Zero or positive, and finite. */
        private static void requireZeroOrPositive(final String name, final double value) {
            if (!(value >= 0.0) || Double.isInfinite(value)) {
                throw new IllegalArgumentException(name + " must be zero or positive, was: " + value);
            }
        }
    }

    /**
     * How often it asks two-way (T-0124, F-005 R-21): a single request is
     * two-way with chance min(1, share × (size / referenceSize)^sizePower ×
     * (bid-offer / referenceBidOfferBps)^bidOfferPower), the size the
     * request's and the bid-offer the instrument's.
     *
     * @param share                the chance at the reference size and bid-offer, 0 to 1; 0 asks none
     * @param referenceSize        the size {@code share} is for; positive with a share
     * @param referenceBidOfferBps the bid-offer, bp of price, {@code share} is for; positive with a share
     * @param sizePower            how steeply the chance rises with size, 0 to {@link #MOST_POWER}
     * @param bidOfferPower        how steeply it rises with the bid-offer, 0 to {@link #MOST_POWER}
     */
    public record TwoWay(double share, long referenceSize, double referenceBidOfferBps, double sizePower,
                         double bidOfferPower) {

        /** The steepest either power may be. */
        public static final double MOST_POWER = 4.0;
        /** No two-way request. */
        public static final TwoWay NONE = new TwoWay(0.0, 1L, 1.0, 1.0, 1.0);

        /**
         * Checks the settings.
         *
         * @param share                from 0 to 1
         * @param referenceSize        positive
         * @param referenceBidOfferBps positive, finite
         * @param sizePower            from 0 to {@link #MOST_POWER}
         * @param bidOfferPower        from 0 to {@link #MOST_POWER}
         * @throws IllegalArgumentException if a setting is out of range
         */
        public TwoWay {
            check(share, referenceSize, referenceBidOfferBps, sizePower, bidOfferPower);
        }

        /**
         * The chance a request of {@code size} in an instrument of {@code bidOfferBps} is two-way.
         *
         * @param size        the request's size
         * @param bidOfferBps the instrument's bid-offer, in bp of its price
         * @return the chance, from 0 to 1
         */
        public double chance(final long size, final double bidOfferBps) {
            return chanceOf(share, referenceSize, referenceBidOfferBps, sizePower, bidOfferPower, size, bidOfferBps);
        }

        /** The checks a two-way share and a counter share (T-0121) both make, in order. */
        static void check(final double share, final long referenceSize, final double referenceBidOfferBps,
                          final double sizePower, final double bidOfferPower) {
            if (!(share >= 0.0 && share <= 1.0)) {
                throw new IllegalArgumentException("share must be from 0 to 1, was: " + share);
            }
            if (referenceSize <= 0L || !(referenceBidOfferBps > 0.0) || Double.isInfinite(referenceBidOfferBps)) {
                throw new IllegalArgumentException("the reference size and bid-offer must be positive");
            }
            if (!(sizePower >= 0.0 && sizePower <= MOST_POWER && bidOfferPower >= 0.0
                    && bidOfferPower <= MOST_POWER)) {
                throw new IllegalArgumentException("the powers must be from 0 to " + MOST_POWER + ", were: "
                        + sizePower + " and " + bidOfferPower);
            }
        }

        /** The chance both shares give a request of {@code size} at {@code bidOfferBps}: 0 with no share. */
        static double chanceOf(final double share, final long referenceSize, final double referenceBidOfferBps,
                               final double sizePower, final double bidOfferPower, final long size,
                               final double bidOfferBps) {
            if (share <= 0.0) {
                return 0.0;
            }
            final double p = share * Math.pow((double) size / referenceSize, sizePower)
                    * Math.pow(bidOfferBps / referenceBidOfferBps, bidOfferPower);
            return Math.min(1.0, p);
        }
    }

    /**
     * How often it counters, and where (T-0121, F-005 R-22): the chance has
     * {@link TwoWay#chance}'s form, the size the request's or the line's.
     *
     * @param share                the chance at the reference size and bid-offer, 0 to 1; 0 counters none
     * @param referenceSize        the size {@code share} is for; positive
     * @param referenceBidOfferBps the bid-offer, bp of price, {@code share} is for; positive
     * @param sizePower            how steeply the chance rises with size, 0 to {@link TwoWay#MOST_POWER}
     * @param bidOfferPower        how steeply it rises with the bid-offer, 0 to {@link TwoWay#MOST_POWER}
     * @param fraction             where the counter's price lies, from its limit (0) towards the quote; below 1
     */
    public record Counters(double share, long referenceSize, double referenceBidOfferBps, double sizePower,
                           double bidOfferPower, double fraction) {

        /** {@code counter_fraction} when none is given: halfway. */
        public static final double DEFAULT_FRACTION = 0.5;
        /** No counter. */
        public static final Counters NONE = new Counters(0.0, 1L, 1.0, 1.0, 1.0, DEFAULT_FRACTION);

        /**
         * Checks the settings.
         *
         * @param share                from 0 to 1
         * @param referenceSize        positive
         * @param referenceBidOfferBps positive, finite
         * @param sizePower            from 0 to {@link TwoWay#MOST_POWER}
         * @param bidOfferPower        from 0 to {@link TwoWay#MOST_POWER}
         * @param fraction             from 0, below 1
         * @throws IllegalArgumentException if a setting is out of range
         */
        public Counters {
            TwoWay.check(share, referenceSize, referenceBidOfferBps, sizePower, bidOfferPower);
            if (!(fraction >= 0.0 && fraction < 1.0)) {
                throw new IllegalArgumentException("fraction must be from 0, below 1, was: " + fraction);
            }
        }

        /**
         * The chance a best quote within the margin, on a request of {@code size} at that bid-offer, is countered.
         *
         * @param size        the request's or the line's size
         * @param bidOfferBps the instrument's bid-offer, in bp of its price
         * @return the chance, from 0 to 1
         */
        public double chance(final long size, final double bidOfferBps) {
            return TwoWay.chanceOf(share, referenceSize, referenceBidOfferBps, sizePower, bidOfferPower, size,
                    bidOfferBps);
        }
    }

    /**
     * How many of its requests are lists, and their shape (T-0119, F-005 R-19).
     *
     * @param share          chance an arrival sends a list, 0 to 1; 0 sends none
     * @param linesMin       fewest lines a list is drawn with, at least 2
     * @param linesMax       most lines, at least {@code linesMin}
     * @param quoteWaitNanos how long after a list it chooses on each line, without a window
     * @param windowNanos    the window it gives dealers on every line (T-0129, F-005 R-24), sent as {@code
     *                       ExpireTime}, at whose end it chooses in place of {@code quoteWaitNanos}; 0 for none
     */
    public record Lists(double share, int linesMin, int linesMax, long quoteWaitNanos, long windowNanos) {

        /** No lists. */
        public static final Lists NONE = new Lists(0.0, 2, 2, 1L);

        /**
         * Lists without a window (T-0119's fields).
         *
         * @param shareArg          chance an arrival sends a list, 0 to 1
         * @param linesMinArg       fewest lines a list is drawn with
         * @param linesMaxArg       most lines
         * @param quoteWaitNanosArg how long after a list it chooses on each line
         */
        public Lists(final double shareArg, final int linesMinArg, final int linesMaxArg,
                     final long quoteWaitNanosArg) {
            this(shareArg, linesMinArg, linesMaxArg, quoteWaitNanosArg, 0L);
        }

        /**
         * Checks the settings.
         *
         * @param share          from 0 to 1
         * @param linesMin       at least 2
         * @param linesMax       at least {@code linesMin}
         * @param quoteWaitNanos positive
         * @param windowNanos    not negative
         * @throws IllegalArgumentException if a setting is out of range
         */
        public Lists {
            if (!(share >= 0.0 && share <= 1.0)) {
                throw new IllegalArgumentException("share must be from 0 to 1, was: " + share);
            }
            if (linesMin < 2 || linesMax < linesMin) {
                throw new IllegalArgumentException("lines must be at least 2, the minimum at most the maximum");
            }
            if (quoteWaitNanos <= 0L) {
                throw new IllegalArgumentException("quoteWait must be positive");
            }
            if (windowNanos < 0L) {
                throw new IllegalArgumentException("windowNanos must not be negative, was: " + windowNanos);
            }
        }

        /**
         * How long after a list it chooses on each line: at its window's end, or after {@code quoteWaitNanos}.
         *
         * @return the time, in nanoseconds
         */
        public long chooseAfterNanos() {
            return windowNanos > 0L ? windowNanos : quoteWaitNanos;
        }
    }
}
