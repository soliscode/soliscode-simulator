package com.soliscode.simulator.agents.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Random;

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
import com.soliscode.simulator.agent.api.Side;
import com.soliscode.simulator.agent.api.StartContext;
import com.soliscode.simulator.agent.api.StopContext;
import com.soliscode.simulator.agent.api.WakeupContext;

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
 * private observations of the fundamental value ({@link ValueEstimates}).
 * It reads no market data and acts on no trading phase.
 *
 * <p>After its order-entry session comes back it asks the market where
 * its open requests stand, takes up those the market reports open, and
 * ends the rest ({@link RfqRecovery}, T-0131, F-005 R-18).
 */
public class RfqRequesterAgent extends TradingAgent {

    static final String ARRIVAL_TAG = "rfq-arrival";
    static final String CHOOSE_TAG = "rfq-choose";

    private static final Logger LOG = LoggerFactory.getLogger(RfqRequesterAgent.class);
    private static final double NANOS_PER_SECOND = 1_000_000_000.0;
    private static final long NONE = Long.MIN_VALUE;
    private static final int MISSING = -1;

    private final Random rng;
    private final Timing timing;
    private final Parameters[] parameters;
    private final ValueEstimates values;

    // One request per instrument, at most.
    private final @Nullable QuoteReqId[] request;
    private final Side[] side;
    private final long[] size;
    private final long[] sentAt;
    private final long[] chooseAt;
    private final @Nullable ClOrdId[] acceptance;
    private final @Nullable QuoteId[] accepted;
    private final List<List<Shown>> shown;
    private final Object2IntHashMap<String> byRequest = new Object2IntHashMap<>(MISSING);
    private final Object2IntHashMap<String> byQuote = new Object2IntHashMap<>(MISSING);
    private final Object2IntHashMap<String> byAcceptance = new Object2IntHashMap<>(MISSING);

    private long requestsSent;
    private long requestsRefused;
    private long requestsQuoted;
    private long quotesShown;
    private long acceptancesSent;
    private long traded;
    private long acceptancesRefused;
    private long passed;
    private long endedByMarket;
    private long forgotten;
    private long invitationsDeclined;
    private long statusRequests;
    private long statusRefused;
    private long requestsRecovered;
    private long requestsLost;

    /** The recovery after a reconnect of order entry, while one runs. */
    private @Nullable RfqRecovery recovery;

    /**
     * A requester in several instruments, each with its own settings.
     *
     * @param parametersByInstrument settings for each instrument, by symbol; exactly the instruments in
     *                               {@code instrumentsArg}
     */
    public RfqRequesterAgent(final AgentId idArg,
                             final MarketConnector connectorArg,
                             final List<String> instrumentsArg,
                             final Random rngArg,
                             final Timing timingArg,
                             final Map<String, Parameters> parametersByInstrument) {
        super(idArg, connectorArg, instrumentsArg);
        this.rng = Objects.requireNonNull(rngArg, "rng");
        this.timing = Objects.requireNonNull(timingArg, "timing");
        this.parameters = perInstrument("RfqRequesterAgent", instrumentsArg, parametersByInstrument)
                .toArray(Parameters[]::new);
        final int n = parameters.length;
        final ValueModel[] models = new ValueModel[n];
        for (int i = 0; i < n; i++) {
            models[i] = parameters[i].value();
        }
        this.values = new ValueEstimates(models);
        this.request = new QuoteReqId[n];
        this.side = new Side[n];
        this.size = new long[n];
        this.sentAt = new long[n];
        this.chooseAt = new long[n];
        this.acceptance = new ClOrdId[n];
        this.accepted = new QuoteId[n];
        this.shown = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            shown.add(new ArrayList<>());
            chooseAt[i] = NONE;
        }
    }

    // ---- counts -------------------------------------------------------------

    /** Requests sent. */
    public final long requestsSent() {
        return requestsSent;
    }

    /** Requests the market refused ({@code QuoteRequestReject}). */
    public final long requestsRefused() {
        return requestsRefused;
    }

    /** Requests shown at least one quote. */
    public final long requestsQuoted() {
        return requestsQuoted;
    }

    /** Quotes shown, over every request. */
    public final long quotesShown() {
        return quotesShown;
    }

    /** Acceptances sent. */
    public final long acceptancesSent() {
        return acceptancesSent;
    }

    /** Requests that traded. */
    public final long traded() {
        return traded;
    }

    /** Acceptances the market refused. */
    public final long acceptancesRefused() {
        return acceptancesRefused;
    }

    /** Requests it passed on. */
    public final long passed() {
        return passed;
    }

    /** Requests the market ended without a trade: expired, every dealer passed, ended by the market. */
    public final long endedByMarket() {
        return endedByMarket;
    }

    /** Requests forgotten after its timeout. */
    public final long forgotten() {
        return forgotten;
    }

    /** Invitations to quote it declined: a requester does not quote. */
    public final long invitationsDeclined() {
        return invitationsDeclined;
    }

    /** Status requests sent after a reconnect of order entry (T-0131, F-005 R-18). */
    public final long statusRequests() {
        return statusRequests;
    }

    /** Status requests refused: by the market (5, a business reject), or not sent by the connector. */
    public final long statusRefused() {
        return statusRefused;
    }

    /** Requests the market reported open after a reconnect, and that it took up. */
    public final long requestsRecovered() {
        return requestsRecovered;
    }

    /** Requests ended after a reconnect because the market did not report them open, or would not say. */
    public final long requestsLost() {
        return requestsLost;
    }

    /** Whether a request of its own is open in the instrument. */
    public final boolean hasOpenRequest(final int instrument) {
        return request[instrument] != null;
    }

    /** Its estimate of the instrument's value, in ticks. */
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
                final int i = byRequest.getValue(r.request().value());
                if (i != MISSING) {
                    requestsRefused++;
                    LOG.debug("Agent {}: request {} refused ({}): {}", id(), r.request(), r.reason(), r.text());
                    end(i);
                }
            }
            case QuoteRequestEvent invitation -> {
                // A session the market lets quote as well as request is invited too; a requester does not quote.
                invitationsDeclined++;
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
        if (i == MISSING) {
            // A venue that executes the best quote itself fills under the request's id.
            i = byRequest.getValue(clOrdId.value());
        }
        if (i != MISSING) {
            traded++;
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
            return;
        }
        acceptancesRefused++;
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
            statusRefused++;
            LOG.debug("Agent {}: status request {} refused by the market ({}): {}", id(), ref, e.reason(),
                    e.text());
            refusedAsk(r, r.instrumentAskedUnder(ref));
            return;
        }
        int i = byRequest.getValue(ref);
        if (i == MISSING) {
            i = byAcceptance.getValue(ref);
        }
        if (i != MISSING) {
            LOG.debug("Agent {}: {} refused by the market ({}): {}", id(), ref, e.reason(), e.text());
            end(i);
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
                r.hold(id.value(), i);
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
                statusRefused++;
                refusedAsk(r, instrument);
            } else {
                statusRequests++;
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
            // An acceptance in flight is left to its answer, which the run waits for.
            if (request[i] != null && acceptance[i] == null) {
                final QuoteId quote = quoteToPass(i);
                if (quote != null && passQuote(quote, i)) {
                    passed++;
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
        final int n = instrumentCount();
        int free = 0;
        for (int i = 0; i < n; i++) {
            if (request[i] == null && values.observations(i) > 0L) {
                free++;
            }
        }
        if (free == 0) {
            return;
        }
        int pick = rng.nextInt(free);
        int instrument = -1;
        for (int i = 0; i < n; i++) {
            if (request[i] == null && values.observations(i) > 0L && pick-- == 0) {
                instrument = i;
                break;
            }
        }
        final Parameters p = parameters[instrument];
        Side want = rng.nextBoolean() ? Side.BUY : Side.SELL;
        if (!within(instrument, want, p.orderSize())) {
            want = want == Side.BUY ? Side.SELL : Side.BUY;
            if (!within(instrument, want, p.orderSize())) {
                return;
            }
        }
        final QuoteReqId id = requestQuote(instrument, want, p.orderSize());
        if (id == null) {
            return;
        }
        requestsSent++;
        request[instrument] = id;
        side[instrument] = want;
        size[instrument] = p.orderSize();
        sentAt[instrument] = now;
        chooseAt[instrument] = now + timing.quoteWaitNanos();
        byRequest.put(id.value(), instrument);
        kernel().scheduleWakeup(timing.quoteWaitNanos(), CHOOSE_TAG);
    }

    private boolean within(final int instrument, final Side s, final long quantity) {
        final long after = position(instrument) + (s == Side.BUY ? quantity : -quantity);
        return Math.abs(after) <= parameters[instrument].maxPosition();
    }

    private void onQuote(final QuoteEvent q) {
        final int i = byRequest.getValue(q.request().value());
        if (i == MISSING || !q.tradeable()) {
            return;
        }
        final long price = q.priceFor(side[i]);
        if (price == RfqEvent.NO_PRICE) {
            return;
        }
        final List<Shown> quotes = shown.get(i);
        if (quotes.isEmpty()) {
            requestsQuoted++;
        }
        quotes.add(new Shown(q.quote(), price));
        quotesShown++;
        byQuote.put(q.quote().value(), i);
        if (chooseAt[i] == NONE && acceptance[i] == null) {
            // Its wait had passed with nothing to choose from: gather what comes with this one, then choose.
            chooseAt[i] = kernel().currentTime() + timing.quoteGatherNanos();
            kernel().scheduleWakeup(timing.quoteGatherNanos(), CHOOSE_TAG);
        }
    }

    private void onQuoteStatus(final QuoteStatusEvent s) {
        final QuoteId quote = s.quote();
        final int byItsQuote = quote == null ? MISSING : byQuote.getValue(quote.value());
        if (byItsQuote != MISSING) {
            // About a quote it was shown: one revised, withdrawn or expired is no longer live.
            if (s.status() == QuoteStatusEvent.Status.REMOVED_FROM_MARKET
                    || s.status() == QuoteStatusEvent.Status.EXPIRED) {
                markNotLive(byItsQuote, quote);
            }
            return;
        }
        final QuoteReqId req = s.request();
        final int i = req == null ? MISSING : byRequest.getValue(req.value());
        if (i == MISSING) {
            return;
        }
        switch (s.status()) {
            case CANCELED_ALL, REMOVED_FROM_MARKET, EXPIRED -> {
                endedByMarket++;
                end(i);
            }
            default -> {
                // 0 acknowledges the request; anything else changes nothing here.
            }
        }
    }

    private void chooseDue(final long now) {
        for (int i = 0; i < instrumentCount(); i++) {
            if (request[i] != null && acceptance[i] == null && chooseAt[i] != NONE && chooseAt[i] <= now) {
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
        final List<Shown> quotes = shown.get(i);
        if (quotes.isEmpty()) {
            chooseAt[i] = NONE;
            return;
        }
        final Shown best = best(i);
        final double estimate = values.estimate(i);
        final double cost = parameters[i].maxCostTicks();
        if (best != null && (side[i] == Side.BUY ? best.price <= estimate + cost : best.price >= estimate - cost)) {
            final ClOrdId id = acceptQuote(best.quote, i, side[i], size[i]);
            if (id == null) {
                // Not sent: chosen for again at the next arrival.
                return;
            }
            acceptancesSent++;
            acceptance[i] = id;
            accepted[i] = best.quote;
            byAcceptance.put(id.value(), i);
            chooseAt[i] = NONE;
            return;
        }
        final QuoteId quote = best != null ? best.quote : quotes.get(quotes.size() - 1).quote;
        if (passQuote(quote, i)) {
            passed++;
            end(i);
        }
    }

    /** The best live quote for the request's side, the earliest of equals; null if none is live. */
    private @Nullable Shown best(final int i) {
        Shown best = null;
        for (final Shown s : shown.get(i)) {
            if (s.live && (best == null || (side[i] == Side.BUY ? s.price < best.price : s.price > best.price))) {
                best = s;
            }
        }
        return best;
    }

    private @Nullable QuoteId quoteToPass(final int i) {
        final Shown best = best(i);
        if (best != null) {
            return best.quote;
        }
        final List<Shown> quotes = shown.get(i);
        return quotes.isEmpty() ? null : quotes.get(quotes.size() - 1).quote;
    }

    private void markNotLive(final int i, final QuoteId quote) {
        for (final Shown s : shown.get(i)) {
            if (s.quote.equals(quote)) {
                s.live = false;
            }
        }
    }

    private void forgetStale(final long now) {
        for (int i = 0; i < instrumentCount(); i++) {
            if (request[i] != null && !isHeld(i) && now - sentAt[i] > timing.requestTimeoutNanos()) {
                forgotten++;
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
        final QuoteReqId id = request[i];
        return r != null && id != null && r.isHeld(id.value());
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
            statusRefused++;
            LOG.debug("Agent {}: status request {} refused: {}", id(), asked, s.text());
            refusedAsk(r, askedIn);
            return;
        }
        final QuoteId quote = s.quote();
        final int byItsQuote = quote == null ? MISSING : byQuote.getValue(quote.value());
        final int i;
        final boolean aboutQuote;
        final boolean notShown;
        if (byItsQuote != MISSING) {
            i = byItsQuote;
            aboutQuote = true;
            notShown = false;
        } else {
            final QuoteReqId req = s.request();
            i = req == null ? MISSING : byRequest.getValue(req.value());
            if (i == MISSING) {
                if (s.status() == QuoteStatusEvent.Status.QUOTE_NOT_FOUND) {
                    // Nothing of its is open in the instrument.
                    for (final String key : r.unsettledIn(askedIn)) {
                        notReported(byRequest.getValue(key));
                    }
                }
                return;
            }
            aboutQuote = quote != null && priceOn(s, side[i]) != RfqEvent.NO_PRICE;
            notShown = aboutQuote;
        }
        final QuoteReqId held = request[i];
        if (held == null || !r.holds(held.value())) {
            // About a request made since the reconnect: not an item.
            return;
        }
        final String key = held.value();
        if (r.isHeld(key)) {
            if (s.status() == QuoteStatusEvent.Status.QUOTE_NOT_FOUND && !aboutQuote) {
                notReported(i);
                return;
            }
            if (s.status() != QuoteStatusEvent.Status.ACCEPTED) {
                // A 4, 6 or 7 does not end it yet: a later 0 may still take it up.
                return;
            }
            r.settle(key);
            requestsRecovered++;
            LOG.debug("Agent {}: request {} reported open after the reconnect; taken up", id(), held);
            // From take-up its live quotes are exactly those answered 0.
            for (final Shown x : shown.get(i)) {
                x.live = false;
            }
        }
        if (aboutQuote && quote != null) {
            if (s.status() != QuoteStatusEvent.Status.ACCEPTED) {
                markNotLive(i, quote);
            } else if (notShown) {
                if (s.tradeable()) {
                    // What the market shows again, not a new quote: not counted as shown.
                    shown.get(i).add(new Shown(quote, priceOn(s, side[i])));
                    byQuote.put(quote.value(), i);
                }
            } else {
                markLive(i, quote);
            }
        } else {
            switch (s.status()) {
                case CANCELED_ALL, REMOVED_FROM_MARKET, EXPIRED -> {
                    // Taken up, then ended by the market: as the same report unasked, and no loss.
                    endedByMarket++;
                    end(i);
                    return;
                }
                default -> {
                    // 0 confirms the request; anything else changes nothing.
                }
            }
        }
        chooseIfDue(i);
    }

    /** Once a request is taken up: choose at once if its time has passed and a quote is live, else at its time. */
    private void chooseIfDue(final int i) {
        if (request[i] == null || acceptance[i] != null || isHeld(i)) {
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
            chooseAt[i] = now + timing.quoteGatherNanos();
            kernel().scheduleWakeup(timing.quoteGatherNanos(), CHOOSE_TAG);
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
            notReported(byRequest.getValue(key));
        }
        recovery = null;
    }

    /** Not reported open: ended, counted lost and ended by the market; its acceptance is no longer owed. */
    private void notReported(final int i) {
        if (i == MISSING || request[i] == null) {
            return;
        }
        requestsLost++;
        endedByMarket++;
        LOG.debug("Agent {}: request {} not reported open after the reconnect; ending it", id(), request[i]);
        end(i);
    }

    /** The market will not say: as before T-0131, pass on a quote it holds, and end the request, lost. */
    private void refusedAsk(final RfqRecovery r, final int instrument) {
        for (final String key : r.unsettledIn(instrument)) {
            final int i = byRequest.getValue(key);
            if (i == MISSING) {
                continue;
            }
            r.forget(key);
            final QuoteId quote = quoteToPass(i);
            if (quote != null && passQuote(quote, i)) {
                passed++;
            }
            requestsLost++;
            end(i);
        }
    }

    private void markLive(final int i, final QuoteId quote) {
        for (final Shown s : shown.get(i)) {
            if (s.quote.equals(quote)) {
                s.live = true;
            }
        }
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
        final QuoteReqId id = request[i];
        if (id != null) {
            byRequest.removeKey(id.value());
        }
        for (final Shown s : shown.get(i)) {
            byQuote.removeKey(s.quote.value());
        }
        shown.get(i).clear();
        clearAcceptance(i);
        request[i] = null;
        chooseAt[i] = NONE;
        final RfqRecovery r = recovery;
        if (r != null && id != null) {
            r.forget(id.value());
        }
    }

    /** A quote shown for a request. */
    private static final class Shown {
        private final QuoteId quote;
        private final long price;
        private boolean live = true;

        private Shown(final QuoteId quoteArg, final long priceArg) {
            this.quote = quoteArg;
            this.price = priceArg;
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
     */
    public record Parameters(ValueModel value, long orderSize, long maxPosition, double maxCostTicks) {

        public Parameters {
            Objects.requireNonNull(value, "value");
            if (orderSize <= 0L || maxPosition < orderSize) {
                throw new IllegalArgumentException("orderSize must be positive and no larger than maxPosition");
            }
            if (!(maxCostTicks >= 0.0) || Double.isInfinite(maxCostTicks)) {
                throw new IllegalArgumentException("maxCostTicks must be zero or positive, was: " + maxCostTicks);
            }
        }
    }
}
