package com.soliscode.simulator.report;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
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
import com.soliscode.simulator.agent.api.QuoteEvent;
import com.soliscode.simulator.agent.api.QuoteId;
import com.soliscode.simulator.agent.api.QuoteReqId;
import com.soliscode.simulator.agent.api.QuoteRequestEvent;
import com.soliscode.simulator.agent.api.QuoteRequestRejectEvent;
import com.soliscode.simulator.agent.api.QuoteStatusEvent;
import com.soliscode.simulator.agent.api.RfqEvent;
import com.soliscode.simulator.agent.api.RfqRequest;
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
    /** How long a dealer's invitation, and a settled request's id, are remembered. */
    static final long REMEMBER_NANOS = 600_000_000_000L;

    private static final double BASIS_POINTS = 10_000.0;
    private static final int MOST_DRAWN = RfqLine.DREW_BUCKETS - 1;
    private static final char SEPARATOR = '\u0000';

    private final Object lock;
    private final String[] symbols;
    private final Map<String, Integer> index = new HashMap<>();
    /** Set before any connector delivers, and read on the poll threads before the lock is taken. */
    private final Map<AgentId, Role> roles = new ConcurrentHashMap<>();
    private volatile @Nullable ToDoubleFunction<String> values;

    /** Every request not yet settled, by client and the client's id for it. */
    private final Map<String, Request> requests = new HashMap<>();
    private final Map<String, Request> byQuote = new HashMap<>();
    private final Map<String, Request> byAcceptance = new HashMap<>();
    /** Each client's open request in each instrument, by client and instrument. */
    private final Map<String, Request> openIn = new HashMap<>();
    private final ArrayDeque<Request> ending = new ArrayDeque<>();
    private final ArrayDeque<Request> unconfirmed = new ArrayDeque<>();
    /** Reports and rejects to a client naming an id no call has been told of yet, by client and id. */
    private final LinkedHashMap<String, List<Held>> heldById = new LinkedHashMap<>();
    private final LinkedHashMap<String, Invitation> invitations = new LinkedHashMap<>();
    private final LinkedHashMap<String, Long> settled = new LinkedHashMap<>();
    private final Totals run;
    private final Totals interval;
    private long now = Long.MIN_VALUE;
    private long unmatched;
    private long unmatchedFills;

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
     * about RFQ.
     */
    static boolean concerns(final Event event) {
        return event instanceof RfqEvent || event instanceof BusinessRejectEvent
                || event instanceof ExecutionReportEvent;
    }

    /** An event on its way to an agent. */
    void inbound(final AgentId target, final Event event) {
        final Role role = roles.get(target);
        if (role == null || (role == Role.DEALER && !(event instanceof QuoteRequestEvent))) {
            return;
        }
        // Read before the lock: the engine delivers through the market tape while holding its own.
        final double value = role == Role.CLIENT ? value(event) : Double.NaN;
        synchronized (lock) {
            advance(event.deliveredAt());
            if (role == Role.DEALER) {
                if (event instanceof QuoteRequestEvent invitation) {
                    invited(target, invitation);
                }
            } else {
                client(target, event, value);
            }
            sweep();
        }
    }

    private void client(final AgentId target, final Event event, final double value) {
        switch (event) {
            case QuoteEvent q -> {
                final Request r = open(target, q.request().value(), q.instrument(), q.deliveredAt());
                if (r != null && !hold(r, event, value)) {
                    shown(r, q, value);
                }
            }
            case QuoteStatusEvent s -> status(target, s, value);
            case QuoteRequestRejectEvent rejected -> {
                final Request r = open(target, rejected.request().value(), rejected.instrument(),
                        rejected.deliveredAt());
                if (r != null && !hold(r, event, value)) {
                    end(r, Outcome.REFUSED, rejected.deliveredAt());
                }
            }
            case BusinessRejectEvent b -> businessReject(target, b, value);
            case ExecutionReportEvent e -> {
                final Request r = byAcceptance.get(key(target, e.clOrdId().value()));
                if (r == null) {
                    holdById(target, e.clOrdId().value(), e, value);
                } else {
                    acceptance(r, e, value);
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
                return;
            }
        }
        final QuoteReqId request = s.request();
        if (request == null) {
            return;
        }
        final Request r = open(target, request.value(), s.instrument(), s.deliveredAt());
        if (r == null || hold(r, s, value)) {
            return;
        }
        switch (s.status()) {
            case CANCELED_ALL, REMOVED_FROM_MARKET, EXPIRED -> end(r, Outcome.EXPIRED, s.deliveredAt());
            default -> {
                // An acknowledgement, or a status the requester agent does not act on.
            }
        }
    }

    private void businessReject(final AgentId target, final BusinessRejectEvent b, final double value) {
        final String ref = b.refId();
        if (ref == null) {
            return;
        }
        final Request r = requests.get(key(target, ref));
        if (r != null && r.known) {
            end(r, Outcome.REFUSED, b.deliveredAt());
            return;
        }
        final Request accepted = byAcceptance.get(key(target, ref));
        if (accepted != null) {
            count(Count.ACCEPTANCES_REFUSED, accepted.instrument, 1L);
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
        if (e.execType() == ExecType.REJECTED) {
            count(Count.ACCEPTANCES_REFUSED, r.instrument, 1L);
            return;
        }
        final boolean fill = e.execType() == ExecType.TRADE || e.execType() == ExecType.FILL
                || e.execType() == ExecType.PARTIAL_FILL;
        if (!fill || e.lastQty() <= 0L) {
            return;
        }
        count(Count.RFQ_VOLUME, r.instrument, e.lastQty());
        final Side side = r.side;
        if (side != null) {
            edge(Sum.TRADED_EDGE, r.instrument, side, e.lastPriceTicks(), value);
        }
        end(r, Outcome.TRADED, e.deliveredAt());
    }

    private void shown(final Request r, final QuoteEvent q, final double value) {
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
        count(Count.QUOTES_SHOWN, r.instrument, 1L);
        edge(Sum.QUOTED_EDGE, r.instrument, side, price, value);
    }

    private void invited(final AgentId dealer, final QuoteRequestEvent invitation) {
        final String key = key(dealer, invitation.request().value());
        final Integer at = index.get(invitation.instrument());
        if (at == null || invitations.containsKey(key)) {
            return;
        }
        invitations.put(key, new Invitation(invitation.deliveredAt()));
        count(Count.INVITATIONS, at, 1L);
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
            count(Count.SENT, instrument, 1L);
            final Request before = openIn.put(key(client, Integer.toString(instrument)), r);
            if (before != null && before != r && before.end == null) {
                end(before, Outcome.FORGOTTEN, at);
            }
            final List<Held> held = r.held;
            r.held = null;
            if (held != null) {
                for (final Held h : held) {
                    client(client, h.event, h.value);
                }
            }
            replayHeld(client, id.value());
            sweep();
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
            count(Count.ACCEPTED, r.instrument, 1L);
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

    /** A dealer quoted, or revised its quote. */
    void quoted(final AgentId dealer, final DealerQuote quote, final long at) {
        synchronized (lock) {
            final Integer i = index.get(quote.instrument());
            if (roles.get(dealer) != Role.DEALER || i == null) {
                return;
            }
            advance(at);
            final String key = key(dealer, quote.request().value());
            Invitation invitation = invitations.get(key);
            if (invitation == null) {
                invitation = new Invitation(at);
                invitations.put(key, invitation);
            }
            if (invitation.quoted) {
                count(Count.REVISIONS, i, 1L);
            } else {
                invitation.quoted = true;
                count(Count.DEALER_QUOTED, i, 1L);
            }
        }
    }

    /** A dealer withdrew a quote, or declined an invitation. */
    void dealt(final AgentId dealer, final String instrument, final boolean declined, final long at) {
        synchronized (lock) {
            final Integer i = index.get(instrument);
            if (roles.get(dealer) != Role.DEALER || i == null) {
                return;
            }
            advance(at);
            count(declined ? Count.DEALER_DECLINED : Count.WITHDRAWALS, i, 1L);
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
            sweep();
            final long[] open = new long[symbols.length];
            for (final Request r : requests.values()) {
                if (r.known) {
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
            }
            return List.of(whole, lately);
        }
    }

    // ---- internals ------------------------------------------------------------

    private double value(final Event event) {
        final ToDoubleFunction<String> source = values;
        final String instrument = event instanceof QuoteEvent q ? q.instrument()
                : event instanceof ExecutionReportEvent e ? e.instrument() : null;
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
        final Outcome end = r.traded ? Outcome.TRADED : r.passed ? Outcome.PASSED : Objects.requireNonNull(r.end);
        final int i = r.instrument;
        count(end.count, i, 1L);
        if (end != Outcome.REFUSED) {
            final int drawn = Math.max(0, r.shown - r.removed);
            count(Count.DRAWN_QUOTES, i, drawn);
            run.drew[Math.min(drawn, MOST_DRAWN)][i]++;
            interval.drew[Math.min(drawn, MOST_DRAWN)][i]++;
            if (r.shown > 0) {
                count(Count.QUOTED, i, 1L);
            }
        }
        for (final String key : r.keys) {
            byQuote.remove(key, r);
            byAcceptance.remove(key, r);
        }
        openIn.remove(key(r.agent, Integer.toString(i)), r);
        settled.put(r.key, now);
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
        final Iterator<Invitation> old = invitations.values().iterator();
        while (old.hasNext() && old.next().at <= now - REMEMBER_NANOS) {
            old.remove();
        }
        final Iterator<Long> gone = settled.values().iterator();
        while (gone.hasNext() && gone.next() <= now - REMEMBER_NANOS) {
            gone.remove();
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
        run.counts[count.ordinal()][i] += by;
        interval.counts[count.ordinal()][i] += by;
    }

    /** Add the dealer's side of a price against value, in bp of the value; nothing if the value is not known. */
    private void edge(final Sum sum, final int i, final Side side, final long priceTicks, final double value) {
        if (i < 0 || !(value > 0.0)) {
            return;
        }
        final double bps = (side == Side.BUY ? priceTicks - value : value - priceTicks) / value * BASIS_POINTS;
        run.sums[sum.ordinal()][i] += bps;
        run.sumCounts[sum.ordinal()][i]++;
        interval.sums[sum.ordinal()][i] += bps;
        interval.sumCounts[sum.ordinal()][i]++;
    }

    private static String key(final AgentId agent, final String id) {
        return agent.value() + SEPARATOR + id;
    }

    /** How a request ended, and the count it adds to. */
    private enum Outcome {
        REFUSED(Count.REFUSED),
        TRADED(Count.TRADED),
        PASSED(Count.PASSED),
        EXPIRED(Count.EXPIRED),
        FORGOTTEN(Count.FORGOTTEN);

        private final Count count;

        Outcome(final Count countArg) {
            this.count = countArg;
        }
    }

    private enum Count {
        SENT, REFUSED, TRADED, PASSED, EXPIRED, FORGOTTEN, QUOTED, QUOTES_SHOWN, DRAWN_QUOTES, ACCEPTED,
        ACCEPTANCES_REFUSED, INVITATIONS, DEALER_QUOTED, DEALER_DECLINED, REVISIONS, WITHDRAWALS, RFQ_VOLUME
    }

    private enum Sum {
        QUOTED_EDGE, TRADED_EDGE
    }

    /** One client's request. */
    private static final class Request {

        private final AgentId agent;
        private final String key;
        private final long seenAt;
        private final List<String> keys = new ArrayList<>(4);
        private int instrument;
        private @Nullable Side side;
        private boolean known;
        private int shown;
        private int removed;
        private @Nullable Outcome end;
        private long endAt;
        private boolean traded;
        private boolean passed;
        private @Nullable List<Held> held;

        Request(final AgentId agentArg, final String keyArg, final long seenAtArg) {
            this.agent = agentArg;
            this.key = keyArg;
            this.seenAt = seenAtArg;
        }
    }

    /** An event kept until its request, or its acceptance, is told of, with the value as it came. */
    private record Held(Event event, double value, long at) { }

    /** A dealer's invitation, and whether it has quoted it. */
    private static final class Invitation {

        private final long at;
        private boolean quoted;

        Invitation(final long atArg) {
            this.at = atArg;
        }
    }

    /** Running counts for every instrument over one period; guarded by the lock. */
    private static final class Totals {

        private final long[][] counts;
        private final long[][] drew;
        private final double[][] sums;
        private final long[][] sumCounts;

        Totals(final int n) {
            counts = new long[Count.values().length][n];
            drew = new long[RfqLine.DREW_BUCKETS][n];
            sums = new double[Sum.values().length][n];
            sumCounts = new long[Sum.values().length][n];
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
                    mean(Sum.QUOTED_EDGE, i), mean(Sum.TRADED_EDGE, i), c(Count.RFQ_VOLUME, i));
        }

        private long c(final Count count, final int i) {
            return counts[count.ordinal()][i];
        }

        private double mean(final Sum sum, final int i) {
            final long n = sumCounts[sum.ordinal()][i];
            return n == 0L ? Double.NaN : sums[sum.ordinal()][i] / n;
        }

        void clear() {
            for (final long[] row : counts) {
                Arrays.fill(row, 0L);
            }
            for (final long[] row : drew) {
                Arrays.fill(row, 0L);
            }
            for (final double[] row : sums) {
                Arrays.fill(row, 0.0);
            }
            for (final long[] row : sumCounts) {
                Arrays.fill(row, 0L);
            }
        }
    }
}
