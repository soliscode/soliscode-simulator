package com.soliscode.simulator.report;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import java.util.function.ToDoubleFunction;

import org.jspecify.annotations.Nullable;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.BusinessRejectEvent;
import com.soliscode.simulator.agent.api.ClOrdId;
import com.soliscode.simulator.agent.api.DealerQuote;
import com.soliscode.simulator.agent.api.Event;
import com.soliscode.simulator.agent.api.ExecType;
import com.soliscode.simulator.agent.api.ExecutionReportEvent;
import com.soliscode.simulator.agent.api.MarketConnector;
import com.soliscode.simulator.agent.api.MarketConnectorState;
import com.soliscode.simulator.agent.api.QuoteEvent;
import com.soliscode.simulator.agent.api.QuoteId;
import com.soliscode.simulator.agent.api.QuoteReqId;
import com.soliscode.simulator.agent.api.QuoteRequestEvent;
import com.soliscode.simulator.agent.api.QuoteRequestRejectEvent;
import com.soliscode.simulator.agent.api.QuoteResponseEvent;
import com.soliscode.simulator.agent.api.QuoteStatusEvent;
import com.soliscode.simulator.agent.api.QuoteStatusReqId;
import com.soliscode.simulator.agent.api.RfqEvent;
import com.soliscode.simulator.agent.api.RfqRequest;
import com.soliscode.simulator.agent.api.SessionStateEvent;
import com.soliscode.simulator.agent.api.Side;

/**
 * What RFQ did, instrument by instrument (#116, F-010 R-08): each
 * client's requests from the request to their end, the quotes they drew,
 * the dealers' answers, and how far quotes and trades were from value.
 * The F-010 design, "The RFQ report", says how it counts.
 *
 * <p>Two feeds reach it, in no fixed order: the {@link MarketTape} tells
 * it of each RFQ event, fill and business reject on its way to an agent,
 * on the connector's thread; a {@link RecordingConnector} tells it of
 * each RFQ call an agent makes, on the agent's thread, after the call
 * returns. So a request's record opens at the first sight of it from
 * either; what comes about a request before its client's call is held,
 * with the value read as it came, and applied when the call is told of;
 * a fill before its acceptance is held by its id. A request is settled
 * {@link #SETTLE_NANOS} after its first end, so that a fill, or a pass
 * the client sent, can still say how it ended; the first end stands
 * otherwise.
 *
 * <p>At a reconnect of an RFQ agent's order entry (T-0131) it notes the
 * client's requests not yet ended, or the dealer's quotes live, and for
 * {@link #RECOVERY_NANOS} takes every status report to the agent that
 * answers a status request as an answer: each noted item is recovered or
 * lost as the F-010 design, "Reconnects", has it. So it follows each
 * dealer's quotes from the recorder's report of them to their end.
 *
 * <p>A list's lines (T-0119) are each a request of its own, keyed by the
 * client, the list's id and the line's instrument, and counted apart from
 * the single requests; what comes to the client about a list is placed on
 * its lines by instrument. A dealer's invitations are kept by the market's
 * id and the instrument, so the lines of a list invited whole are
 * invitations of their own. The F-010 design, "Lists", says how.
 *
 * <p>Guarded by the market tape's lock, which it shares. The value is
 * read before that lock is taken: the fundamental engine delivers
 * through the market tape while holding its own.
 */
public final class RfqTape {

    /** How an agent takes part in RFQ, from its kind. */
    public enum Role {
        /** Asks for quotes. */
        CLIENT,
        /** Quotes. */
        DEALER
    }

    /** A request is settled this long, in simulated time, after its first end. */
    public static final long SETTLE_NANOS = 2_000_000_000L;
    /** A record its client's call never confirms, or a fill no acceptance claims, is dropped after this. */
    public static final long UNMATCHED_NANOS = 60_000_000_000L;
    /** How long after a reconnect status reports answering a status request are taken as answers. */
    public static final long RECOVERY_NANOS = 30_000_000_000L;
    /** How long a dealer's invitation, and a settled request's id, are remembered. */
    static final long REMEMBER_NANOS = 600_000_000_000L;

    private static final double BASIS_POINTS = 10_000.0;
    private static final double NANOS_PER_SECOND = 1e9;
    private static final int MOST_DRAWN = RfqLine.DREW_BUCKETS - 1;
    private static final char SEPARATOR = '\u0000';

    private final Object lock;
    private final String[] symbols;
    private final Map<String, Integer> index = new HashMap<>();
    /** Set before any connector delivers, and read on the poll threads before the lock is taken. */
    private final Map<AgentId, Role> roles = new ConcurrentHashMap<>();
    private volatile @Nullable ToDoubleFunction<String> values;

    /** Every request not yet settled, by client and the client's id for it; a list's line by its instrument too. */
    private final Map<String, Request> requests = new HashMap<>();
    /** Each client's list the recorder has told of, by client and the list's id, until its lines are settled. */
    private final Map<String, ClientList> lists = new HashMap<>();
    private final Map<String, Request> byQuote = new HashMap<>();
    private final Map<String, Request> byAcceptance = new HashMap<>();
    /**
     * Each client's counter, by client and the counter's id (T-0121): its fill is the request's trade, as an
     * acceptance's is; its refusal ends nothing, as the client then chooses again.
     */
    private final Map<String, Request> byCounter = new HashMap<>();
    /** Each client's open request in each instrument, by client and instrument. */
    private final Map<String, Request> openIn = new HashMap<>();
    private final ArrayDeque<Request> ending = new ArrayDeque<>();
    private final ArrayDeque<Request> unconfirmed = new ArrayDeque<>();
    /** Reports and rejects to a client naming an id no call has been told of yet, by client and id. */
    private final LinkedHashMap<String, List<Held>> heldById = new LinkedHashMap<>();
    /** Each dealer's invitations, by dealer, the market's id and the instrument. */
    private final LinkedHashMap<String, Invitation> invitations = new LinkedHashMap<>();
    /** The market's lists, as it named them to the dealers it invited whole (an invitation's list), by that id. */
    private final Map<String, MarketList> marketLists = new HashMap<>();
    /** The dealers' quotes on a list's lines, by dealer and quote id, so a fill can be followed to its list. */
    private final LinkedHashMap<String, ListQuote> listQuotes = new LinkedHashMap<>();
    /** Fills to a dealer naming a quote the recorder has not yet reported, by dealer and quote id, with when. */
    private final LinkedHashMap<String, Long> earlyFills = new LinkedHashMap<>();
    private final LinkedHashMap<String, Long> settled = new LinkedHashMap<>();
    /** Every dealer's quotes live, as the recorder reported them sent, by dealer and quote id. */
    private final LinkedHashMap<String, Live> live = new LinkedHashMap<>();
    /** The same, by dealer and invitation, in the order sent. */
    private final Map<String, List<Live>> liveOn = new HashMap<>();
    /** Reports unasked to a dealer naming a quote the recorder has not yet reported, by dealer and quote id. */
    private final LinkedHashMap<String, Early> early = new LinkedHashMap<>();
    /** The status requests the agents sent, by agent and id, with when. */
    private final LinkedHashMap<String, Long> statusAsks = new LinkedHashMap<>();
    /** Each agent's recovery after a reconnect of its order entry, while it lasts. */
    private final LinkedHashMap<AgentId, Window> windows = new LinkedHashMap<>();
    private final Totals run;
    private final Totals interval;
    private long now = Long.MIN_VALUE;
    private long unmatched;
    private long unmatchedFills;
    private long listsSent;
    private long listLinesSent;

    // By dealer and by client (T-0122, F-010 R-08), over the whole run; guarded by the lock.
    /** Each RFQ agent's population and party id, in the order described. */
    private final LinkedHashMap<AgentId, Described> described = new LinkedHashMap<>();
    /** Each party id's agent. */
    private final Map<String, AgentId> byParty = new HashMap<>();
    private final LinkedHashMap<AgentId, DealerCounts> dealerCounts = new LinkedHashMap<>();
    /** The same over the current interval, for the dealers' quotes, outcomes and spreads (T-0123). */
    private final LinkedHashMap<AgentId, DealerCounts> dealerIntervals = new LinkedHashMap<>();
    /** Each dealer's row for the last interval ended, kept for {@link #dealers()} (T-0123). */
    private List<RfqDealers.Dealer> lastIntervalDealers = List.of();
    /** The same for the last interval in which a dealer quoted, for the summary (T-0123). */
    private List<RfqDealers.Dealer> lastQuotedDealers = List.of();
    private final LinkedHashMap<AgentId, ClientCounts> clientCounts = new LinkedHashMap<>();
    /** Each dealer's quotes filled, by dealer and quote id, so that a quote filled in parts is won once. */
    private final Set<String> wonQuotes = new HashSet<>();
    private long requestsNaming;
    private long requestDealers;
    private long listsNaming;
    private long listDealers;

    /**
     * @param lockArg    the lock it is kept under: the market tape's
     * @param symbolsArg the instruments, in report order
     */
    RfqTape(final Object lockArg, final List<String> symbolsArg) {
        this.lock = Objects.requireNonNull(lockArg, "lock");
        this.symbols = symbolsArg.toArray(String[]::new);
        for (int i = 0; i < symbols.length; i++) {
            index.put(symbols[i], i);
        }
        this.run = new Totals(symbols.length);
        this.interval = new Totals(symbols.length);
    }

    /**
     * Wrap an agent's connector so that the tape is told of the RFQ calls
     * it makes, and note the agent's role. Call it before the agent's
     * connector delivers anything.
     *
     * @param clock simulated time, for the calls' times
     */
    public MarketConnector record(final MarketConnector connector, final Role role, final LongSupplier clock) {
        Objects.requireNonNull(role, "role");
        synchronized (lock) {
            roles.put(connector.agentId(), role);
        }
        return new RecordingConnector(connector, this, clock);
    }

    /**
     * Say who an RFQ agent is, for the report by dealer and by client
     * (T-0122): its population and its party id (F-009 R-10), by which the
     * clients' requests name the dealers. Call it before the agent's
     * connector delivers anything.
     *
     * @param partyId its party id; null for none
     */
    public void describe(final AgentId agent, final String population, final @Nullable String partyId) {
        Objects.requireNonNull(agent, "agent");
        Objects.requireNonNull(population, "population");
        synchronized (lock) {
            described.put(agent, new Described(population, partyId));
            if (partyId != null) {
                byParty.put(partyId, agent);
            }
        }
    }

    /**
     * Where each instrument's fundamental value comes from, in ticks: a
     * read that moves nothing, such as the engine's last computed value.
     * Until it is given, no spread to value is measured.
     */
    public void valueFrom(final ToDoubleFunction<String> source) {
        this.values = Objects.requireNonNull(source, "source");
    }

    /** Settle every request that has ended: for the last report, once the sessions are logged out. */
    public void settleAll() {
        synchronized (lock) {
            while (!ending.isEmpty()) {
                settle(ending.poll());
            }
            // Nothing more will confirm them: count what is still held, however young.
            for (final Request r : unconfirmed) {
                if (!r.known && requests.remove(r.key, r)) {
                    unmatched++;
                }
            }
            unconfirmed.clear();
            for (final List<Held> held : heldById.values()) {
                unmatchedFills += held.size();
            }
            heldById.clear();
            // The end of the run: no quote is live, and nothing noted is decided now.
            for (final Window w : windows.values()) {
                w.forget();
            }
            windows.clear();
            for (final Live l : live.values()) {
                l.undecided = false;
            }
            live.clear();
            liveOn.clear();
            early.clear();
        }
    }

    /** Client events the tape could not match: records no call confirmed, and reports and rejects no call claimed. */
    public long[] unmatched() {
        synchronized (lock) {
            return new long[] {unmatched, unmatchedFills};
        }
    }

    // ---- the market tape's feed -------------------------------------------

    /**
     * Whether the market tape should pass this event on: RFQ events,
     * execution reports, and business rejects. Every execution report,
     * marked previously quoted or not: FIX 4.4 makes {@code OrdType}
     * optional, and a client sends no orders, so every report to it is
     * about RFQ. And session states, for the reconnects (T-0131).
     */
    static boolean concerns(final Event event) {
        return event instanceof RfqEvent || event instanceof BusinessRejectEvent
                || event instanceof ExecutionReportEvent || event instanceof SessionStateEvent;
    }

    /** An event on its way to an agent. */
    void inbound(final AgentId target, final Event event) {
        final Role role = roles.get(target);
        if (role == null) {
            return;
        }
        // Read before the lock: the engine delivers through the market tape while holding its own.
        final double value = role == Role.CLIENT ? value(event) : Double.NaN;
        synchronized (lock) {
            advance(event.deliveredAt());
            closeWindows();
            if (event instanceof SessionStateEvent state) {
                session(target, role, state);
            } else if (role == Role.DEALER) {
                dealer(target, event);
            } else {
                client(target, event, value);
            }
            sweep();
        }
    }

    private void client(final AgentId target, final Event event, final double value) {
        switch (event) {
            case QuoteEvent q -> {
                final ClientList list = lists.get(key(target, q.request().value()));
                if (list != null) {
                    final Request line = list.openLine(q.instrument());
                    if (line != null) {
                        shown(line, q, value);
                    }
                    return;
                }
                final Request r = open(target, q.request().value(), q.instrument(), q.deliveredAt());
                if (r != null && !hold(r, event, value)) {
                    shown(r, q, value);
                }
            }
            case QuoteStatusEvent s -> {
                if (s.statusRequest() == null) {
                    status(target, s, value);
                } else {
                    // An answer to a status request: taken only as one, never as a report unasked.
                    clientAnswer(target, s);
                }
            }
            case QuoteRequestRejectEvent rejected -> {
                final ClientList list = lists.get(key(target, rejected.request().value()));
                if (list != null) {
                    // The lines it names; one naming none refuses the whole list.
                    if (rejected.instruments().isEmpty()) {
                        endAll(list, Outcome.REFUSED, rejected.deliveredAt());
                    }
                    for (final String instrument : rejected.instruments()) {
                        final Request line = list.openLine(instrument);
                        if (line != null) {
                            end(line, Outcome.REFUSED, rejected.deliveredAt());
                        }
                    }
                    return;
                }
                final Request r = open(target, rejected.request().value(), rejected.instrument(),
                        rejected.deliveredAt());
                if (r != null && !hold(r, event, value)) {
                    end(r, Outcome.REFUSED, rejected.deliveredAt());
                }
            }
            case BusinessRejectEvent b -> businessReject(target, b, value);
            case ExecutionReportEvent e -> {
                final Request r = byAcceptance.get(key(target, e.clOrdId().value()));
                final Request countered = r == null ? byCounter.get(key(target, e.clOrdId().value())) : null;
                final ClientList list = r == null && countered == null ? lists.get(key(target, e.clOrdId().value()))
                        : null;
                if (countered != null) {
                    // A fill at the client's counter is its request's trade; a refusal of it ends nothing (T-0121).
                    if (e.execType() != ExecType.REJECTED) {
                        acceptance(countered, e, value);
                    }
                } else if (r != null) {
                    acceptance(r, e, value);
                } else if (list != null) {
                    // Under the list's id (a market that executes the best quote itself): the line of its instrument.
                    final Request line = list.openLine(e.instrument());
                    if (line != null) {
                        acceptance(line, e, value);
                    }
                } else {
                    holdById(target, e.clOrdId().value(), e, value);
                }
            }
            default -> {
                // An invitation to a client, or a dealer's outcome: nothing of a client's request.
            }
        }
    }

    private void status(final AgentId target, final QuoteStatusEvent s, final double value) {
        final QuoteId quote = s.quote();
        if (quote != null) {
            final Request shownFor = byQuote.get(key(target, quote.value()));
            if (shownFor != null) {
                // About a quote shown for the request, by the requester agent's rule: a 6 removes it.
                if (s.status() == QuoteStatusEvent.Status.REMOVED_FROM_MARKET && shownFor.end == null) {
                    shownFor.removed++;
                }
                if (s.status() == QuoteStatusEvent.Status.REMOVED_FROM_MARKET
                        || s.status() == QuoteStatusEvent.Status.EXPIRED) {
                    // No longer a cover (T-0123).
                    shownFor.gone.add(key(target, quote.value()));
                }
                if (s.status() == QuoteStatusEvent.Status.EXPIRED) {
                    // Its life past (T-0129): for a request ended with every quote shown expired.
                    shownFor.expired.add(key(target, quote.value()));
                }
                return;
            }
        }
        final QuoteReqId request = s.request();
        if (request == null) {
            return;
        }
        final ClientList list = lists.get(key(target, request.value()));
        if (list != null) {
            listStatus(list, s);
            return;
        }
        final Request r = open(target, request.value(), s.instrument(), s.deliveredAt());
        if (r == null || hold(r, s, value)) {
            return;
        }
        if (endsRequest(s.status())) {
            end(r, Outcome.EXPIRED, s.deliveredAt());
        }
    }

    /**
     * A report unasked under a list's id, not about a quote shown: about the
     * line of its instrument, or, naming none, the line whose acknowledgement
     * carried its quote id; with neither, about every line (F-005 R-19).
     */
    private void listStatus(final ClientList list, final QuoteStatusEvent s) {
        final String instrument = s.instrument();
        final QuoteId quote = s.quote();
        final Request line = list.about(instrument, quote);
        if (line == null) {
            if (instrument == null && endsRequest(s.status())) {
                endAll(list, Outcome.EXPIRED, s.deliveredAt());
            }
            return;
        }
        if (line.done) {
            return;
        }
        if (s.status() == QuoteStatusEvent.Status.ACCEPTED && quote != null) {
            // The line's acknowledgement: a later report under this quote id is about the line.
            list.byAck.put(quote.value(), line);
        } else if (endsRequest(s.status())) {
            end(line, Outcome.EXPIRED, s.deliveredAt());
        }
    }

    /** Whether a status about a request itself ends it, as the requester agent takes it. */
    private static boolean endsRequest(final QuoteStatusEvent.Status status) {
        return switch (status) {
            case CANCELED_ALL, REMOVED_FROM_MARKET, EXPIRED -> true;
            default -> false;
        };
    }

    /** End every line of a list still open. */
    private void endAll(final ClientList list, final Outcome outcome, final long at) {
        for (final Request line : list.lines.values()) {
            if (!line.done) {
                end(line, outcome, at);
            }
        }
    }

    private void businessReject(final AgentId target, final BusinessRejectEvent b, final double value) {
        final String ref = b.refId();
        if (ref == null || statusAsks.containsKey(key(target, ref))) {
            // A status request refused: its items are lost at the end of the recovery, or recovered by an answer.
            return;
        }
        final ClientList list = lists.get(key(target, ref));
        if (list != null) {
            endAll(list, Outcome.REFUSED, b.deliveredAt());
            return;
        }
        final Request r = requests.get(key(target, ref));
        if (r != null && r.known) {
            end(r, Outcome.REFUSED, b.deliveredAt());
            return;
        }
        if (byCounter.containsKey(key(target, ref))) {
            // A counter refused (a venue without counters): the client chooses again, and the request goes on.
            return;
        }
        final Request accepted = byAcceptance.get(key(target, ref));
        if (accepted != null) {
            count(accepted.list == null ? Count.ACCEPTANCES_REFUSED : Count.LIST_ACCEPTANCES_REFUSED,
                    accepted.instrument, 1L);
            end(accepted, Outcome.REFUSED, b.deliveredAt());
            return;
        }
        if (!settled.containsKey(key(target, ref))) {
            // About a request or an acceptance not yet told of: kept by its id until the call is.
            holdById(target, ref, b, value);
        }
    }

    private void holdById(final AgentId target, final String id, final Event event, final double value) {
        heldById.computeIfAbsent(key(target, id), k -> new ArrayList<>(2))
                .add(new Held(event, value, event.deliveredAt()));
    }

    /** Apply what was held by this id, now that a call has told of it. */
    private void replayHeld(final AgentId client, final String id) {
        final List<Held> held = heldById.remove(key(client, id));
        if (held != null) {
            for (final Held h : held) {
                client(client, h.event, h.value);
            }
        }
    }

    private void acceptance(final Request r, final ExecutionReportEvent e, final double value) {
        final boolean line = r.list != null;
        if (e.execType() == ExecType.REJECTED) {
            count(line ? Count.LIST_ACCEPTANCES_REFUSED : Count.ACCEPTANCES_REFUSED, r.instrument, 1L);
            return;
        }
        if (!isFill(e)) {
            return;
        }
        count(Count.RFQ_VOLUME, r.instrument, e.lastQty());
        improvement(r, e, value);
        cover(r, e, value);
        final Side side = r.side;
        if (r.twoWay) {
            // On the side the client's fill reports, which is what moved its position (T-0124).
            edge(Sum.TWO_WAY_TRADED_EDGE, r.instrument, e.side(), e.lastPriceTicks(), value);
        } else if (side != null) {
            edge(line ? Sum.LIST_TRADED_EDGE : Sum.TRADED_EDGE, r.instrument, side, e.lastPriceTicks(), value);
        }
        end(r, Outcome.TRADED, e.deliveredAt());
    }

    /**
     * A fill at the client's counter, or on a re-quote answering it, adds
     * its improvement over the countered quote, on the side the fill
     * reports, in bp of the value, in the client's favour (T-0121).
     */
    private void improvement(final Request r, final ExecutionReportEvent e, final double value) {
        final long[] before = r.countered;
        if (before == null || r.instrument < 0 || !(value > 0.0)) {
            return;
        }
        final boolean atCounter = e.clOrdId().value().equals(r.counter);
        if (!atCounter && !r.acceptedRequote) {
            return;
        }
        final boolean buying = e.side() == Side.BUY;
        final long quoted = buying ? before[1] : before[0];
        if (quoted == RfqEvent.NO_PRICE) {
            return;
        }
        final double bps = (buying ? quoted - e.lastPriceTicks() : e.lastPriceTicks() - quoted) / value * BASIS_POINTS;
        add(atCounter ? Sum.COUNTER_IMPROVEMENT : Sum.REQUOTE_IMPROVEMENT, r.instrument, bps);
    }

    /**
     * The cover of a client's trade (T-0123, F-010 design, "The report:
     * covers"): the best of the other quotes shown for the request, still
     * live, with a price on the side traded. Counted at the first fill, with
     * its distance from the fill in bp of the value, in the client's favour.
     * A fill under a list's id names no quote: the quote at the fill's price
     * is taken for the one traded.
     */
    private void cover(final Request r, final ExecutionReportEvent e, final double value) {
        if (r.coverCounted || r.instrument < 0) {
            return;
        }
        r.coverCounted = true;
        final boolean buying = e.side() == Side.BUY;
        @Nullable String traded = r.tradedQuote;
        if (traded == null) {
            for (final Map.Entry<String, long[]> q : r.prices.entrySet()) {
                if ((buying ? q.getValue()[1] : q.getValue()[0]) == e.lastPriceTicks()) {
                    traded = q.getKey();
                    break;
                }
            }
        }
        long best = RfqEvent.NO_PRICE;
        for (final Map.Entry<String, long[]> q : r.prices.entrySet()) {
            final long price = buying ? q.getValue()[1] : q.getValue()[0];
            if (q.getKey().equals(traded) || r.gone.contains(q.getKey()) || price == RfqEvent.NO_PRICE) {
                continue;
            }
            if (best == RfqEvent.NO_PRICE || (buying ? price < best : price > best)) {
                best = price;
            }
        }
        if (best == RfqEvent.NO_PRICE) {
            return;
        }
        count(Count.COVERED_TRADES, r.instrument, 1L);
        if (value > 0.0) {
            add(Sum.COVER_DISTANCE, r.instrument,
                    (buying ? best - e.lastPriceTicks() : e.lastPriceTicks() - best) / value * BASIS_POINTS);
        }
    }

    private static boolean isFill(final ExecutionReportEvent e) {
        final boolean fill = e.execType() == ExecType.TRADE || e.execType() == ExecType.FILL
                || e.execType() == ExecType.PARTIAL_FILL;
        return fill && e.lastQty() > 0L;
    }

    private void shown(final Request r, final QuoteEvent q, final double value) {
        if (r.twoWay) {
            shownTwoWay(r, q, value);
            return;
        }
        final Side side = r.side;
        // As the requester agent counts them: tradeable, a price on its side, and before the request ended.
        if (side == null || !q.tradeable() || r.end != null) {
            return;
        }
        final long price = q.priceFor(side);
        if (price == RfqEvent.NO_PRICE) {
            return;
        }
        r.shown++;
        final String key = key(r.agent, q.quote().value());
        byQuote.put(key, r);
        r.keys.add(key);
        noteShown(r, q, key);
        final boolean line = r.list != null;
        count(line ? Count.LIST_QUOTES_SHOWN : Count.QUOTES_SHOWN, r.instrument, 1L);
        edge(line ? Sum.LIST_QUOTED_EDGE : Sum.QUOTED_EDGE, r.instrument, side, price, value);
    }

    /**
     * A quote shown for a two-way request (T-0124): counted when tradeable
     * and with both prices, as the tape cannot know the client's side, and
     * its width measured; not in the one-way quotes' distance from value.
     */
    private void shownTwoWay(final Request r, final QuoteEvent q, final double value) {
        if (!q.tradeable() || r.end != null || q.bidPriceTicks() == RfqEvent.NO_PRICE
                || q.offerPriceTicks() == RfqEvent.NO_PRICE) {
            return;
        }
        r.shown++;
        final String key = key(r.agent, q.quote().value());
        byQuote.put(key, r);
        r.keys.add(key);
        noteShown(r, q, key);
        count(Count.QUOTES_SHOWN, r.instrument, 1L);
        count(Count.TWO_WAY_QUOTES_SHOWN, r.instrument, 1L);
        if (r.instrument >= 0 && value > 0.0) {
            add(Sum.TWO_WAY_WIDTH, r.instrument, (q.offerPriceTicks() - q.bidPriceTicks()) / value * BASIS_POINTS);
        }
    }

    /** A quote shown's prices, and whether it is a re-quote answering the client's counter (T-0121). */
    private static void noteShown(final Request r, final QuoteEvent q, final String key) {
        r.prices.put(key, new long[] {q.bidPriceTicks(), q.offerPriceTicks()});
        final String counter = r.counter;
        if (counter != null && counter.equals(q.counter())) {
            r.requotes.add(key);
        }
    }

    private void invited(final AgentId dealer, final QuoteRequestEvent invitation) {
        final String key = invitationKey(dealer, invitation.request(), invitation.instrument());
        final Integer at = index.get(invitation.instrument());
        if (at == null || invitations.containsKey(key)) {
            return;
        }
        final String list = invitation.list();
        final MarketList of = list == null ? null : marketLists.computeIfAbsent(list, k -> new MarketList());
        invitations.put(key, new Invitation(invitation.deliveredAt(), of));
        count(Count.INVITATIONS, at, 1L);
        final DealerCounts mine = dealerCounts(dealer);
        mine.invitations++;
        if (of != null) {
            count(Count.DEALER_LIST_LINES, at, 1L);
            mine.listLines++;
        }
    }

    // ---- the recorders' feed ------------------------------------------------

    /** A client sent a request. */
    void requested(final AgentId client, final QuoteReqId id, final RfqRequest request, final long at) {
        synchronized (lock) {
            if (roles.get(client) != Role.CLIENT) {
                return;
            }
            advance(at);
            final Integer instrument = index.get(request.instrument());
            final Request r = open(client, id.value(), request.instrument(), at);
            if (instrument == null || r == null || r.known) {
                sweep();
                return;
            }
            r.known = true;
            r.instrument = instrument;
            r.side = request.side();
            r.twoWay = request.twoWay();
            timed(r, request.windowNanos());
            count(Count.SENT, instrument, 1L);
            if (r.twoWay) {
                count(Count.TWO_WAY_SENT, instrument, 1L);
            }
            named(client, request.dealers());
            requestsNaming++;
            requestDealers += request.dealers().size();
            claim(client, r, at);
            final List<Held> held = r.held;
            r.held = null;
            replay(client, held);
            replayHeld(client, id.value());
            sweep();
        }
    }

    /**
     * A client sent a list (T-0119): a record a line, keyed by the client,
     * the list's id and the line's instrument. What came about the id before
     * is placed on the lines now.
     */
    void requestedList(final AgentId client, final QuoteReqId id, final List<RfqRequest> lines, final long at) {
        synchronized (lock) {
            if (roles.get(client) != Role.CLIENT) {
                return;
            }
            advance(at);
            final String key = key(client, id.value());
            if (lists.containsKey(key) || settled.containsKey(key)) {
                sweep();
                return;
            }
            // Events that came before the call were held under the client and the id, as a single request's are.
            final Request first = requests.get(key);
            List<Held> held = null;
            if (first != null && !first.known) {
                requests.remove(key, first);
                held = first.held;
                first.held = null;
                // No record to confirm: the unconfirmed queue lets it go.
                first.known = true;
            }
            final ClientList list = new ClientList(key);
            for (final RfqRequest line : lines) {
                final Integer instrument = index.get(line.instrument());
                if (instrument == null || list.lines.containsKey(line.instrument())) {
                    continue;
                }
                final Request r = new Request(client, key + SEPARATOR + line.instrument(), at);
                r.list = list;
                r.known = true;
                r.instrument = instrument;
                r.side = line.side();
                timed(r, line.windowNanos());
                requests.put(r.key, r);
                list.lines.put(line.instrument(), r);
                list.unsettled++;
                count(Count.LIST_LINES_SENT, instrument, 1L);
                named(client, line.dealers());
                claim(client, r, at);
            }
            listsSent++;
            listsNaming++;
            listDealers += lines.isEmpty() ? 0 : lines.get(0).dealers().size();
            listLinesSent += list.lines.size();
            if (list.unsettled == 0) {
                // Nothing in the table: nothing to follow.
                settled.put(key, now);
            } else {
                lists.put(key, list);
            }
            replay(client, held);
            replayHeld(client, id.value());
            sweep();
        }
    }

    /**
     * The client's open request in the request's instrument is now this one:
     * one still open before it is forgotten, or lost if a reconnect noted it.
     */
    private void claim(final AgentId client, final Request r, final long at) {
        final Request before = openIn.put(key(client, Integer.toString(r.instrument)), r);
        if (before != null && before != r && before.end == null) {
            if (before.undecided) {
                // Noted at a reconnect and not taken up: the client asks again only once its wait has lost
                // it (F-005 R-18), so it is lost, as the agent counts it, and not forgotten (T-0131).
                before.undecided = false;
                count(Count.REQUESTS_LOST, before.instrument, 1L);
                end(before, Outcome.EXPIRED, at);
            } else {
                end(before, Outcome.FORGOTTEN, at);
            }
        }
    }

    private void replay(final AgentId client, final @Nullable List<Held> held) {
        if (held != null) {
            for (final Held h : held) {
                client(client, h.event, h.value);
            }
        }
    }

    /** A client accepted a quote shown, under this id. */
    void accepted(final AgentId client, final QuoteId quote, final ClOrdId acceptance, final long at) {
        synchronized (lock) {
            advance(at);
            final Request r = byQuote.get(key(client, quote.value()));
            if (r == null) {
                return;
            }
            count(r.list == null ? Count.ACCEPTED : Count.LIST_ACCEPTED, r.instrument, 1L);
            r.acceptedRequote = r.requotes.contains(key(client, quote.value()));
            r.tradedQuote = key(client, quote.value());
            final String key = key(client, acceptance.value());
            byAcceptance.put(key, r);
            r.keys.add(key);
            replayHeld(client, acceptance.value());
            sweep();
        }
    }

    /** A client passed on a quote shown. */
    void passed(final AgentId client, final QuoteId quote, final long at) {
        synchronized (lock) {
            advance(at);
            final Request r = byQuote.get(key(client, quote.value()));
            if (r != null) {
                end(r, Outcome.PASSED, at);
            }
            sweep();
        }
    }

    /**
     * A client countered a quote shown under this id (T-0121): counted for
     * the request's security, and the id claimed for the request, under
     * which the fill comes if the dealer accepts. A refusal of it, by
     * business reject or execution report, ends nothing.
     */
    void countered(final AgentId client, final QuoteId quote, final ClOrdId counter, final long at) {
        synchronized (lock) {
            advance(at);
            final String quoteKey = key(client, quote.value());
            final Request r = byQuote.get(quoteKey);
            if (r == null) {
                sweep();
                return;
            }
            count(Count.COUNTERS_SENT, r.instrument, 1L);
            r.counter = counter.value();
            r.countered = r.prices.get(quoteKey);
            r.tradedQuote = quoteKey;
            final String key = key(client, counter.value());
            byCounter.put(key, r);
            r.keys.add(key);
            replayHeld(client, counter.value());
            sweep();
        }
    }

    /** A dealer accepted ({@code accepted}) or declined a counter on its quote in this instrument (T-0121). */
    void counterAnswered(final AgentId dealer, final String instrument, final boolean accepted, final long at) {
        synchronized (lock) {
            final Integer i = index.get(instrument);
            if (roles.get(dealer) != Role.DEALER || i == null) {
                return;
            }
            advance(at);
            count(accepted ? Count.COUNTERS_ACCEPTED : Count.COUNTERS_DECLINED, i, 1L);
            sweep();
        }
    }

    /** A dealer quoted, or revised its quote, under this id. */
    void quoted(final AgentId dealer, final DealerQuote quote, final QuoteId id, final long at) {
        // Read before the lock, as for the clients' events: the engine delivers holding its own.
        final double value = value(quote.instrument());
        synchronized (lock) {
            final Integer i = index.get(quote.instrument());
            if (roles.get(dealer) != Role.DEALER || i == null) {
                return;
            }
            advance(at);
            closeWindows();
            final String key = invitationKey(dealer, quote.request(), quote.instrument());
            Invitation invitation = invitations.get(key);
            if (invitation == null) {
                invitation = new Invitation(at, null);
                invitations.put(key, invitation);
            }
            if (quote.counter() != null) {
                // A re-quote answering a counter (T-0121): a revision, and the dealer's answer.
                count(Count.COUNTERS_REQUOTED, i, 1L);
            }
            if (quote.lifeNanos() > 0L) {
                count(Count.TIMED_QUOTES, i, 1L);
            }
            if (invitation.quoted) {
                count(Count.REVISIONS, i, 1L);
            } else {
                invitation.quoted = true;
                count(Count.DEALER_QUOTED, i, 1L);
                if (quote.twoWay()) {
                    count(Count.TWO_WAY_DEALER_QUOTED, i, 1L);
                }
                dealerCounts(dealer).quoted++;
            }
            spread(dealerCounts(dealer), quote, value);
            spread(dealerInterval(dealer), quote, value);
            final String quoteKey = key(dealer, id.value());
            final MarketList list = invitation.list;
            final boolean filled = earlyFills.remove(quoteKey) != null;
            if (list != null) {
                // Followed to its fill, for the dealers the list traded with.
                listQuotes.put(quoteKey, new ListQuote(list, at));
                if (filled) {
                    list.dealers.add(dealer);
                }
            }
            final Early before = early.remove(quoteKey);
            if (filled || (before != null && before.status != QuoteStatusEvent.Status.ACCEPTED)) {
                // The market filled or ended it before the call was told of: it was never live.
                sweep();
                return;
            }
            final Live l = new Live(dealer, quoteKey, key, i);
            live.put(quoteKey, l);
            liveOn.computeIfAbsent(key, k -> new ArrayList<>(2)).add(l);
            if (before != null) {
                acknowledged(l);
            }
            sweep();
        }
    }

    /** A dealer withdrew a quote ({@code quote} non-null), or declined an invitation. */
    void dealt(final AgentId dealer, final String instrument, final @Nullable QuoteId quote, final boolean declined,
               final long at) {
        synchronized (lock) {
            final Integer i = index.get(instrument);
            if (roles.get(dealer) != Role.DEALER || i == null) {
                return;
            }
            advance(at);
            closeWindows();
            count(declined ? Count.DEALER_DECLINED : Count.WITHDRAWALS, i, 1L);
            if (declined) {
                dealerCounts(dealer).declined++;
            }
            if (!declined && quote != null) {
                final Live l = live.get(key(dealer, quote.value()));
                if (l != null) {
                    if (l.undecided) {
                        // Withdrawn while noted at a reconnect: lost.
                        l.undecided = false;
                        count(Count.QUOTES_LOST, l.instrument, 1L);
                    }
                    endQuote(l);
                }
            }
            sweep();
        }
    }

    /** An agent asked where its requests or quotes stand, under this id. */
    void statusAsked(final AgentId agent, final QuoteStatusReqId id, final long at) {
        synchronized (lock) {
            if (!roles.containsKey(agent)) {
                return;
            }
            advance(at);
            final String key = key(agent, id.value());
            statusAsks.put(key, at);
            // A business reject of the ask, come before the call was told of, is not a request's.
            heldById.remove(key);
            sweep();
        }
    }

    // ---- reconnects (T-0131) ----------------------------------------------

    /** At a {@code READY} after order entry logged on again: note what the agent had open. */
    private void session(final AgentId agent, final Role role, final SessionStateEvent e) {
        if (!e.orderEntryReconnected() || !MarketConnectorState.READY.name().equals(e.newState())) {
            return;
        }
        final Window w = new Window(e.deliveredAt() + RECOVERY_NANOS);
        final Window before = windows.remove(agent);
        if (before != null) {
            // A drop during the wait: what the last one left undecided is noted again, with the new wait.
            for (final Request r : before.requests) {
                if (r.undecided) {
                    w.requests.add(r);
                }
            }
            for (final Live l : before.quotes) {
                if (l.undecided) {
                    w.quotes.add(l);
                }
            }
        }
        if (role == Role.CLIENT) {
            for (final Request r : requests.values()) {
                if (r.agent.equals(agent) && r.known && r.end == null && !r.undecided) {
                    w.requests.add(r);
                }
            }
            for (final Request r : w.requests) {
                r.undecided = true;
                r.recovered = false;
            }
        } else {
            for (final Live l : live.values()) {
                if (l.agent.equals(agent) && !l.undecided) {
                    l.undecided = true;
                    w.quotes.add(l);
                }
            }
        }
        if (!w.requests.isEmpty() || !w.quotes.isEmpty()) {
            windows.put(agent, w);
        }
    }

    /** An answer to a client: about a quote shown, a priced quote not shown, or the request (F-005 R-18). */
    private void clientAnswer(final AgentId target, final QuoteStatusEvent s) {
        if (!windows.containsKey(target)) {
            // No recovery running: an answer to one over, which the agent ignores too.
            return;
        }
        final QuoteId quote = s.quote();
        Request r = quote == null ? null : byQuote.get(key(target, quote.value()));
        final boolean aboutShown = r != null;
        if (r == null) {
            final QuoteReqId request = s.request();
            final ClientList list = request == null ? null : lists.get(key(target, request.value()));
            if (list != null) {
                // About the line of its instrument, or the line whose acknowledgement carried its quote id.
                r = list.about(s.instrument(), quote);
            } else {
                r = request == null ? null : requests.get(key(target, request.value()));
            }
        }
        if (r == null || !r.known || !(r.undecided || r.recovered)) {
            // About nothing noted at the reconnect: not an item.
            return;
        }
        final Side side = r.side;
        // A two-way request's quote has both prices (T-0124); a one-way one's, a price on its side.
        final boolean priced = r.twoWay
                ? s.bidPriceTicks() != RfqEvent.NO_PRICE && s.offerPriceTicks() != RfqEvent.NO_PRICE
                : side != null && priceOn(s, side) != RfqEvent.NO_PRICE;
        final boolean aboutUnshown = !aboutShown && quote != null && priced;
        final boolean accepted = s.status() == QuoteStatusEvent.Status.ACCEPTED;
        if (r.undecided && accepted) {
            r.undecided = false;
            if (!endedOtherwise(r)) {
                r.recovered = true;
                count(Count.REQUESTS_RECOVERED, r.instrument, 1L);
            }
        }
        if (!r.recovered || r.end != null) {
            return;
        }
        if (aboutUnshown && accepted && s.tradeable() && quote != null) {
            // What the market shows again: the client may take it, but it is not a quote shown.
            final String key = key(target, quote.value());
            byQuote.put(key, r);
            r.keys.add(key);
        } else if (!aboutShown && !aboutUnshown) {
            // Taken up, then ended by the market: as the agent takes it, once. 0 confirms it.
            if (endsRequest(s.status())) {
                end(r, Outcome.EXPIRED, s.deliveredAt());
            }
        }
    }

    /** Whether a noted request ended, before it was decided, other than by the client's own pass. */
    private static boolean endedOtherwise(final Request r) {
        return r.traded || (r.end != null && r.end != Outcome.PASSED);
    }

    private static long priceOn(final QuoteStatusEvent s, final Side requesterSide) {
        return requesterSide == Side.BUY ? s.offerPriceTicks() : s.bidPriceTicks();
    }

    /** What a dealer is told: invitations, and what ends or answers about its quotes. */
    private void dealer(final AgentId target, final Event event) {
        switch (event) {
            case QuoteRequestEvent invitation -> invited(target, invitation);
            case QuoteStatusEvent s -> {
                if (s.statusRequest() == null) {
                    dealerStatus(target, s);
                } else {
                    dealerAnswer(target, s);
                }
            }
            case QuoteResponseEvent outcome -> {
                if (outcome.responseType() == QuoteResponseEvent.ResponseType.COUNTER) {
                    // A countered quote stands at the market until the counter is answered (T-0121, T-0123).
                    return;
                }
                final QuoteId quote = outcome.quote();
                final Live l = quote == null ? null : live.get(key(target, quote.value()));
                if (l != null) {
                    // A cover or traded away on a quote of its still live: the agent's rule (T-0123, F-005 R-23).
                    final boolean cover = outcome.responseType() == QuoteResponseEvent.ResponseType.COVER;
                    if (cover || outcome.responseType() == QuoteResponseEvent.ResponseType.DONE_AWAY) {
                        for (final DealerCounts c : List.of(dealerCounts(target), dealerInterval(target))) {
                            if (cover) {
                                c.covered++;
                            } else {
                                c.tradedAway++;
                            }
                        }
                    }
                    endQuote(l);
                }
            }
            case ExecutionReportEvent e -> {
                final String key = key(target, e.clOrdId().value());
                final Live l = live.get(key);
                if (l != null) {
                    endQuote(l);
                }
                if (isFill(e)) {
                    if (wonQuotes.add(key)) {
                        dealerCounts(target).won++;
                        dealerInterval(target).won++;
                    }
                    final ListQuote on = listQuotes.get(key);
                    if (on != null) {
                        on.list().dealers.add(target);
                    } else if (l == null) {
                        // Perhaps a quote the recorder has not yet told of: kept for it a while.
                        earlyFills.putIfAbsent(key, e.deliveredAt());
                    }
                }
            }
            default -> {
                // Nothing of a dealer's quotes.
            }
        }
    }

    /** A report unasked about a dealer's quote: a 0 acknowledges it, and 1, 4, 5, 6, 7 and 9 end it. */
    private void dealerStatus(final AgentId target, final QuoteStatusEvent s) {
        final QuoteId quote = s.quote();
        if (quote == null || !(s.status() == QuoteStatusEvent.Status.ACCEPTED || ends(s.status()))) {
            return;
        }
        final String key = key(target, quote.value());
        final Live l = live.get(key);
        if (l == null) {
            if (!early.containsKey(key) || ends(s.status())) {
                // Perhaps a quote the recorder has not yet told of: kept for it a while.
                early.put(key, new Early(s.status(), s.deliveredAt()));
            }
            return;
        }
        if (ends(s.status())) {
            if (s.status() == QuoteStatusEvent.Status.EXPIRED && latest(l)) {
                // Its life past while it was the dealer's live quote, as the dealer counts it (T-0129).
                count(Count.QUOTES_EXPIRED, l.instrument, 1L);
            }
            endQuote(l);
        } else {
            acknowledged(l);
        }
    }

    /** Whether {@code l} is the latest quote the dealer sent on its invitation that is still live. */
    private boolean latest(final Live l) {
        final List<Live> on = liveOn.get(l.invitation);
        return on != null && !on.isEmpty() && on.get(on.size() - 1) == l;
    }

    /** A request or line sent with a window (T-0129): counted, and its window added to the mean. */
    private void timed(final Request r, final long windowNanos) {
        if (windowNanos <= 0L) {
            return;
        }
        r.timed = true;
        count(Count.TIMED_REQUESTS, r.instrument, 1L);
        add(Sum.WINDOW_SECONDS, r.instrument, windowNanos / NANOS_PER_SECOND);
    }

    private static boolean ends(final QuoteStatusEvent.Status status) {
        return switch (status) {
            case CANCELED_FOR_SYMBOL, CANCELED_ALL, REJECTED, REMOVED_FROM_MARKET, EXPIRED, QUOTE_NOT_FOUND -> true;
            default -> false;
        };
    }

    /**
     * A quote acknowledged: the dealer's earlier quotes on the invitation are
     * no longer live. One noted at a reconnect and not yet decided is lost: a
     * dealer quotes again on an invitation only once it has taken its quote
     * to be gone (F-010 design, "Reconnects").
     */
    private void acknowledged(final Live l) {
        final List<Live> on = liveOn.get(l.invitation);
        if (on == null) {
            return;
        }
        for (final Live earlier : new ArrayList<>(on)) {
            if (earlier == l) {
                break;
            }
            if (earlier.undecided) {
                earlier.undecided = false;
                count(Count.QUOTES_LOST, earlier.instrument, 1L);
            }
            endQuote(earlier);
        }
    }

    /** An answer to a dealer: about its quote when it names one noted, recovered at 0 and lost otherwise. */
    private void dealerAnswer(final AgentId target, final QuoteStatusEvent s) {
        final QuoteId quote = s.quote();
        if (quote == null || !windows.containsKey(target)) {
            return;
        }
        final Live l = live.get(key(target, quote.value()));
        if (l == null || !l.undecided) {
            return;
        }
        l.undecided = false;
        if (s.status() == QuoteStatusEvent.Status.ACCEPTED) {
            count(Count.QUOTES_RECOVERED, l.instrument, 1L);
        } else {
            count(Count.QUOTES_LOST, l.instrument, 1L);
            endQuote(l);
        }
    }

    /** A quote no longer live; noted and undecided, it is counted neither way. */
    private void endQuote(final Live l) {
        l.undecided = false;
        live.remove(l.key, l);
        final List<Live> on = liveOn.get(l.invitation);
        if (on != null) {
            on.remove(l);
            if (on.isEmpty()) {
                liveOn.remove(l.invitation);
            }
        }
    }

    /** Decide what each recovery whose wait is over left undecided: lost. */
    private void closeWindows() {
        final Iterator<Window> open = windows.values().iterator();
        while (open.hasNext()) {
            final Window w = open.next();
            if (w.endsAt > now) {
                continue;
            }
            open.remove();
            for (final Request r : w.requests) {
                if (!r.undecided) {
                    continue;
                }
                r.undecided = false;
                if (endedOtherwise(r)) {
                    continue;
                }
                count(Count.REQUESTS_LOST, r.instrument, 1L);
                // As the market ended it, at the moment of its loss; a request the client passed stays passed.
                end(r, Outcome.EXPIRED, w.endsAt);
            }
            for (final Live l : w.quotes) {
                if (l.undecided) {
                    l.undecided = false;
                    count(Count.QUOTES_LOST, l.instrument, 1L);
                    endQuote(l);
                }
            }
        }
    }

    // ---- the report -------------------------------------------------------

    /**
     * Every instrument's figures since the tape started and over the
     * interval, as of {@code nowNanos}; called under the lock, by the
     * market tape's report.
     */
    List<List<RfqLine>> report(final long nowNanos, final boolean endsInterval) {
        synchronized (lock) {
            advance(nowNanos);
            closeWindows();
            sweep();
            final long[] open = new long[symbols.length];
            for (final Request r : requests.values()) {
                // A single request's column, as the others from sent to the spreads: lines are counted apart.
                if (r.known && r.list == null) {
                    open[r.instrument]++;
                }
            }
            final List<RfqLine> whole = new ArrayList<>();
            final List<RfqLine> lately = new ArrayList<>();
            for (int i = 0; i < symbols.length; i++) {
                whole.add(run.line(symbols[i], i, open[i]));
                lately.add(interval.line(symbols[i], i, open[i]));
            }
            if (endsInterval) {
                interval.clear();
                // Each dealer that quoted or was told an outcome in the interval (T-0123), then afresh.
                final List<RfqDealers.Dealer> rows = new ArrayList<>();
                for (final Map.Entry<AgentId, DealerCounts> e : dealerIntervals.entrySet()) {
                    final RfqDealers.Dealer row = e.getValue().active() ? dealerRow(e.getKey(), e.getValue()) : null;
                    if (row != null) {
                        rows.add(row);
                    }
                }
                lastIntervalDealers = List.copyOf(rows);
                if (rows.stream().anyMatch(d -> d.quotes() > 0L)) {
                    lastQuotedDealers = lastIntervalDealers;
                }
                dealerIntervals.clear();
            }
            return List.of(whole, lately);
        }
    }

    /** By dealer and by client over the whole run (T-0122). */
    RfqDealers dealers() {
        synchronized (lock) {
            final List<RfqDealers.Dealer> rows = new ArrayList<>();
            for (final Map.Entry<AgentId, Described> e : described.entrySet()) {
                if (roles.get(e.getKey()) != Role.DEALER) {
                    continue;
                }
                final RfqDealers.Dealer row = dealerRow(e.getKey(),
                        dealerCounts.getOrDefault(e.getKey(), new DealerCounts()));
                if (row != null) {
                    rows.add(row);
                }
            }
            final List<RfqDealers.Panel> panels = new ArrayList<>();
            for (final Map.Entry<AgentId, ClientCounts> e : clientCounts.entrySet()) {
                final Described who = described.get(e.getKey());
                final String population = who == null ? "" : who.population();
                for (final Map.Entry<String, long[]> n : e.getValue().named.entrySet()) {
                    final AgentId dealer = byParty.get(n.getKey());
                    panels.add(new RfqDealers.Panel(e.getKey().value(), population,
                            dealer == null ? n.getKey() : dealer.value(), n.getValue()[0], e.getValue().sent));
                }
            }
            return new RfqDealers(rows, panels, requestsNaming, requestDealers, listsNaming, listDealers,
                    lastIntervalDealers, lastQuotedDealers);
        }
    }

    /** The lists over the whole run (T-0119): those the clients sent, and the dealers the market's traded with. */
    RfqLists lists() {
        synchronized (lock) {
            final long[] with = new long[RfqLists.TRADED_WITH_BUCKETS];
            for (final MarketList list : marketLists.values()) {
                final int n = list.dealers.size();
                if (n > 0) {
                    with[Math.min(n, RfqLists.TRADED_WITH_BUCKETS) - 1]++;
                }
            }
            final List<Long> tradedWith = new ArrayList<>(with.length);
            for (final long count : with) {
                tradedWith.add(count);
            }
            return new RfqLists(listsSent, listLinesSent, marketLists.size(), tradedWith);
        }
    }

    // ---- internals ------------------------------------------------------------

    private DealerCounts dealerCounts(final AgentId dealer) {
        return dealerCounts.computeIfAbsent(dealer, k -> new DealerCounts());
    }

    private DealerCounts dealerInterval(final AgentId dealer) {
        return dealerIntervals.computeIfAbsent(dealer, k -> new DealerCounts());
    }

    /** A dealer's row from its counts; null for an agent not described as one. */
    private RfqDealers.@Nullable Dealer dealerRow(final AgentId dealer, final DealerCounts c) {
        final Described who = described.get(dealer);
        if (who == null || roles.get(dealer) != Role.DEALER) {
            return null;
        }
        return new RfqDealers.Dealer(dealer.value(), who.population(), who.partyId(), c.invitations, c.listLines,
                c.quoted, c.declined, c.won, c.covered, c.tradedAway, c.quotes, c.spreadToValueBps());
    }

    /** A client's request or line sent, naming these dealers by party id. */
    private void named(final AgentId client, final List<String> dealers) {
        final ClientCounts c = clientCounts.computeIfAbsent(client, k -> new ClientCounts());
        c.sent++;
        for (final String dealer : dealers) {
            c.named.computeIfAbsent(dealer, k -> new long[1])[0]++;
        }
    }

    /**
     * A dealer's quote, counted, and each side's distance from value on the
     * dealer's side, in bp of the value, added to its spread (T-0123).
     */
    private static void spread(final DealerCounts c, final DealerQuote quote, final double value) {
        c.quotes++;
        if (!(value > 0.0)) {
            return;
        }
        if (quote.offerPriceTicks() != RfqEvent.NO_PRICE) {
            c.spreadBps += (quote.offerPriceTicks() - value) / value * BASIS_POINTS;
            c.spreads++;
        }
        if (quote.bidPriceTicks() != RfqEvent.NO_PRICE) {
            c.spreadBps += (value - quote.bidPriceTicks()) / value * BASIS_POINTS;
            c.spreads++;
        }
    }

    private double value(final Event event) {
        final String instrument = event instanceof QuoteEvent q ? q.instrument()
                : event instanceof ExecutionReportEvent e ? e.instrument() : null;
        return value(instrument);
    }

    private double value(final @Nullable String instrument) {
        final ToDoubleFunction<String> source = values;
        if (source == null || instrument == null || !index.containsKey(instrument)) {
            return Double.NaN;
        }
        try {
            return source.applyAsDouble(instrument);
        } catch (final RuntimeException e) {
            return Double.NaN;
        }
    }

    /** The request's record, opened if this is its first sight; null if it is settled. */
    private @Nullable Request open(final AgentId client, final String id, final @Nullable String instrument,
                                   final long at) {
        final String key = key(client, id);
        if (settled.containsKey(key)) {
            return null;
        }
        Request r = requests.get(key);
        if (r == null) {
            r = new Request(client, key, at);
            final Integer i = instrument == null ? null : index.get(instrument);
            r.instrument = i == null ? -1 : i;
            requests.put(key, r);
            unconfirmed.add(r);
        }
        return r;
    }

    /** Keep an event about a request its client's call has not been told of; whether it was kept. */
    private static boolean hold(final Request r, final Event event, final double value) {
        if (r.known) {
            return false;
        }
        if (r.held == null) {
            r.held = new ArrayList<>(2);
        }
        r.held.add(new Held(event, value, event.deliveredAt()));
        return true;
    }

    private void end(final Request r, final Outcome outcome, final long at) {
        if (outcome == Outcome.TRADED) {
            r.traded = true;
        } else if (outcome == Outcome.PASSED) {
            r.passed = true;
        }
        if (r.end == null) {
            r.end = outcome;
            r.endAt = at;
            ending.add(r);
        }
    }

    private void settle(final Request r) {
        if (!requests.remove(r.key, r)) {
            return;
        }
        r.done = true;
        final Outcome end = r.traded ? Outcome.TRADED : r.passed ? Outcome.PASSED : Objects.requireNonNull(r.end);
        final int i = r.instrument;
        final ClientList list = r.list;
        if (list == null) {
            count(end.count, i, 1L);
            if (r.twoWay && end == Outcome.REFUSED) {
                count(Count.TWO_WAY_REFUSED, i, 1L);
            } else if (r.twoWay && end == Outcome.TRADED) {
                count(Count.TWO_WAY_TRADED, i, 1L);
            }
        } else {
            count(end.lineCount, i, 1L);
        }
        if (r.timed && end == Outcome.EXPIRED) {
            // Ended by the market without a trade (T-0129): no quote in its window, or every quote shown gone, one
            // at least by its life (a revised quote is reported removed, not expired).
            if (r.shown == 0) {
                count(Count.ENDED_UNQUOTED, i, 1L);
            } else if (!r.expired.isEmpty() && r.gone.size() >= r.shown) {
                count(Count.ENDED_QUOTES_EXPIRED, i, 1L);
            }
        }
        if (end != Outcome.REFUSED) {
            final int drawn = Math.max(0, r.shown - r.removed);
            if (list == null) {
                count(Count.DRAWN_QUOTES, i, drawn);
                run.drew[Math.min(drawn, MOST_DRAWN)][i]++;
                interval.drew[Math.min(drawn, MOST_DRAWN)][i]++;
            } else {
                count(Count.LIST_DRAWN_QUOTES, i, drawn);
            }
            if (r.shown > 0) {
                count(list == null ? Count.QUOTED : Count.LIST_LINES_QUOTED, i, 1L);
                if (r.twoWay) {
                    count(Count.TWO_WAY_QUOTED, i, 1L);
                }
            }
        }
        for (final String key : r.keys) {
            byQuote.remove(key, r);
            byAcceptance.remove(key, r);
            byCounter.remove(key, r);
        }
        openIn.remove(key(r.agent, Integer.toString(i)), r);
        settled.put(r.key, now);
        if (list != null) {
            list.unsettled--;
            if (list.unsettled == 0) {
                // Every line settled: anything later about the list is ignored, as about a settled request.
                lists.remove(list.key, list);
                settled.put(list.key, now);
            }
        }
    }

    /** Settle what is due, and forget what has waited too long. */
    private void sweep() {
        while (!ending.isEmpty() && ending.peek().endAt <= now - SETTLE_NANOS) {
            settle(ending.poll());
        }
        while (!unconfirmed.isEmpty()) {
            final Request r = unconfirmed.peek();
            if (r.known) {
                unconfirmed.poll();
            } else if (r.seenAt <= now - UNMATCHED_NANOS) {
                unconfirmed.poll();
                if (requests.remove(r.key, r)) {
                    unmatched++;
                }
            } else {
                break;
            }
        }
        final Iterator<List<Held>> held = heldById.values().iterator();
        while (held.hasNext()) {
            final List<Held> h = held.next();
            if (h.get(0).at > now - UNMATCHED_NANOS) {
                break;
            }
            held.remove();
            unmatchedFills += h.size();
        }
        final Iterator<Map.Entry<String, Invitation>> old = invitations.entrySet().iterator();
        while (old.hasNext()) {
            final Map.Entry<String, Invitation> invitation = old.next();
            if (invitation.getValue().at > now - REMEMBER_NANOS) {
                break;
            }
            old.remove();
            // For a market that never tells a dealer it lost: its quotes on the invitation are live no longer.
            final List<Live> on = liveOn.get(invitation.getKey());
            if (on != null) {
                for (final Live l : new ArrayList<>(on)) {
                    endQuote(l);
                }
            }
        }
        final Iterator<Long> gone = settled.values().iterator();
        while (gone.hasNext() && gone.next() <= now - REMEMBER_NANOS) {
            gone.remove();
        }
        final Iterator<Early> unclaimed = early.values().iterator();
        while (unclaimed.hasNext() && unclaimed.next().at <= now - UNMATCHED_NANOS) {
            unclaimed.remove();
        }
        final Iterator<Long> asked = statusAsks.values().iterator();
        while (asked.hasNext() && asked.next() <= now - REMEMBER_NANOS) {
            asked.remove();
        }
        final Iterator<ListQuote> onList = listQuotes.values().iterator();
        while (onList.hasNext() && onList.next().at() <= now - REMEMBER_NANOS) {
            onList.remove();
        }
        final Iterator<Long> filled = earlyFills.values().iterator();
        while (filled.hasNext() && filled.next() <= now - UNMATCHED_NANOS) {
            filled.remove();
        }
    }

    private void advance(final long at) {
        if (at > now) {
            now = at;
        }
    }

    private void count(final Count count, final int i, final long by) {
        if (i < 0) {
            return;
        }
        run.countRow(count)[i] += by;
        interval.countRow(count)[i] += by;
    }

    /** Add the dealer's side of a price against value, in bp of the value; nothing if the value is not known. */
    private void edge(final Sum sum, final int i, final Side side, final long priceTicks, final double value) {
        if (i < 0 || !(value > 0.0)) {
            return;
        }
        add(sum, i, (side == Side.BUY ? priceTicks - value : value - priceTicks) / value * BASIS_POINTS);
    }

    private void add(final Sum sum, final int i, final double bps) {
        run.sumRow(sum)[i] += bps;
        run.sumCountRow(sum)[i]++;
        interval.sumRow(sum)[i] += bps;
        interval.sumCountRow(sum)[i]++;
    }

    private static String key(final AgentId agent, final String id) {
        return agent.value() + SEPARATOR + id;
    }

    /** A dealer's invitation: by the market's id and the instrument, since a list's lines share the id. */
    private static String invitationKey(final AgentId dealer, final QuoteReqId request, final String instrument) {
        return key(dealer, request.value()) + SEPARATOR + instrument;
    }

    /** How a request ended, and the counts it adds to: a single request's, and a list's line's. */
    private enum Outcome {
        REFUSED(Count.REFUSED, Count.LIST_LINES_REFUSED),
        TRADED(Count.TRADED, Count.LIST_LINES_TRADED),
        PASSED(Count.PASSED, Count.LIST_LINES_PASSED),
        EXPIRED(Count.EXPIRED, Count.LIST_LINES_EXPIRED),
        FORGOTTEN(Count.FORGOTTEN, Count.LIST_LINES_FORGOTTEN);

        private final Count count;
        private final Count lineCount;

        Outcome(final Count countArg, final Count lineCountArg) {
            this.count = countArg;
            this.lineCount = lineCountArg;
        }
    }

    private enum Count {
        SENT, REFUSED, TRADED, PASSED, EXPIRED, FORGOTTEN, QUOTED, QUOTES_SHOWN, DRAWN_QUOTES, ACCEPTED,
        ACCEPTANCES_REFUSED, INVITATIONS, DEALER_QUOTED, DEALER_DECLINED, REVISIONS, WITHDRAWALS, RFQ_VOLUME,
        REQUESTS_RECOVERED, REQUESTS_LOST, QUOTES_RECOVERED, QUOTES_LOST,
        LIST_LINES_SENT, LIST_LINES_REFUSED, LIST_LINES_QUOTED, LIST_LINES_TRADED, LIST_LINES_PASSED,
        LIST_LINES_EXPIRED, LIST_LINES_FORGOTTEN, LIST_QUOTES_SHOWN, LIST_DRAWN_QUOTES, LIST_ACCEPTED,
        LIST_ACCEPTANCES_REFUSED, DEALER_LIST_LINES,
        TWO_WAY_SENT, TWO_WAY_REFUSED, TWO_WAY_QUOTED, TWO_WAY_TRADED, TWO_WAY_QUOTES_SHOWN, TWO_WAY_DEALER_QUOTED,
        COUNTERS_SENT, COUNTERS_ACCEPTED, COUNTERS_REQUOTED, COUNTERS_DECLINED,
        COVERED_TRADES,
        TIMED_REQUESTS, ENDED_UNQUOTED, ENDED_QUOTES_EXPIRED, TIMED_QUOTES, QUOTES_EXPIRED
    }

    private enum Sum {
        QUOTED_EDGE, TRADED_EDGE, LIST_QUOTED_EDGE, LIST_TRADED_EDGE, TWO_WAY_WIDTH, TWO_WAY_TRADED_EDGE,
        COUNTER_IMPROVEMENT, REQUOTE_IMPROVEMENT, COVER_DISTANCE, WINDOW_SECONDS
    }

    /** One client's request. */
    private static final class Request {

        private final AgentId agent;
        private final String key;
        private final long seenAt;
        private final List<String> keys = new ArrayList<>(4);
        private int instrument;
        private @Nullable Side side;
        /** A single request asked two-way (T-0124): side is null, and its quotes have both prices. */
        private boolean twoWay;
        private boolean known;
        private int shown;
        private int removed;
        private @Nullable Outcome end;
        private long endAt;
        private boolean traded;
        private boolean passed;
        private @Nullable List<Held> held;
        /** Noted at a reconnect, and not yet recovered or lost. */
        private boolean undecided;
        /** Recovered at the latest reconnect. */
        private boolean recovered;
        /** The list it is a line of; null for a single request (T-0119). */
        private @Nullable ClientList list;
        /** Settled. */
        private boolean done;
        /** Each quote shown's bid and offer, by its key, for a counter's improvement (T-0121). */
        private final Map<String, long[]> prices = new HashMap<>(4);
        /** The client's counter's id, once it countered (T-0121). */
        private @Nullable String counter;
        /** The bid and offer of the quote it countered. */
        private long @Nullable [] countered;
        /** The keys of the quotes shown that answer its counter. */
        private final Set<String> requotes = new HashSet<>(2);
        /** Whether its acceptance named a re-quote. */
        private boolean acceptedRequote;
        /** The key of the quote shown it accepted, or countered, once it has (T-0123). */
        private @Nullable String tradedQuote;
        /** The keys of the quotes shown the market said were removed or expired (T-0123). */
        private final Set<String> gone = new HashSet<>(2);
        /** Its cover counted, at its first fill (T-0123). */
        private boolean coverCounted;
        /** Sent with a window (T-0129). */
        private boolean timed;
        /** The keys of the quotes shown the market said expired (T-0129). */
        private final Set<String> expired = new HashSet<>(2);

        Request(final AgentId agentArg, final String keyArg, final long seenAtArg) {
            this.agent = agentArg;
            this.key = keyArg;
            this.seenAt = seenAtArg;
        }
    }

    /** A client's list (T-0119): its lines by instrument, until every one is settled. */
    private static final class ClientList {

        private final String key;
        private final Map<String, Request> lines = new LinkedHashMap<>();
        /** The lines by the quote id their acknowledgement carried. */
        private final Map<String, Request> byAck = new HashMap<>();
        /** Lines not yet settled. */
        private int unsettled;

        ClientList(final String keyArg) {
            this.key = keyArg;
        }

        /** The line in this instrument, if it is on the list and not yet settled. */
        @Nullable Request openLine(final @Nullable String instrument) {
            final Request line = instrument == null ? null : lines.get(instrument);
            return line == null || line.done ? null : line;
        }

        /** The line a report names: by its instrument, or, naming none, by its acknowledgement's quote id. */
        @Nullable Request about(final @Nullable String instrument, final @Nullable QuoteId quote) {
            if (instrument != null) {
                return lines.get(instrument);
            }
            return quote == null ? null : byAck.get(quote.value());
        }
    }

    /** One of the market's lists, as it named it to the dealers, and the dealers with a fill on one of its lines. */
    private static final class MarketList {

        private final Set<AgentId> dealers = new HashSet<>(4);
    }

    /** A dealer's quote on a list's line, with when it was sent. */
    private record ListQuote(MarketList list, long at) { }

    /** An event kept until its request, or its acceptance, is told of, with the value as it came. */
    private record Held(Event event, double value, long at) { }

    /** An RFQ agent's population and party id (T-0122). */
    private record Described(String population, @Nullable String partyId) { }

    /** One dealer's counts over the run (T-0122). */
    private static final class DealerCounts {
        private long invitations;
        private long listLines;
        private long quoted;
        private long declined;
        private long won;
        /** Its covers and traded-aways, the market's 4 and 5 on its live quotes (T-0123). */
        private long covered;
        private long tradedAway;
        /** Its quotes sent, revisions and re-quotes included (T-0123). */
        private long quotes;
        /** The sum of its quotes' sides' distances from value, in bp, and how many (T-0123). */
        private double spreadBps;
        private long spreads;

        double spreadToValueBps() {
            return spreads == 0L ? Double.NaN : spreadBps / spreads;
        }

        boolean active() {
            return quotes > 0L || won > 0L || covered > 0L || tradedAway > 0L;
        }
    }

    /** One client's requests and lines sent, and how many named each dealer, by party id (T-0122). */
    private static final class ClientCounts {
        private final LinkedHashMap<String, long[]> named = new LinkedHashMap<>();
        private long sent;
    }

    /** A report unasked about a dealer's quote the recorder has not yet told of. */
    private record Early(QuoteStatusEvent.Status status, long at) { }

    /** A dealer's quote, live from the recorder's report of it until its end. */
    private static final class Live {

        private final AgentId agent;
        private final String key;
        private final String invitation;
        private final int instrument;
        /** Noted at a reconnect, and not yet recovered or lost. */
        private boolean undecided;

        Live(final AgentId agentArg, final String keyArg, final String invitationArg, final int instrumentArg) {
            this.agent = agentArg;
            this.key = keyArg;
            this.invitation = invitationArg;
            this.instrument = instrumentArg;
        }
    }

    /** One agent's recovery: what it had open at the reconnect, and when the wait for answers ends. */
    private static final class Window {

        private final long endsAt;
        private final List<Request> requests = new ArrayList<>();
        private final List<Live> quotes = new ArrayList<>();

        Window(final long endsAtArg) {
            this.endsAt = endsAtArg;
        }

        /** The run is over: nothing it noted is decided. */
        void forget() {
            for (final Request r : requests) {
                r.undecided = false;
            }
            for (final Live l : quotes) {
                l.undecided = false;
            }
        }
    }

    /** A dealer's invitation, the market's list it is a line of, if any, and whether the dealer has quoted it. */
    private static final class Invitation {

        private final long at;
        private final @Nullable MarketList list;
        private boolean quoted;

        Invitation(final long atArg, final @Nullable MarketList listArg) {
            this.at = atArg;
            this.list = listArg;
        }
    }

    /** Running counts for every instrument over one period; guarded by the lock. */
    private static final class Totals {

        private final EnumMap<Count, long[]> counts = new EnumMap<>(Count.class);
        private final long[][] drew;
        private final EnumMap<Sum, double[]> sums = new EnumMap<>(Sum.class);
        private final EnumMap<Sum, long[]> sumCounts = new EnumMap<>(Sum.class);

        Totals(final int n) {
            for (final Count count : Count.values()) {
                counts.put(count, new long[n]);
            }
            drew = new long[RfqLine.DREW_BUCKETS][n];
            for (final Sum sum : Sum.values()) {
                sums.put(sum, new double[n]);
                sumCounts.put(sum, new long[n]);
            }
        }

        RfqLine line(final String symbol, final int i, final long open) {
            final List<Long> byDrawn = new ArrayList<>(RfqLine.DREW_BUCKETS);
            for (final long[] bucket : drew) {
                byDrawn.add(bucket[i]);
            }
            return new RfqLine(symbol, c(Count.SENT, i), c(Count.REFUSED, i), c(Count.TRADED, i),
                    c(Count.PASSED, i), c(Count.EXPIRED, i), c(Count.FORGOTTEN, i), open, c(Count.QUOTED, i),
                    c(Count.QUOTES_SHOWN, i), byDrawn, c(Count.DRAWN_QUOTES, i), c(Count.ACCEPTED, i),
                    c(Count.ACCEPTANCES_REFUSED, i), c(Count.INVITATIONS, i), c(Count.DEALER_QUOTED, i),
                    c(Count.DEALER_DECLINED, i), c(Count.REVISIONS, i), c(Count.WITHDRAWALS, i),
                    mean(Sum.QUOTED_EDGE, i), mean(Sum.TRADED_EDGE, i), c(Count.RFQ_VOLUME, i),
                    c(Count.REQUESTS_RECOVERED, i), c(Count.REQUESTS_LOST, i), c(Count.QUOTES_RECOVERED, i),
                    c(Count.QUOTES_LOST, i), new RfqLine.Lists(c(Count.LIST_LINES_SENT, i),
                    c(Count.LIST_LINES_REFUSED, i), c(Count.LIST_LINES_QUOTED, i), c(Count.LIST_LINES_TRADED, i),
                    c(Count.LIST_LINES_PASSED, i), c(Count.LIST_LINES_EXPIRED, i), c(Count.LIST_LINES_FORGOTTEN, i),
                    c(Count.LIST_QUOTES_SHOWN, i), c(Count.LIST_DRAWN_QUOTES, i), c(Count.LIST_ACCEPTED, i),
                    c(Count.LIST_ACCEPTANCES_REFUSED, i), mean(Sum.LIST_QUOTED_EDGE, i),
                    mean(Sum.LIST_TRADED_EDGE, i), c(Count.DEALER_LIST_LINES, i)),
                    new RfqLine.TwoWay(c(Count.TWO_WAY_SENT, i), c(Count.TWO_WAY_REFUSED, i),
                            c(Count.TWO_WAY_QUOTED, i), c(Count.TWO_WAY_TRADED, i), c(Count.TWO_WAY_QUOTES_SHOWN, i),
                            c(Count.TWO_WAY_DEALER_QUOTED, i), mean(Sum.TWO_WAY_WIDTH, i),
                            mean(Sum.TWO_WAY_TRADED_EDGE, i)),
                    new RfqLine.Counters(c(Count.COUNTERS_SENT, i), c(Count.COUNTERS_ACCEPTED, i),
                            c(Count.COUNTERS_REQUOTED, i), c(Count.COUNTERS_DECLINED, i),
                            mean(Sum.COUNTER_IMPROVEMENT, i), mean(Sum.REQUOTE_IMPROVEMENT, i)),
                    new RfqLine.Covers(c(Count.COVERED_TRADES, i), mean(Sum.COVER_DISTANCE, i)),
                    new RfqLine.Timers(c(Count.TIMED_REQUESTS, i), mean(Sum.WINDOW_SECONDS, i),
                            c(Count.ENDED_UNQUOTED, i), c(Count.ENDED_QUOTES_EXPIRED, i), c(Count.TIMED_QUOTES, i),
                            c(Count.QUOTES_EXPIRED, i)));
        }

        /** The count's figures, by instrument; every count has them from the start. */
        long[] countRow(final Count count) {
            return Objects.requireNonNull(counts.get(count));
        }

        /** The sum's total, by instrument. */
        double[] sumRow(final Sum sum) {
            return Objects.requireNonNull(sums.get(sum));
        }

        /** How many the sum adds up, by instrument. */
        long[] sumCountRow(final Sum sum) {
            return Objects.requireNonNull(sumCounts.get(sum));
        }

        private long c(final Count count, final int i) {
            return countRow(count)[i];
        }

        private double mean(final Sum sum, final int i) {
            final long n = sumCountRow(sum)[i];
            return n == 0L ? Double.NaN : sumRow(sum)[i] / n;
        }

        void clear() {
            for (final long[] row : counts.values()) {
                Arrays.fill(row, 0L);
            }
            for (final long[] row : drew) {
                Arrays.fill(row, 0L);
            }
            for (final double[] row : sums.values()) {
                Arrays.fill(row, 0.0);
            }
            for (final long[] row : sumCounts.values()) {
                Arrays.fill(row, 0L);
            }
        }
    }
}
