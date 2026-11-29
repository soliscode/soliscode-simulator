/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agents.core;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.BusinessRejectEvent;
import com.soliscode.simulator.agent.api.ClOrdId;
import com.soliscode.simulator.agent.api.DealerQuote;
import com.soliscode.simulator.agent.api.MarketConnector;
import com.soliscode.simulator.agent.api.PrivateSignal;
import com.soliscode.simulator.agent.api.QuoteId;
import com.soliscode.simulator.agent.api.QuoteReqId;
import com.soliscode.simulator.agent.api.QuoteRequestEvent;
import com.soliscode.simulator.agent.api.QuoteResponseEvent;
import com.soliscode.simulator.agent.api.QuoteStatusEvent;
import com.soliscode.simulator.agent.api.QuoteStatusReqId;
import com.soliscode.simulator.agent.api.RfqEvent;
import com.soliscode.simulator.agent.api.Side;
import com.soliscode.simulator.agent.api.StartContext;
import com.soliscode.simulator.agent.api.StopContext;
import com.soliscode.simulator.agent.api.WakeupContext;

/**
 * A dealer answering clients' requests for quotes from its own book, as a
 * primary dealer does on a dealer-to-client venue (T-0087, F-005 R-17).
 *
 * <p>For an invitation in an instrument it trades it quotes the
 * requester's side after an exponential delay, at its estimate of the
 * value plus or less a half spread that widens with size, shifted
 * against its inventory, unless it passes: at random, or because the
 * trade would take it past its inventory limit. While its quote is live
 * it revises it when the value moves the price far enough, and withdraws
 * it when a trade since has made it too large. A win widens its spread,
 * a loss narrows it, at its learning rate: being the cover by its cover
 * weight of the rate, and a loss told the price traded towards the
 * spread that would have won (T-0123, F-005 R-23). It does not hedge, reads no
 * market data and acts on no trading phase.
 *
 * <p>After its order-entry session comes back it asks the market where
 * the requests it was answering stand, keeps the quotes reported live,
 * answers again an invitation still open whose quote is gone, and ends
 * the rest ({@code RfqRecovery}, T-0131, F-005 R-18).
 */
public class RfqDealerAgent extends TradingAgent {

    static final String QUOTE_TAG_PREFIX = "rfq-quote:";
    /** A response's {@code closeAt} where the invitation gave no window. */
    static final long NO_CLOSE = Long.MIN_VALUE;
    /** The wakeup at which a counter on a response is answered (T-0121). */
    static final String COUNTER_TAG_PREFIX = "rfq-counter:";
    static final String SWEEP_TAG = "rfq-sweep";
    /** Simulated time between sweeps for invitations the market has not ended. */
    static final long SWEEP_INTERVAL_NANOS = 10_000_000_000L;

    private static final Logger LOG = LoggerFactory.getLogger(RfqDealerAgent.class);
    private static final double NANOS_PER_SECOND = 1_000_000_000.0;
    private static final char KEY_SEPARATOR = '\u0000';

    private final Random rng;
    private final Settings settings;
    private final Parameters[] parameters;
    private final ValueEstimates values;
    /** Its spread multiplier in each instrument: may be read from any thread (T-0155). */
    private final PublishedDoubles spreadMultiplier;
    /** Every response, by its key: the request's id and the line's instrument (T-0119). */
    private final Map<String, Response> byRequest = new HashMap<>();
    /** How many responses it holds, for {@link #openResponses()}: read from any thread (T-0155). */
    private final AtomicInteger heldResponses = new AtomicInteger();
    /** A list's open responses, by the list's id (T-0119). */
    private final Map<String, List<Response>> byList = new HashMap<>();
    private final Map<String, Response> byQuote = new HashMap<>();

    private final AtomicLong invited = new AtomicLong();
    private final AtomicLong quoted = new AtomicLong();
    private final AtomicLong passed = new AtomicLong();
    private final AtomicLong declined = new AtomicLong();
    private final AtomicLong revised = new AtomicLong();
    private final AtomicLong withdrawn = new AtomicLong();
    private final AtomicLong won = new AtomicLong();
    private final AtomicLong lost = new AtomicLong();
    private final AtomicLong endedWithoutOutcome = new AtomicLong();
    private final AtomicLong quotesRefused = new AtomicLong();
    private final AtomicLong forgotten = new AtomicLong();
    private final AtomicLong statusRequests = new AtomicLong();
    private final AtomicLong statusRefused = new AtomicLong();
    private final AtomicLong invitationsRecovered = new AtomicLong();
    private final AtomicLong invitationsLost = new AtomicLong();
    private final AtomicLong quotesRecovered = new AtomicLong();
    private final AtomicLong quotesLost = new AtomicLong();
    private final AtomicLong listLinesInvited = new AtomicLong();
    private final AtomicLong listLinesQuoted = new AtomicLong();
    private final AtomicLong listLinesPassed = new AtomicLong();
    private final AtomicLong quotesExpired = new AtomicLong();
    private final AtomicLong windowsMissed = new AtomicLong();
    private final AtomicLong listLinesWon = new AtomicLong();
    private final AtomicLong twoWayInvited = new AtomicLong();
    private final AtomicLong twoWayQuoted = new AtomicLong();
    private final AtomicLong countersReceived = new AtomicLong();
    private final AtomicLong countersAccepted = new AtomicLong();
    private final AtomicLong countersRequoted = new AtomicLong();
    private final AtomicLong countersDeclined = new AtomicLong();
    private final AtomicLong countersExpired = new AtomicLong();
    private final AtomicLong counterAnswersRefused = new AtomicLong();
    private final AtomicLong covered = new AtomicLong();
    private final AtomicLong tradedAway = new AtomicLong();
    private final AtomicLong pricedLosses = new AtomicLong();

    /** The recovery after a reconnect of order entry, while one runs. */
    private @Nullable RfqRecovery recovery;

    /**
     * A dealer in several instruments, each with its own settings.
     *
     * @param idArg                  the agent's identity
     * @param connectorArg           the agent's connection to the market
     * @param instrumentsArg         the instruments it deals in, by index
     * @param rngArg                 its source of randomness
     * @param settingsArg            its settings, the same for all its instruments
     * @param parametersByInstrument settings for each instrument, by symbol; exactly the instruments in
     *                               {@code instrumentsArg}
     */
    public RfqDealerAgent(final AgentId idArg,
                          final MarketConnector connectorArg,
                          final List<String> instrumentsArg,
                          final Random rngArg,
                          final Settings settingsArg,
                          final Map<String, Parameters> parametersByInstrument) {
        super(idArg, connectorArg, instrumentsArg);
        this.rng = Objects.requireNonNull(rngArg, "rng");
        this.settings = Objects.requireNonNull(settingsArg, "settings");
        this.parameters = perInstrument("RfqDealerAgent", instrumentsArg, parametersByInstrument)
                .toArray(Parameters[]::new);
        final int n = parameters.length;
        final ValueModel[] models = new ValueModel[n];
        for (int i = 0; i < n; i++) {
            models[i] = parameters[i].value();
        }
        this.values = new ValueEstimates(models);
        this.spreadMultiplier = new PublishedDoubles(n, 1.0);
    }

    // ---- counts -------------------------------------------------------------

    /** {@return invitations in instruments it trades} */
    public final long invited() {
        return invited.get();
    }

    /** {@return invitations it quoted} */
    public final long quoted() {
        return quoted.get();
    }

    /**
     * {@return invitations it passed on by its own appetite: at random, or for its limit, or a window it cannot make}
     */
    public final long passed() {
        return passed.get();
    }

    /** {@return its live quotes the market said expired, their life past (T-0129, F-005 R-24)} */
    public final long quotesExpired() {
        return quotesExpired.get();
    }

    /**
     * Invitations it declined because its response delay would have ended at or after the window the invitation
     * gave (T-0129): among {@link #passed()}.
     *
     * @return the count, safe to read from any thread
     */
    public final long windowsMissed() {
        return windowsMissed.get();
    }

    /**
     * Invitations it declined at once: two-way when it quotes none, indicative, or in an instrument it does not
     * trade.
     *
     * @return the count, safe to read from any thread
     */
    public final long declined() {
        return declined.get();
    }

    /** {@return revisions of a live quote} */
    public final long revised() {
        return revised.get();
    }

    /** {@return quotes it withdrew} */
    public final long withdrawn() {
        return withdrawn.get();
    }

    /** {@return requests it won: its quote traded} */
    public final long won() {
        return won.get();
    }

    /** {@return requests it lost: done away, or covered, with a quote of its live} */
    public final long lost() {
        return lost.get();
    }

    /** {@return requests that ended without an outcome for it: expired, passed by the requester, removed} */
    public final long endedWithoutOutcome() {
        return endedWithoutOutcome.get();
    }

    /** {@return quotes the market refused} */
    public final long quotesRefused() {
        return quotesRefused.get();
    }

    /** {@return invitations forgotten after its timeout} */
    public final long forgotten() {
        return forgotten.get();
    }

    /** {@return status requests sent after a reconnect of order entry (T-0131, F-005 R-18)} */
    public final long statusRequests() {
        return statusRequests.get();
    }

    /** {@return status requests refused: by the market (5, a business reject), or not sent by the connector} */
    public final long statusRefused() {
        return statusRefused.get();
    }

    /** {@return invitations taken up after a reconnect: a quote of its, or the invitation, reported open} */
    public final long invitationsRecovered() {
        return invitationsRecovered.get();
    }

    /** {@return invitations ended after a reconnect: reported ended, not reported open, or the market would not say} */
    public final long invitationsLost() {
        return invitationsLost.get();
    }

    /** {@return live quotes the market reported live after a reconnect, and that it kept} */
    public final long quotesRecovered() {
        return quotesRecovered.get();
    }

    /** {@return live quotes the market did not report live after a reconnect} */
    public final long quotesLost() {
        return quotesLost.get();
    }

    /**
     * Lines of lists invited whole (T-0119, F-005 R-19), answered or
     * declined; its other counts include them.
     *
     * @return the count, safe to read from any thread
     */
    public final long listLinesInvited() {
        return listLinesInvited.get();
    }

    /** {@return lines of lists invited whole that it quoted} */
    public final long listLinesQuoted() {
        return listLinesQuoted.get();
    }

    /** {@return lines of lists invited whole that it passed on, by appetite, limit or estimate} */
    public final long listLinesPassed() {
        return listLinesPassed.get();
    }

    /** {@return lines of lists invited whole that it won} */
    public final long listLinesWon() {
        return listLinesWon.get();
    }

    /** {@return two-way invitations it took up to answer (T-0124): among {@link #invited()}} */
    public final long twoWayInvited() {
        return twoWayInvited.get();
    }

    /** {@return two-way invitations it quoted (T-0124): among {@link #quoted()}} */
    public final long twoWayQuoted() {
        return twoWayQuoted.get();
    }

    /** {@return counters on quotes of its (T-0121, F-005 R-22)} */
    public final long countersReceived() {
        return countersReceived.get();
    }

    /** {@return counters it accepted} */
    public final long countersAccepted() {
        return countersAccepted.get();
    }

    /** {@return counters it answered with a re-quote} */
    public final long countersRequoted() {
        return countersRequoted.get();
    }

    /** {@return counters it declined: at once, after its delay, or a re-quote that would not be a tick better} */
    public final long countersDeclined() {
        return countersDeclined.get();
    }

    /** {@return counters the market's window ended before it answered} */
    public final long countersExpired() {
        return countersExpired.get();
    }

    /** {@return its answers to counters the market refused} */
    public final long counterAnswersRefused() {
        return counterAnswersRefused.get();
    }

    /** {@return losses told it was the cover, {@code QuoteResponse} 4 (T-0123, F-005 R-23); also in {@link #lost()}} */
    public final long covered() {
        return covered.get();
    }

    /** {@return losses told the request was traded away, {@code QuoteResponse} 5 (T-0123); also in {@link #lost()}} */
    public final long tradedAway() {
        return tradedAway.get();
    }

    /** {@return losses learnt from the price traded (T-0123)} */
    public final long pricedLosses() {
        return pricedLosses.get();
    }

    /** {@return invitations held: waiting to be quoted, or quoted and not ended} */
    public final int openResponses() {
        return heldResponses.get();
    }

    /** Its settings, as built (T-0123: for the tests of what a scenario gives it). */
    final Settings settings() {
        return settings;
    }

    /**
     * Its spread multiplier in the instrument, which starts at 1.
     *
     * @param instrument the instrument's index
     * @return the multiplier, within its settings' bounds
     */
    public final double spreadMultiplier(final int instrument) {
        return spreadMultiplier.get(instrument);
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

    /**
     * The price it would quote now, in ticks, to a requester on {@code
     * requesterSide} for {@code quantity}: an offer to a buyer, a bid to a seller.
     * Worked out from several figures, so for the agent's handlers, or for
     * another thread once the agent has stopped (T-0155).
     *
     * @param instrument    the instrument's index
     * @param requesterSide the side the requester trades on
     * @param quantity      the quantity asked for
     * @return the price, in ticks, at least 1
     */
    public final long priceFor(final int instrument, final Side requesterSide, final long quantity) {
        return price(instrument, requesterSide, quantity,
                (double) position(instrument) / parameters[instrument].skewLotSize());
    }

    /**
     * The price for a response: for a list's line, the lots it skews by
     * count the list's other lines it is answering, each at the position it
     * would add if it won it, in that line's security's lots (T-0119, F-005
     * R-19).
     */
    private Priced priceFor(final Response r) {
        final double lots = lots(r);
        final Side side = r.side;
        final double multiplier = spreadMultiplier.get(r.instrument);
        if (side == null) {
            final TwoWayPrice both = twoWayPrice(r.instrument, r.size, lots);
            return new Priced(both.bidTicks(), both.offerTicks(),
                    halfSpread(r.instrument, r.size) * (1.0 + settings.twoWayPremium()), multiplier);
        }
        final long price = price(r.instrument, side, r.size, lots);
        final double half = halfSpread(r.instrument, r.size);
        return side == Side.BUY ? new Priced(RfqEvent.NO_PRICE, price, half, multiplier)
                : new Priced(price, RfqEvent.NO_PRICE, half, multiplier);
    }

    /** The lots a response's price skews by: its position, and a list's other lines it is answering (T-0119). */
    private double lots(final Response r) {
        double lots = (double) position(r.instrument) / parameters[r.instrument].skewLotSize();
        final @Nullable String list = r.list;
        final List<Response> lines = list == null ? null : byList.get(list);
        if (lines != null) {
            for (final Response other : lines) {
                final Side otherSide = other.side;
                // A two-way line may trade either way, so it adds nothing (T-0124, F-005 R-21).
                if (other != r && otherSide != null && (other.dueToQuote || other.live() != null)) {
                    // Selling to a buyer leaves it short.
                    final double added = otherSide == Side.BUY ? -other.size : other.size;
                    lots += added / parameters[other.instrument].skewLotSize();
                }
            }
        }
        return lots;
    }

    /**
     * The bid and offer it would quote now on a two-way request for {@code
     * quantity} (T-0124, F-005 R-21): its one-way half spread for the size
     * widened by its premium, both sides skewed alike by its inventory. Read
     * as {@link #priceFor} is.
     *
     * @param instrument the instrument's index
     * @param quantity   the quantity asked for
     * @return the bid and offer
     */
    public final TwoWayPrice twoWayPriceFor(final int instrument, final long quantity) {
        return twoWayPrice(instrument, quantity,
                (double) position(instrument) / parameters[instrument].skewLotSize());
    }

    private TwoWayPrice twoWayPrice(final int instrument, final long quantity, final double lots) {
        final double halfSpread = halfSpread(instrument, quantity) * (1.0 + settings.twoWayPremium());
        final double skew = skew(instrument, lots);
        final double estimate = values.estimate(instrument);
        final long bid = Math.max(1L, (long) Math.floor(estimate - halfSpread - skew));
        final long offer = Math.max(bid + 1L, (long) Math.ceil(estimate + halfSpread - skew));
        return new TwoWayPrice(bid, offer);
    }

    private double halfSpread(final int instrument, final long quantity) {
        final Parameters p = parameters[instrument];
        final double sizeRatio = (double) quantity / p.referenceSize();
        return p.halfSpreadTicks() * (1.0 + settings.sizePremium() * Math.max(0.0, sizeRatio - 1.0))
                * spreadMultiplier.get(instrument);
    }

    private double skew(final int instrument, final double lots) {
        final Parameters p = parameters[instrument];
        return Math.signum(lots) * Math.min(p.maxSkewTicks(), Math.abs(lots) * p.skewTicksPerLot());
    }

    private long price(final int instrument, final Side requesterSide, final long quantity, final double lots) {
        final double halfSpread = halfSpread(instrument, quantity);
        final double skew = skew(instrument, lots);
        final double estimate = values.estimate(instrument);
        final long price = requesterSide == Side.BUY
                ? (long) Math.ceil(estimate + halfSpread - skew)
                : (long) Math.floor(estimate - halfSpread - skew);
        return Math.max(1L, price);
    }

    @Override
    public List<ClOrdId> rfqAnswersDue() {
        final List<ClOrdId> due = new ArrayList<>();
        for (final Response r : byRequest.values()) {
            for (final Sent s : r.quotes) {
                if (s.withdrawn) {
                    due.add(new ClOrdId(s.quote.value()));
                }
            }
            // A counter it accepted is owed its fill, under the countered quote's id (T-0121).
            final Counter c = r.counter;
            if (c != null && c.accepted && !c.sent.withdrawn) {
                due.add(new ClOrdId(c.sent.quote.value()));
            }
        }
        return due;
    }

    // ---- handlers -----------------------------------------------------------

    @Override
    public void onStart(final StartContext ctx) {
        kernel().scheduleWakeup(SWEEP_INTERVAL_NANOS, SWEEP_TAG);
    }

    @Override
    public void onPrivateSignal(final PrivateSignal signal) {
        if (!PrivateSignal.FUNDAMENTAL_OBSERVATION.equals(signal.category())) {
            return;
        }
        final int instrument = indexOf(signal.instrument());
        if (instrument >= 0) {
            values.observe(instrument, signal.value(), signal.deliveredAt());
            reprice(instrument);
        }
    }

    @Override
    public void onWakeup(final WakeupContext ctx) {
        final String tag = ctx.reasonTag();
        if (tag.startsWith(QUOTE_TAG_PREFIX)) {
            final Response r = byRequest.get(tag.substring(QUOTE_TAG_PREFIX.length()));
            // One the recovery holds is quoted once settled.
            if (r != null && r.dueToQuote && !isHeld(r)) {
                quote(r);
            }
            return;
        }
        if (tag.startsWith(COUNTER_TAG_PREFIX)) {
            final Response r = byRequest.get(tag.substring(COUNTER_TAG_PREFIX.length()));
            if (r != null) {
                answerCounter(r);
            }
            return;
        }
        if (RfqRecovery.STATUS_TAG.equals(tag)) {
            endRecovery(kernel().currentTime());
            return;
        }
        if (SWEEP_TAG.equals(tag)) {
            // The next sweep is scheduled whatever this one does.
            try {
                forgetStale(kernel().currentTime());
            } finally {
                kernel().scheduleWakeup(SWEEP_INTERVAL_NANOS, SWEEP_TAG);
            }
        }
    }

    @Override
    public void onRfq(final RfqEvent e) {
        switch (e) {
            case QuoteRequestEvent q -> onInvitation(q);
            case QuoteStatusEvent s -> {
                final QuoteStatusReqId asked = s.statusRequest();
                if (asked != null) {
                    // An answer to a status request goes to the recovery, and to nothing else.
                    onAnswer(s, asked);
                } else {
                    onQuoteStatus(s);
                }
            }
            case QuoteResponseEvent a -> onOutcome(a);
            default -> {
                // Quotes shown and requests refused are a requester's news.
            }
        }
    }

    @Override
    protected void onRfqFill(final int instrument, final Side fillSide, final long quantity, final long priceTicks,
                             final ClOrdId clOrdId) {
        final Response r = byQuote.get(clOrdId.value());
        if (r != null) {
            won.incrementAndGet();
            if (r.list != null) {
                listLinesWon.incrementAndGet();
            }
            learn(r.instrument, true);
            end(r);
        }
    }

    @Override
    protected void afterBusinessReject(final BusinessRejectEvent e) {
        final String ref = e.refId();
        if (ref == null) {
            return;
        }
        final RfqRecovery recovering = recovery;
        if (recovering != null && recovering.instrumentAskedUnder(ref) >= 0) {
            statusRefused.incrementAndGet();
            LOG.debug("Agent {}: status request {} refused by the market ({}): {}", id(), ref, e.reason(),
                    e.text());
            refusedAsk(recovering, recovering.instrumentAskedUnder(ref));
            return;
        }
        final Response byItsQuote = byQuote.get(ref);
        if (byItsQuote != null) {
            refused(byItsQuote, new QuoteId(ref));
            return;
        }
        // A request's id names every line held under it (T-0119): a scan, as business rejects are rare.
        for (final Response r : new ArrayList<>(byRequest.values())) {
            if (r.request.value().equals(ref)) {
                end(r);
            }
        }
    }

    /**
     * After its order-entry session comes back it asks where each
     * invitation it was answering stands, one status request per
     * instrument, and holds them until the answers settle them (F-005
     * R-18). A drop of market data alone loses nothing of RFQ's: it does
     * nothing then, and a recovery running goes on. A drop of order entry
     * during the wait replaces the running recovery with a new one, which
     * asks about every invitation open then; the old one's late answers
     * are ignored.
     */
    @Override
    protected void onReconnected() {
        super.onReconnected();
        if (!orderEntryReconnected() || isWindingDown()) {
            return;
        }
        final RfqRecovery recovering = new RfqRecovery();
        for (final Response r : byRequest.values()) {
            recovering.hold(r.key, r.instrument);
            final Counter c = r.counter;
            if (c != null && !c.accepted) {
                // The venue may still hold it, and would take a revision for its answer: revise the quote no more.
                r.counter = null;
                r.noRevisions = true;
            }
        }
        recovery = null;
        if (recovering.isEmpty()) {
            return;
        }
        recovery = recovering;
        for (final int instrument : recovering.instruments()) {
            final QuoteStatusReqId id = requestQuoteStatus(instrument);
            if (id == null) {
                statusRefused.incrementAndGet();
                refusedAsk(recovering, instrument);
            } else {
                statusRequests.incrementAndGet();
                recovering.asked(id, instrument);
            }
        }
        if (!recovering.askedAny()) {
            recovery = null;
            return;
        }
        recovering.endsAt(kernel().currentTime() + settings.statusWaitNanos());
        kernel().scheduleWakeup(settings.statusWaitNanos(), RfqRecovery.STATUS_TAG);
    }

    @Override
    public void onStop(final StopContext ctx) {
        // The stop wins: the recovery is abandoned, and every live quote is withdrawn as at any stop.
        recovery = null;
        super.onStop(ctx);
        for (final Response r : byRequest.values()) {
            final Sent live = r.live();
            if (live != null && withdrawQuote(r.request, live.quote, r.instrument)) {
                live.withdrawn = true;
                withdrawn.incrementAndGet();
            }
        }
    }

    /**
     * A quote's life (T-0129, F-005 R-24): its response's {@code quoteLifeNanos} ({@code listQuoteLifeNanos} on a
     * list's line) plus the time left of the invitation's window, so that every quote on a request is good the
     * same time after the window; that alone once the window has passed or where the invitation gave none.
     */
    @Override
    protected long quoteLifeNanos(final DealerQuote quote) {
        final Response r = byRequest.get(key(quote.request(), quote.instrument()));
        if (r == null) {
            return 0L;
        }
        final long life = r.list != null ? settings.listQuoteLifeNanos() : settings.quoteLifeNanos();
        if (life == 0L) {
            return 0L;
        }
        return r.closeAt == NO_CLOSE ? life : life + Math.max(0L, r.closeAt - kernel().currentTime());
    }

    // ---- internals ----------------------------------------------------------

    private void onInvitation(final QuoteRequestEvent q) {
        final String key = key(q.request(), q.instrument());
        if (byRequest.containsKey(key)) {
            return;
        }
        final boolean line = q.list() != null;
        if (line) {
            listLinesInvited.incrementAndGet();
        }
        final int i = indexOf(q.instrument());
        final Side requesterSide = q.side();
        if (declinesAtOnce(q, i)) {
            declined.incrementAndGet();
            declineRequest(q.request(), q.instrument());
            return;
        }
        invited.incrementAndGet();
        if (requesterSide == null) {
            twoWayInvited.incrementAndGet();
        }
        final long quantity = q.quantity() > 0L ? q.quantity() : parameters[i].referenceSize();
        if (passes(i, requesterSide, quantity, line)) {
            countPassed(line);
            declineRequest(q.request(), q.instrument());
            return;
        }
        scheduleQuote(hold(q, key, i, requesterSide, quantity));
    }

    /**
     * Whether it declines an invitation at once: in an instrument it does not trade ({@code i} below 0),
     * indicative, or two-way when it quotes none (T-0124, F-005 R-21).
     */
    private boolean declinesAtOnce(final QuoteRequestEvent q, final int i) {
        // A two-way invitation is answered only by a dealer that quotes two-way (T-0124, F-005 R-21).
        return i < 0 || (q.side() == null && !settings.quotesTwoWay()) || !q.tradeable();
    }

    /**
     * Whether it passes on an invitation it could answer: with nothing yet observed of the value, at random, or
     * for its limit. The draw is made only once the value has been observed.
     */
    private boolean passes(final int i, final @Nullable Side requesterSide, final long quantity, final boolean line) {
        final double passing = line ? settings.listPassProbability() : settings.passProbability();
        return values.observations(i) == 0L || rng.nextDouble() < passing || wouldBreach(i, requesterSide, quantity);
    }

    /** Counts an invitation passed on by its own appetite, and a list's line among them. */
    private void countPassed(final boolean line) {
        passed.incrementAndGet();
        if (line) {
            listLinesPassed.incrementAndGet();
        }
    }

    /** Holds the invitation as a response, by its key and, for a list's line, under its list. */
    private Response hold(final QuoteRequestEvent q, final String key, final int i,
                          final @Nullable Side requesterSide, final long quantity) {
        final @Nullable String list = q.list();
        final Response r = new Response(q.request(), key, list, i, requesterSide, quantity, kernel().currentTime());
        // The window's end in simulated time (T-0129, F-005 R-24): the time left of it as the invitation arrived.
        r.closeAt = q.windowNanos() == RfqEvent.NO_WINDOW ? NO_CLOSE : q.deliveredAt() + q.windowNanos();
        byRequest.put(key, r);
        heldResponses.set(byRequest.size());
        if (list != null) {
            byList.computeIfAbsent(list, k -> new ArrayList<>(4)).add(r);
        }
        return r;
    }

    /** Draw its response delay and wake to quote then. */
    private void scheduleQuote(final Response r) {
        final long mean = r.list != null ? settings.listResponseTimeNanos() : settings.responseTimeNanos();
        final double seconds = -Math.log(1.0 - rng.nextDouble()) * mean / NANOS_PER_SECOND;
        final long delay = Math.max(1L, (long) (seconds * NANOS_PER_SECOND));
        if (!r.reanswer && r.closeAt != NO_CLOSE && kernel().currentTime() + delay >= r.closeAt) {
            // A first answer that would come at or after the window's end: declined at once (T-0129, F-005 R-24).
            windowsMissed.incrementAndGet();
            countPassed(r.list != null);
            declineRequest(r.request, instrument(r.instrument));
            end(r);
            return;
        }
        r.dueToQuote = true;
        r.quoteAt = kernel().currentTime() + delay;
        kernel().scheduleWakeup(delay, QUOTE_TAG_PREFIX + r.key);
    }

    private void quote(final Response r) {
        r.dueToQuote = false;
        final boolean again = r.reanswer;
        r.reanswer = false;
        if (wouldBreach(r.instrument, r.side, r.size)) {
            countPassed(r.list != null);
            declineRequest(r.request, instrument(r.instrument));
            end(r);
            return;
        }
        final Priced price = priceFor(r);
        final QuoteId id = send(r, price);
        if (id == null) {
            end(r);
            return;
        }
        if (again) {
            // Its answer again after a reconnect, its earlier quote gone: a revision (F-005 R-18).
            revised.incrementAndGet();
        } else {
            quoted.incrementAndGet();
            if (r.list != null) {
                listLinesQuoted.incrementAndGet();
            }
            if (r.side == null) {
                twoWayQuoted.incrementAndGet();
            }
        }
        r.add(id, price);
        byQuote.put(id.value(), r);
    }

    /** Send the quote: on the requester's side, or both on a two-way request (T-0124). */
    private @Nullable QuoteId send(final Response r, final Priced price) {
        final Side side = r.side;
        if (side == null) {
            return sendTwoWayQuote(r.request, r.instrument, price.bid(), price.offer(), r.size);
        }
        return sendQuote(r.request, r.instrument, side, side == Side.BUY ? price.offer() : price.bid(), r.size);
    }

    /** At a new observation of the value: revise each live quote it moves far enough, withdraw one now too large. */
    private void reprice(final int instrument) {
        for (final Response r : new ArrayList<>(byRequest.values())) {
            if (r.instrument != instrument || isHeld(r)) {
                continue;
            }
            final Sent live = r.live();
            if (live == null) {
                continue;
            }
            if (wouldBreach(instrument, r.side, r.size)) {
                if (withdrawQuote(r.request, live.quote, r.instrument)) {
                    live.withdrawn = true;
                    withdrawn.incrementAndGet();
                    // The withdrawal ends a counter on it.
                    r.counter = null;
                }
                continue;
            }
            if (r.counter != null || r.noRevisions) {
                // The market would take a revision of a countered quote for the answer (T-0121, F-005 R-22).
                continue;
            }
            if (r.revisionsRefused) {
                // The market has refused a revision: quoting has closed, or it takes none. Ask no more.
                continue;
            }
            final Priced price = priceFor(r);
            if (price.movedFrom(live.price) >= parameters[instrument].requoteThresholdTicks()) {
                final QuoteId id = send(r, price);
                if (id != null) {
                    revised.incrementAndGet();
                    r.add(id, price);
                    byQuote.put(id.value(), r);
                }
            }
        }
    }

    private void onQuoteStatus(final QuoteStatusEvent s) {
        final QuoteId quote = s.quote();
        if (quote == null) {
            return;
        }
        final Response r = byQuote.get(quote.value());
        if (r == null) {
            return;
        }
        if (s.status() == QuoteStatusEvent.Status.REJECTED && quote.equals(r.declined)) {
            // Its decline refused (the counter already over at the market), not its quote, which stands.
            LOG.debug("Agent {}: decline of a counter on quote {} refused: {}", id(), quote, s.text());
            counterAnswersRefused.incrementAndGet();
            r.declined = null;
            return;
        }
        if (endsCounter(r, quote, s)) {
            return;
        }
        switch (s.status()) {
            case REJECTED -> refused(r, quote);
            case REMOVED_FROM_MARKET -> removed(r, quote);
            case EXPIRED -> expired(r, quote);
            case CANCELED_FOR_SYMBOL, CANCELED_ALL, QUOTE_NOT_FOUND -> {
                final Sent withdrawnQuote = r.find(quote);
                if (withdrawnQuote != null && withdrawnQuote.withdrawn) {
                    end(r);
                }
            }
            default -> {
                // 0 acknowledges the quote.
            }
        }
    }

    /**
     * A report on the quote a counter names that is about the counter, not the quote: the market's window for
     * its answer passed (0, unanswered), or its answer refused (5, answered). Returns whether it was.
     */
    private boolean endsCounter(final Response r, final QuoteId quote, final QuoteStatusEvent s) {
        final Counter c = r.counter;
        if (c == null || !c.sent.quote.equals(quote)) {
            return false;
        }
        if (s.status() == QuoteStatusEvent.Status.ACCEPTED && !c.answered) {
            // The market's window for its answer passed: the counter is over, its quote standing.
            countersExpired.incrementAndGet();
            r.counter = null;
            return true;
        }
        if (s.status() == QuoteStatusEvent.Status.REJECTED && c.answered) {
            // Its answer refused, not its quote, which stands.
            LOG.debug("Agent {}: answer to counter on quote {} refused: {}", id(), quote, s.text());
            counterAnswersRefused.incrementAndGet();
            r.counter = null;
            return true;
        }
        return false;
    }

    /** A quote of its removed from the market: its part ends if that was its latest live quote. */
    private void removed(final Response r, final QuoteId quote) {
        final Sent live = r.live();
        // Only for its latest live quote: a quote it has since revised is removed as a matter of course.
        if (live != null && live.quote.equals(quote)) {
            endedWithoutOutcome.incrementAndGet();
            end(r);
        }
    }

    /**
     * A quote of its expired (T-0129, F-005 R-24): never live again; its part ends if it was the live one, or
     * nothing is live without it.
     */
    private void expired(final Response r, final QuoteId quote) {
        final Sent wasLive = r.live();
        final Sent named = r.find(quote);
        if (named != null) {
            named.expired = true;
        }
        if (wasLive != null && wasLive.quote.equals(quote)) {
            quotesExpired.incrementAndGet();
            endedWithoutOutcome.incrementAndGet();
            end(r);
        } else if (r.live() == null) {
            endedWithoutOutcome.incrementAndGet();
            end(r);
        }
    }

    /** A quote of its refused: the one before it, if live, is live again; with none, its part is over. */
    private void refused(final Response r, final QuoteId quote) {
        quotesRefused.incrementAndGet();
        final Sent s = r.find(quote);
        if (s != null) {
            s.refused = true;
        }
        r.revisionsRefused = true;
        if (r.live() == null) {
            endedWithoutOutcome.incrementAndGet();
            end(r);
        }
    }

    private void onOutcome(final QuoteResponseEvent a) {
        final QuoteId quote = a.quote();
        final Response r = quote == null ? null : byQuote.get(quote.value());
        if (quote == null || r == null) {
            // A request it was invited to and had not quoted: its quote, when it comes, is refused.
            return;
        }
        if (a.responseType() == QuoteResponseEvent.ResponseType.COUNTER) {
            onCounter(r, a);
            return;
        }
        switch (a.responseType()) {
            case DONE_AWAY, COVER -> {
                // The quote named, its latest or an earlier one a revision in flight had not yet replaced at the
                // market, unless withdrawn or gone (T-0123, F-005 R-23).
                final Sent named = r.find(quote);
                if (named != null && !named.withdrawn && !named.gone) {
                    lost.incrementAndGet();
                    final boolean cover = a.responseType() == QuoteResponseEvent.ResponseType.COVER;
                    if (cover) {
                        covered.incrementAndGet();
                    } else {
                        tradedAway.incrementAndGet();
                    }
                    learnLoss(r, named, a, cover);
                } else {
                    endedWithoutOutcome.incrementAndGet();
                }
            }
            default -> endedWithoutOutcome.incrementAndGet();
        }
        end(r);
    }

    /**
     * A loss on {@code named} (T-0123, F-005 R-23): by the price traded,
     * where the response gives one a tick or more better for the requester
     * than its quote and it weighs prices; else a cover narrows its spread
     * by {@code coverWeight} of its rate, and traded away by the whole rate.
     */
    private void learnLoss(final Response r, final Sent named, final QuoteResponseEvent a, final boolean cover) {
        final double rate = settings.learningRate();
        if (rate <= 0.0) {
            return;
        }
        if (settings.priceWeight() > 0.0 && a.priceTicks() != RfqEvent.NO_PRICE && learnFromPrice(r, named, a)) {
            pricedLosses.incrementAndGet();
            return;
        }
        narrow(r.instrument, cover ? rate * settings.coverWeight() : rate);
    }

    /** Move the multiplier towards the one that would have quoted a tick inside the price; false if it cannot. */
    private boolean learnFromPrice(final Response r, final Sent named, final QuoteResponseEvent a) {
        final Side requested = a.side();
        final Side side = requested != null ? requested : r.side;
        final double h = named.price.halfSpread();
        if (side == null || !(h > 0.0)) {
            return false;
        }
        final long quotedAt = side == Side.BUY ? named.price.offer() : named.price.bid();
        if (quotedAt == RfqEvent.NO_PRICE) {
            return false;
        }
        final long gap = side == Side.BUY ? quotedAt - a.priceTicks() : a.priceTicks() - quotedAt;
        if (gap < 1L) {
            // At or worse than its quote for the requester: it says nothing of how far off it was.
            return false;
        }
        final double target = named.price.multiplier() * Math.max(0.0, h - gap - 1.0) / h;
        final double m = spreadMultiplier.get(r.instrument);
        // A loss never widens it: a target above it (other losses since) leaves it.
        set(r.instrument, Math.min(m, m + settings.priceWeight() * (target - m)));
        return true;
    }

    /**
     * A counter on a quote of its (T-0121, F-005 R-22): declined at once if
     * it cannot be answered, else answered after its response delay.
     */
    private void onCounter(final Response r, final QuoteResponseEvent a) {
        countersReceived.incrementAndGet();
        if (r.counter != null) {
            // A second counter on one response, which the market does not send: the first stands.
            LOG.debug("Agent {}: a second counter on {}; ignored", id(), a.quote());
            return;
        }
        final Sent live = r.live();
        final QuoteId quote = a.quote();
        final Side eventSide = a.side();
        final Side side = eventSide != null ? eventSide : r.side;
        final long size = a.quantity() > 0L ? a.quantity() : r.size;
        final double edge = parameters[r.instrument].counterMinEdgeTicks();
        // A counter without its QuoteRespID, which FIX 4.4 requires, could not be named by a re-quote: declined.
        if (live == null || quote == null || !live.quote.equals(quote) || a.priceTicks() == RfqEvent.NO_PRICE
                || a.responseId() == null || side == null || Double.isNaN(edge)
                || values.observations(r.instrument) == 0L || wouldBreach(r.instrument, side, size)) {
            if (quote != null) {
                decline(r, quote);
            }
            return;
        }
        r.counter = new Counter(live, Objects.requireNonNull(a.responseId(), "responseId"), a.priceTicks(), side,
                size);
        final long mean = r.list != null ? settings.listResponseTimeNanos() : settings.responseTimeNanos();
        final double seconds = -Math.log(1.0 - rng.nextDouble()) * mean / NANOS_PER_SECOND;
        kernel().scheduleWakeup(Math.max(1L, (long) (seconds * NANOS_PER_SECOND)), COUNTER_TAG_PREFIX + r.key);
    }

    /**
     * Answer a counter after its delay (T-0121, F-005 R-22): decline if a
     * trade since would take it past its inventory limit; accept at or
     * beyond its price limit; else re-quote at that limit with its re-quote
     * chance, if a tick better than its quote; else decline.
     */
    private void answerCounter(final Response r) {
        final Counter c = r.counter;
        if (c == null || c.answered) {
            return;
        }
        if (r.live() != c.sent) {
            // Its quote is no longer the live one (withdrawn, revised): the counter went with it.
            r.counter = null;
            return;
        }
        c.answered = true;
        final int i = r.instrument;
        if (wouldBreach(i, c.side, c.size)) {
            decline(r, c.sent.quote);
            return;
        }
        final double limit = counterLimit(r, c.side);
        final boolean dealerSells = c.side == Side.BUY;
        if (dealerSells ? c.priceTicks >= limit : c.priceTicks <= limit) {
            if (acceptCounter(c.sent.quote, i, c.priceTicks) != null) {
                countersAccepted.incrementAndGet();
                c.accepted = true;
            } else {
                // Not sent: the market's window ends it, the quote standing.
                r.counter = null;
            }
            return;
        }
        if (rng.nextDouble() < settings.counterRequoteProbability() && requote(r, c, limit)) {
            return;
        }
        decline(r, c.sent.quote);
    }

    /**
     * Its price limit for a counter on {@code requesterSide}: its estimate
     * plus its least edge when it sells, less it when it buys, shifted by
     * the inventory skew its quote has (R-17, R-19's lots for a line).
     */
    private double counterLimit(final Response r, final Side requesterSide) {
        final double estimate = values.estimate(r.instrument);
        final double edge = parameters[r.instrument].counterMinEdgeTicks();
        final double skew = skew(r.instrument, lots(r));
        return requesterSide == Side.BUY ? estimate + edge - skew : estimate - edge - skew;
    }

    /**
     * Re-quote at its limit, a tick or more better for the requester than
     * its quote. Returns false, for a decline, only when no such price is.
     */
    private boolean requote(final Response r, final Counter c, final double limit) {
        final boolean dealerSells = c.side == Side.BUY;
        final long at = Math.max(1L, dealerSells ? (long) Math.ceil(limit) : (long) Math.floor(limit));
        final long quotedPrice = dealerSells ? c.sent.price.offer() : c.sent.price.bid();
        if (quotedPrice == RfqEvent.NO_PRICE || (dealerSells ? at > quotedPrice - 1L : at < quotedPrice + 1L)) {
            return false;
        }
        final Priced price;
        if (r.side == null) {
            // Two-way: the other side as it would quote it now, the bid kept below the offer.
            final TwoWayPrice both = twoWayPrice(r.instrument, r.size, lots(r));
            price = dealerSells ? new Priced(Math.min(both.bidTicks(), at - 1L), at)
                    : new Priced(at, Math.max(both.offerTicks(), at + 1L));
            if (price.bid() < 1L) {
                return false;
            }
        } else {
            price = dealerSells ? new Priced(RfqEvent.NO_PRICE, at) : new Priced(at, RfqEvent.NO_PRICE);
        }
        final QuoteId id = sendReQuote(r.request, r.instrument, r.side, price.bid(), price.offer(), r.size,
                c.responseId);
        if (id == null) {
            // Not sent (counted a send failure): the market's window ends the counter, the quote standing.
            r.counter = null;
            return true;
        }
        countersRequoted.incrementAndGet();
        revised.incrementAndGet();
        r.add(id, price);
        byQuote.put(id.value(), r);
        r.counter = null;
        return true;
    }

    /**
     * Decline a counter on its quote, which stands. The quote is noted, so
     * that a refusal of the decline (a 5 about the quote) is not taken for
     * a refusal of the quote.
     */
    private void decline(final Response r, final QuoteId quote) {
        if (declineCounter(quote, r.instrument)) {
            countersDeclined.incrementAndGet();
            r.declined = quote;
        }
        r.counter = null;
    }

    private void learn(final int instrument, final boolean win) {
        final double rate = settings.learningRate();
        if (rate <= 0.0) {
            return;
        }
        if (win) {
            set(instrument, spreadMultiplier.get(instrument) * (1.0 + rate));
        } else {
            narrow(instrument, rate);
        }
    }

    private void narrow(final int instrument, final double by) {
        set(instrument, spreadMultiplier.get(instrument) * (1.0 - by));
    }

    private void set(final int instrument, final double next) {
        spreadMultiplier.set(instrument, Math.max(settings.spreadMultiplierMin(),
                Math.min(settings.spreadMultiplierMax(), next)));
    }

    /**
     * Whether trading {@code quantity} with a requester on {@code
     * requesterSide} takes it past its limit; on a two-way request (null),
     * whether a trade on either side would (T-0124, F-005 R-21).
     */
    private boolean wouldBreach(final int instrument, final @Nullable Side requesterSide, final long quantity) {
        if (requesterSide == null) {
            return wouldBreach(instrument, Side.BUY, quantity) || wouldBreach(instrument, Side.SELL, quantity);
        }
        final long after = position(instrument) + (requesterSide == Side.BUY ? -quantity : quantity);
        return Math.abs(after) > parameters[instrument].inventoryLimit();
    }

    private void forgetStale(final long now) {
        for (final Response r : new ArrayList<>(byRequest.values())) {
            if (!isHeld(r) && now - r.invitedAt > settings.requestTimeoutNanos()) {
                forgotten.incrementAndGet();
                LOG.warn("Agent {}: invitation {} not ended by the market after {} ms; forgetting it", id(),
                        r.request, settings.requestTimeoutNanos() / 1_000_000L);
                end(r);
            }
        }
    }

    /** Its part in the request is over: forget it, and every id it went by. */
    private void end(final Response r) {
        byRequest.remove(r.key);
        heldResponses.set(byRequest.size());
        final @Nullable String list = r.list;
        final List<Response> lines = list == null ? null : byList.get(list);
        if (list != null && lines != null) {
            lines.remove(r);
            if (lines.isEmpty()) {
                byList.remove(list);
            }
        }
        for (final Sent s : r.quotes) {
            byQuote.remove(s.quote.value());
        }
        r.quotes.clear();
        r.dueToQuote = false;
        final RfqRecovery recovering = recovery;
        if (recovering != null) {
            recovering.forget(r.key);
        }
    }

    // ---- recovery after a reconnect (T-0131, F-005 R-18) ---------------------

    /** A response's key: the request's id and the line's instrument. */
    private static String key(final QuoteReqId request, final String instrument) {
        return request.value() + KEY_SEPARATOR + instrument;
    }

    /** The wakeup tag at which a response is due to be quoted. */
    static String quoteTag(final QuoteReqId request, final String instrument) {
        return QUOTE_TAG_PREFIX + key(request, instrument);
    }

    /** The wakeup tag at which a counter on a response is answered (T-0121). */
    static String counterTag(final QuoteReqId request, final String instrument) {
        return COUNTER_TAG_PREFIX + key(request, instrument);
    }

    /**
     * The response a report names: by its id and instrument; naming no
     * instrument, the one response under the id, if there is only one.
     */
    private @Nullable Response find(final QuoteReqId request, final @Nullable String instrument) {
        if (instrument != null) {
            return byRequest.get(key(request, instrument));
        }
        Response found = null;
        for (final Response r : byRequest.values()) {
            if (r.request.equals(request)) {
                if (found != null) {
                    return null;
                }
                found = r;
            }
        }
        return found;
    }

    /** Whether the response is one the recovery holds unsettled. */
    private boolean isHeld(final Response r) {
        final RfqRecovery recovering = recovery;
        return recovering != null && recovering.isHeld(r.key);
    }

    /** An answer to a status request: settles what it decides, if it is the current recovery's. */
    private void onAnswer(final QuoteStatusEvent s, final QuoteStatusReqId asked) {
        final RfqRecovery recovering = recovery;
        if (recovering == null) {
            return;
        }
        final int askedIn = recovering.instrumentAskedUnder(asked.value());
        if (askedIn < 0) {
            // An answer to a recovery abandoned.
            return;
        }
        if (s.status() == QuoteStatusEvent.Status.REJECTED) {
            statusRefused.incrementAndGet();
            LOG.debug("Agent {}: status request {} refused: {}", id(), asked, s.text());
            refusedAsk(recovering, askedIn);
            return;
        }
        answerAbout(recovering, askedIn, s);
    }

    /** An answer of the current recovery's, in the instrument asked about, that is not a refusal. */
    private void answerAbout(final RfqRecovery recovering, final int askedIn, final QuoteStatusEvent s) {
        final QuoteId quote = s.quote();
        final Response byItsQuote = quote == null ? null : byQuote.get(quote.value());
        if (byItsQuote != null) {
            // About a quote of its own: only a 0 decides, keeping it (1). Any other waits for the end of the wait.
            if (isHeld(byItsQuote) && s.status() == QuoteStatusEvent.Status.ACCEPTED) {
                recovering.settle(byItsQuote.key);
                quotesRecovered.incrementAndGet();
                invitationsRecovered.incrementAndGet();
                LOG.debug("Agent {}: quote {} reported live after the reconnect; kept", id(), quote);
            }
            return;
        }
        final QuoteReqId req = s.request();
        final Response invitation = req == null ? null : find(req, s.instrument());
        if (invitation == null) {
            if (s.status() == QuoteStatusEvent.Status.QUOTE_NOT_FOUND) {
                // Nothing of its is open in the instrument.
                notReportedIn(recovering, askedIn);
            }
            return;
        }
        if (!recovering.isHeld(invitation.key)) {
            // Settled already, or an invitation since the reconnect: not an item.
            return;
        }
        settle(recovering, invitation, s.status());
    }

    /** Everything the recovery holds unsettled in the instrument, settled as not reported. */
    private void notReportedIn(final RfqRecovery recovering, final int instrument) {
        for (final String key : recovering.unsettledIn(instrument)) {
            notReported(recovering, key);
        }
    }

    /** What an answer about an invitation the recovery holds decides of it (R-18's cases). */
    private void settle(final RfqRecovery recovering, final Response invitation,
                        final QuoteStatusEvent.Status status) {
        final String key = invitation.key;
        switch (status) {
            // R-18 case 4: taken up at the end of the wait, unless a quote of its is reported live first.
            case ACCEPTED -> recovering.noteOpen(key);
            // Case 2: the requester passed; ended, the invitation counted neither way, a live quote lost.
            case PASS -> {
                if (invitation.live() != null) {
                    quotesLost.incrementAndGet();
                }
                end(invitation);
            }
            // Case 3: the request is over, and its quotes with it.
            case CANCELED_ALL, REMOVED_FROM_MARKET, EXPIRED -> {
                invitationsLost.incrementAndGet();
                if (invitation.live() != null) {
                    quotesLost.incrementAndGet();
                }
                end(invitation);
            }
            case QUOTE_NOT_FOUND -> notReported(recovering, key);
            default -> {
                // Decides nothing.
            }
        }
    }

    /** The wait is over: what no answer settled is settled as not reported, and the recovery ends. */
    private void endRecovery(final long now) {
        final RfqRecovery recovering = recovery;
        if (recovering == null || now < recovering.endsAt()) {
            // An earlier recovery's wakeup, or none running.
            return;
        }
        for (final String key : recovering.unsettled()) {
            notReported(recovering, key);
        }
        recovery = null;
    }

    /**
     * Not settled by an answer: taken up and answered again if the
     * invitation was reported open (4), and otherwise ended, its live
     * quote withdrawn (5); kept, for the next recovery, if the withdrawal
     * is refused.
     */
    private void notReported(final RfqRecovery recovering, final String key) {
        final Response r = byRequest.get(key);
        if (r == null) {
            return;
        }
        final Sent live = r.live();
        if (recovering.reportedOpen(key)) {
            recovering.settle(key);
            invitationsRecovered.incrementAndGet();
            if (live != null) {
                // The venue withdrew it at the disconnect.
                quotesLost.incrementAndGet();
            }
            if (r.quotes.isEmpty()) {
                // Waiting for its first quote at the drop: quoted at its time, or at once if that has passed.
                if (r.dueToQuote && r.quoteAt <= kernel().currentTime()) {
                    quote(r);
                }
                return;
            }
            for (final Sent s : r.quotes) {
                s.gone = true;
                s.withdrawn = false;
            }
            LOG.debug("Agent {}: invitation {} reported open, its quote not; answering it again", id(), r.request);
            r.reanswer = true;
            scheduleQuote(r);
            return;
        }
        if (live != null) {
            // A quote the venue may still hold must not be hit at a stale price.
            if (!withdrawQuote(r.request, live.quote, r.instrument)) {
                // Refused (the session down again, say): kept, its quote still taken as live, and settled here,
                // so the next recovery asks about it; counted neither way until then.
                recovering.settle(key);
                LOG.debug("Agent {}: withdrawal of quote {} refused after the reconnect; keeping invitation {}",
                        id(), live.quote, r.request);
                return;
            }
            withdrawn.incrementAndGet();
            quotesLost.incrementAndGet();
        }
        invitationsLost.incrementAndGet();
        LOG.debug("Agent {}: invitation {} not reported open after the reconnect; ending it", id(), r.request);
        end(r);
    }

    /** The market will not say: as before T-0131, withdraw its live quote, and end the invitation, lost. */
    private void refusedAsk(final RfqRecovery recovering, final int instrument) {
        for (final String key : recovering.unsettledIn(instrument)) {
            final Response r = byRequest.get(key);
            if (r == null) {
                continue;
            }
            recovering.forget(key);
            final Sent live = r.live();
            invitationsLost.incrementAndGet();
            if (live != null) {
                quotesLost.incrementAndGet();
                if (withdrawQuote(r.request, live.quote, r.instrument)) {
                    withdrawn.incrementAndGet();
                }
            }
            end(r);
        }
    }

    /** One invitation the dealer is answering. */
    private static final class Response {
        private final QuoteReqId request;
        /** The request's id and the line's instrument: a list invited whole shares one id (T-0119). */
        private final String key;
        /** The list it is a line of, or null (F-003 R-26). */
        private final @Nullable String list;
        private final int instrument;
        /** The requester's side; null for a two-way request (T-0124). */
        private final @Nullable Side side;
        private final long size;
        private final long invitedAt;
        private final List<Sent> quotes = new ArrayList<>(2);
        private boolean dueToQuote = true;
        /** When it is due to be quoted, in simulated time. */
        private long quoteAt;
        /** Due to be quoted again after a reconnect, its earlier quote gone: the quote is a revision. */
        private boolean reanswer;
        /** When the invitation's window ends, in simulated time; {@link #NO_CLOSE} where it gave none (T-0129). */
        private long closeAt = NO_CLOSE;
        /** The market has refused a quote of this request's: it is not revised again. */
        private boolean revisionsRefused;
        /** A counter on its quote, while unanswered, or accepted and not yet filled (T-0121). */
        private @Nullable Counter counter;
        /** Countered and unanswered at a reconnect: not revised again, only withdrawn (T-0121). */
        private boolean noRevisions;
        /** The quote it last declined a counter on, until a refusal of the decline or a new quote (T-0121). */
        private @Nullable QuoteId declined;

        private Response(final QuoteReqId requestArg, final String keyArg, final @Nullable String listArg,
                         final int instrumentArg, final @Nullable Side sideArg, final long sizeArg,
                         final long invitedAtArg) {
            this.request = requestArg;
            this.key = keyArg;
            this.list = listArg;
            this.instrument = instrumentArg;
            this.side = sideArg;
            this.size = sizeArg;
            this.invitedAt = invitedAtArg;
        }

        private void add(final QuoteId quote, final Priced price) {
            quotes.add(new Sent(quote, price));
            declined = null;
        }

        /** The quote it means to be live: the latest neither refused nor withdrawn, nor gone at a reconnect. */
        private @Nullable Sent live() {
            for (int k = quotes.size() - 1; k >= 0; k--) {
                final Sent s = quotes.get(k);
                if (s.gone || s.expired) {
                    return null;
                }
                if (!s.refused && !s.withdrawn) {
                    return s;
                }
                if (s.withdrawn) {
                    return null;
                }
            }
            return null;
        }

        private @Nullable Sent find(final QuoteId quote) {
            for (final Sent s : quotes) {
                if (s.quote.equals(quote)) {
                    return s;
                }
            }
            return null;
        }
    }

    /** A requester's counter on one of its quotes (T-0121, F-005 R-22). */
    private static final class Counter {
        private final Sent sent;
        private final String responseId;
        private final long priceTicks;
        /** The side the counter trades: the requester's. */
        private final Side side;
        private final long size;
        private boolean answered;
        private boolean accepted;

        private Counter(final Sent sentArg, final String responseIdArg, final long priceTicksArg,
                        final Side sideArg, final long sizeArg) {
            this.sent = sentArg;
            this.responseId = responseIdArg;
            this.priceTicks = priceTicksArg;
            this.side = sideArg;
            this.size = sizeArg;
        }
    }

    /** One quote sent for an invitation. */
    private static final class Sent {
        private final QuoteId quote;
        private final Priced price;
        private boolean withdrawn;
        private boolean refused;
        /** The market said it expired, its life past (T-0129): never live again. */
        private boolean expired;
        /** Not reported live after a reconnect: the venue no longer holds it, and nothing is owed for it. */
        private boolean gone;

        private Sent(final QuoteId quoteArg, final Priced priceArg) {
            this.quote = quoteArg;
            this.price = priceArg;
        }
    }

    /**
     * A quote's prices, in ticks: one side's, the other {@link
     * RfqEvent#NO_PRICE}, or both on a two-way quote (T-0124).
     */
    private record Priced(long bid, long offer, double halfSpread, double multiplier) {

        /**
         * Prices not drawn from its half spread (a re-quote at a counter's
         * limit, T-0121): no half spread to learn from a price by (T-0123).
         */
        Priced(final long bidArg, final long offerArg) {
            this(bidArg, offerArg, Double.NaN, Double.NaN);
        }

        /** How far either side has moved from {@code before}'s, in ticks. */
        double movedFrom(final Priced before) {
            double moved = 0.0;
            if (bid != RfqEvent.NO_PRICE && before.bid != RfqEvent.NO_PRICE) {
                moved = Math.abs(bid - before.bid);
            }
            if (offer != RfqEvent.NO_PRICE && before.offer != RfqEvent.NO_PRICE) {
                moved = Math.max(moved, (double) Math.abs(offer - before.offer));
            }
            return moved;
        }
    }

    /**
     * A two-way quote's prices (T-0124, F-005 R-21).
     *
     * @param bidTicks   the bid, at least 1
     * @param offerTicks the offer, above the bid
     */
    public record TwoWayPrice(long bidTicks, long offerTicks) { }

    /**
     * The dealer's settings, the same for all its instruments.
     *
     * @param sizePremium         share of the half spread added per reference size beyond the first
     * @param passProbability     chance it passes on an invitation it could answer
     * @param responseTimeNanos   mean of the exponential delay before it quotes
     * @param learningRate        share by which a win widens, and a loss narrows, its spread; 0 is none
     * @param spreadMultiplierMin the narrowest its spread multiplier goes
     * @param spreadMultiplierMax the widest
     * @param requestTimeoutNanos after how long an invitation the market has not ended is forgotten
     * @param statusWaitNanos     after a reconnect of order entry, how long it listens to the answers to its
     *                            status requests before ending what was not reported open (F-005 R-18)
     * @param listPassProbability chance it passes on a list's line it could answer (T-0119)
     * @param listResponseTimeNanos mean of the exponential delay before it quotes a list's line
     * @param quotesTwoWay        whether it quotes a two-way invitation (T-0124, F-005 R-21); else it declines one
     * @param twoWayPremium       how much wider each side of a two-way quote is than its one-way quote, as a share
     *                            of the half spread; 0 or more
     * @param counterRequoteProbability chance it re-quotes at its limit a counter it does not accept (T-0121,
     *                            F-005 R-22), rather than declining it; 0 to 1
     * @param coverWeight         share of the learning rate by which being the cover narrows its spread (T-0123,
     *                            F-005 R-23); 0 to 1, 1 a cover as any loss
     * @param priceWeight         share of the way a loss with the price traded moves its multiplier towards the
     *                            one that would have won (T-0123); 0 to 1, 0 the price unused
     * @param quoteLifeNanos      how long its quotes are good after the invitation's window ends, or after the
     *                            quote where it gave none (T-0129, F-005 R-24); 0 for no {@code ValidUntilTime}
     * @param listQuoteLifeNanos  the same for a list's line
     */
    public record Settings(double sizePremium, double passProbability, long responseTimeNanos, double learningRate,
                           double spreadMultiplierMin, double spreadMultiplierMax, long requestTimeoutNanos,
                           long statusWaitNanos, double listPassProbability, long listResponseTimeNanos,
                           boolean quotesTwoWay, double twoWayPremium, double counterRequoteProbability,
                           double coverWeight, double priceWeight, long quoteLifeNanos, long listQuoteLifeNanos) {

        /** {@code cover_weight} when none is given: a cover is a loss as any other (T-0123). */
        public static final double DEFAULT_COVER_WEIGHT = 1.0;
        /** {@code price_weight} when none is given: a price is not used (T-0123). */
        public static final double DEFAULT_PRICE_WEIGHT = 0.0;

        /** {@code counter_requote_probability} when none is given. */
        public static final double DEFAULT_COUNTER_REQUOTE_PROBABILITY = 0.5;

        /**
         * Settings without a quote life (T-0123's fields).
         *
         * @param sizePremiumArg               share of the half spread added per reference size beyond the first
         * @param passProbabilityArg           chance it passes on an invitation it could answer
         * @param responseTimeNanosArg         mean of the exponential delay before it quotes
         * @param learningRateArg              share by which a win widens, and a loss narrows, its spread
         * @param spreadMultiplierMinArg       the narrowest its spread multiplier goes
         * @param spreadMultiplierMaxArg       the widest
         * @param requestTimeoutNanosArg       after how long an invitation the market has not ended is forgotten
         * @param statusWaitNanosArg           how long it waits for status answers after a reconnect
         * @param listPassProbabilityArg       chance it passes on a list's line it could answer
         * @param listResponseTimeNanosArg     mean of the exponential delay before it quotes a list's line
         * @param quotesTwoWayArg              whether it quotes a two-way invitation
         * @param twoWayPremiumArg             how much wider a two-way quote's sides are, as a share of the half spread
         * @param counterRequoteProbabilityArg chance it re-quotes at its limit a counter it does not accept
         * @param coverWeightArg               share of the learning rate by which being the cover narrows its spread
         * @param priceWeightArg               share of the way a loss with the price traded moves its multiplier
         */
        public Settings(final double sizePremiumArg, final double passProbabilityArg, final long responseTimeNanosArg,
                        final double learningRateArg, final double spreadMultiplierMinArg,
                        final double spreadMultiplierMaxArg, final long requestTimeoutNanosArg,
                        final long statusWaitNanosArg, final double listPassProbabilityArg,
                        final long listResponseTimeNanosArg, final boolean quotesTwoWayArg,
                        final double twoWayPremiumArg, final double counterRequoteProbabilityArg,
                        final double coverWeightArg, final double priceWeightArg) {
            this(sizePremiumArg, passProbabilityArg, responseTimeNanosArg, learningRateArg, spreadMultiplierMinArg,
                    spreadMultiplierMaxArg, requestTimeoutNanosArg, statusWaitNanosArg, listPassProbabilityArg,
                    listResponseTimeNanosArg, quotesTwoWayArg, twoWayPremiumArg, counterRequoteProbabilityArg,
                    coverWeightArg, priceWeightArg, 0L, 0L);
        }

        /**
         * Settings that learn from a loss as T-0087 did (T-0121's fields): the defaults.
         *
         * @param sizePremiumArg               share of the half spread added per reference size beyond the first
         * @param passProbabilityArg           chance it passes on an invitation it could answer
         * @param responseTimeNanosArg         mean of the exponential delay before it quotes
         * @param learningRateArg              share by which a win widens, and a loss narrows, its spread
         * @param spreadMultiplierMinArg       the narrowest its spread multiplier goes
         * @param spreadMultiplierMaxArg       the widest
         * @param requestTimeoutNanosArg       after how long an invitation the market has not ended is forgotten
         * @param statusWaitNanosArg           how long it waits for status answers after a reconnect
         * @param listPassProbabilityArg       chance it passes on a list's line it could answer
         * @param listResponseTimeNanosArg     mean of the exponential delay before it quotes a list's line
         * @param quotesTwoWayArg              whether it quotes a two-way invitation
         * @param twoWayPremiumArg             how much wider a two-way quote's sides are, as a share of the half spread
         * @param counterRequoteProbabilityArg chance it re-quotes at its limit a counter it does not accept
         */
        public Settings(final double sizePremiumArg, final double passProbabilityArg, final long responseTimeNanosArg,
                        final double learningRateArg, final double spreadMultiplierMinArg,
                        final double spreadMultiplierMaxArg, final long requestTimeoutNanosArg,
                        final long statusWaitNanosArg, final double listPassProbabilityArg,
                        final long listResponseTimeNanosArg, final boolean quotesTwoWayArg,
                        final double twoWayPremiumArg, final double counterRequoteProbabilityArg) {
            this(sizePremiumArg, passProbabilityArg, responseTimeNanosArg, learningRateArg, spreadMultiplierMinArg,
                    spreadMultiplierMaxArg, requestTimeoutNanosArg, statusWaitNanosArg, listPassProbabilityArg,
                    listResponseTimeNanosArg, quotesTwoWayArg, twoWayPremiumArg, counterRequoteProbabilityArg,
                    DEFAULT_COVER_WEIGHT, DEFAULT_PRICE_WEIGHT);
        }

        /**
         * Settings without counters' re-quote chance (T-0124's fields): the default.
         *
         * @param sizePremiumArg           share of the half spread added per reference size beyond the first
         * @param passProbabilityArg       chance it passes on an invitation it could answer
         * @param responseTimeNanosArg     mean of the exponential delay before it quotes
         * @param learningRateArg          share by which a win widens, and a loss narrows, its spread
         * @param spreadMultiplierMinArg   the narrowest its spread multiplier goes
         * @param spreadMultiplierMaxArg   the widest
         * @param requestTimeoutNanosArg   after how long an invitation the market has not ended is forgotten
         * @param statusWaitNanosArg       how long it waits for status answers after a reconnect
         * @param listPassProbabilityArg   chance it passes on a list's line it could answer
         * @param listResponseTimeNanosArg mean of the exponential delay before it quotes a list's line
         * @param quotesTwoWayArg          whether it quotes a two-way invitation
         * @param twoWayPremiumArg         how much wider a two-way quote's sides are, as a share of the half spread
         */
        public Settings(final double sizePremiumArg, final double passProbabilityArg, final long responseTimeNanosArg,
                        final double learningRateArg, final double spreadMultiplierMinArg,
                        final double spreadMultiplierMaxArg, final long requestTimeoutNanosArg,
                        final long statusWaitNanosArg, final double listPassProbabilityArg,
                        final long listResponseTimeNanosArg, final boolean quotesTwoWayArg,
                        final double twoWayPremiumArg) {
            this(sizePremiumArg, passProbabilityArg, responseTimeNanosArg, learningRateArg, spreadMultiplierMinArg,
                    spreadMultiplierMaxArg, requestTimeoutNanosArg, statusWaitNanosArg, listPassProbabilityArg,
                    listResponseTimeNanosArg, quotesTwoWayArg, twoWayPremiumArg,
                    DEFAULT_COUNTER_REQUOTE_PROBABILITY);
        }

        /**
         * Settings that decline two-way invitations (T-0119's fields).
         *
         * @param sizePremiumArg           share of the half spread added per reference size beyond the first
         * @param passProbabilityArg       chance it passes on an invitation it could answer
         * @param responseTimeNanosArg     mean of the exponential delay before it quotes
         * @param learningRateArg          share by which a win widens, and a loss narrows, its spread
         * @param spreadMultiplierMinArg   the narrowest its spread multiplier goes
         * @param spreadMultiplierMaxArg   the widest
         * @param requestTimeoutNanosArg   after how long an invitation the market has not ended is forgotten
         * @param statusWaitNanosArg       how long it waits for status answers after a reconnect
         * @param listPassProbabilityArg   chance it passes on a list's line it could answer
         * @param listResponseTimeNanosArg mean of the exponential delay before it quotes a list's line
         */
        public Settings(final double sizePremiumArg, final double passProbabilityArg, final long responseTimeNanosArg,
                        final double learningRateArg, final double spreadMultiplierMinArg,
                        final double spreadMultiplierMaxArg, final long requestTimeoutNanosArg,
                        final long statusWaitNanosArg, final double listPassProbabilityArg,
                        final long listResponseTimeNanosArg) {
            this(sizePremiumArg, passProbabilityArg, responseTimeNanosArg, learningRateArg, spreadMultiplierMinArg,
                    spreadMultiplierMaxArg, requestTimeoutNanosArg, statusWaitNanosArg, listPassProbabilityArg,
                    listResponseTimeNanosArg, false, 0.0);
        }

        /**
         * Settings that answer a list's lines as single requests (T-0087's fields).
         *
         * @param sizePremiumArg         share of the half spread added per reference size beyond the first
         * @param passProbabilityArg     chance it passes on an invitation it could answer
         * @param responseTimeNanosArg   mean of the exponential delay before it quotes
         * @param learningRateArg        share by which a win widens, and a loss narrows, its spread
         * @param spreadMultiplierMinArg the narrowest its spread multiplier goes
         * @param spreadMultiplierMaxArg the widest
         * @param requestTimeoutNanosArg after how long an invitation the market has not ended is forgotten
         * @param statusWaitNanosArg     how long it waits for status answers after a reconnect
         */
        public Settings(final double sizePremiumArg, final double passProbabilityArg, final long responseTimeNanosArg,
                        final double learningRateArg, final double spreadMultiplierMinArg,
                        final double spreadMultiplierMaxArg, final long requestTimeoutNanosArg,
                        final long statusWaitNanosArg) {
            this(sizePremiumArg, passProbabilityArg, responseTimeNanosArg, learningRateArg, spreadMultiplierMinArg,
                    spreadMultiplierMaxArg, requestTimeoutNanosArg, statusWaitNanosArg, passProbabilityArg,
                    responseTimeNanosArg);
        }

        /**
         * Checks the settings, in the order of the components.
         *
         * @param sizePremium               zero or positive, finite
         * @param passProbability           0 to 1
         * @param responseTimeNanos         positive
         * @param learningRate              0 to 1
         * @param spreadMultiplierMin       above 0, at most 1
         * @param spreadMultiplierMax       at least 1, finite
         * @param requestTimeoutNanos       positive
         * @param statusWaitNanos           positive, shorter than {@code requestTimeoutNanos}
         * @param listPassProbability       0 to 1
         * @param listResponseTimeNanos     positive
         * @param quotesTwoWay              whether it quotes a two-way invitation
         * @param twoWayPremium             zero or positive, finite
         * @param counterRequoteProbability 0 to 1
         * @param coverWeight               0 to 1
         * @param priceWeight               0 to 1
         * @param quoteLifeNanos            not negative
         * @param listQuoteLifeNanos        not negative
         * @throws IllegalArgumentException naming the first setting out of range
         */
        public Settings {
            requireZeroOrPositive("sizePremium", sizePremium);
            requireShare("passProbability", passProbability);
            requireShare("learningRate", learningRate);
            if (!(spreadMultiplierMin > 0.0 && spreadMultiplierMin <= 1.0 && spreadMultiplierMax >= 1.0)
                    || Double.isInfinite(spreadMultiplierMax)) {
                throw new IllegalArgumentException("the spread multiplier's bounds must hold 1, the lower above 0");
            }
            if (responseTimeNanos <= 0L || requestTimeoutNanos <= 0L) {
                throw new IllegalArgumentException("responseTime and requestTimeout must be positive");
            }
            if (statusWaitNanos <= 0L || statusWaitNanos >= requestTimeoutNanos) {
                throw new IllegalArgumentException("statusWait must be positive and shorter than requestTimeout");
            }
            requireShare("listPassProbability", listPassProbability);
            if (listResponseTimeNanos <= 0L) {
                throw new IllegalArgumentException("listResponseTime must be positive");
            }
            requireZeroOrPositive("twoWayPremium", twoWayPremium);
            requireShare("counterRequoteProbability", counterRequoteProbability);
            requireShare("coverWeight", coverWeight);
            requireShare("priceWeight", priceWeight);
            if (quoteLifeNanos < 0L || listQuoteLifeNanos < 0L) {
                throw new IllegalArgumentException("quoteLifeNanos and listQuoteLifeNanos must not be negative");
            }
        }

        /** A share or a probability: from 0 to 1. */
        private static void requireShare(final String name, final double value) {
            if (!(value >= 0.0 && value <= 1.0)) {
                throw new IllegalArgumentException(name + " must be 0 to 1, was: " + value);
            }
        }

        /** Zero or positive, and finite. */
        private static void requireZeroOrPositive(final String name, final double value) {
            if (!(value >= 0.0) || Double.isInfinite(value)) {
                throw new IllegalArgumentException(name + " must be zero or positive, was: " + value);
            }
        }
    }

    /**
     * A dealer's settings for one instrument, in ticks.
     *
     * @param value                 the value's process and the dealer's observation noise
     * @param halfSpreadTicks       distance from its estimate to its quote, for a request of {@code referenceSize}
     * @param referenceSize         the size the half spread is for, and the size taken when a request hides its own
     * @param inventoryLimit        position past which it does not trade
     * @param skewLotSize           position that earns {@code skewTicksPerLot} of skew
     * @param skewTicksPerLot       skew per lot
     * @param maxSkewTicks          cap on the skew
     * @param requoteThresholdTicks how far its price must move before it revises a live quote
     * @param counterMinEdgeTicks   the least distance from its estimate, shifted by its skew, at which it accepts a
     *                              counter (T-0121, F-005 R-22); 0 or more, or {@code NaN}: it declines every counter
     */
    public record Parameters(ValueModel value, double halfSpreadTicks, long referenceSize, long inventoryLimit,
                             long skewLotSize, double skewTicksPerLot, double maxSkewTicks,
                             double requoteThresholdTicks, double counterMinEdgeTicks) {

        /**
         * Settings that decline every counter (T-0124's fields).
         *
         * @param valueArg                 the value's process and the dealer's observation noise
         * @param halfSpreadTicksArg       distance from its estimate to its quote, at {@code referenceSizeArg}
         * @param referenceSizeArg         the size the half spread is for
         * @param inventoryLimitArg        position past which it does not trade
         * @param skewLotSizeArg           position that earns {@code skewTicksPerLotArg} of skew
         * @param skewTicksPerLotArg       skew per lot
         * @param maxSkewTicksArg          cap on the skew
         * @param requoteThresholdTicksArg how far its price must move before it revises a live quote
         */
        public Parameters(final ValueModel valueArg, final double halfSpreadTicksArg, final long referenceSizeArg,
                          final long inventoryLimitArg, final long skewLotSizeArg, final double skewTicksPerLotArg,
                          final double maxSkewTicksArg, final double requoteThresholdTicksArg) {
            this(valueArg, halfSpreadTicksArg, referenceSizeArg, inventoryLimitArg, skewLotSizeArg,
                    skewTicksPerLotArg, maxSkewTicksArg, requoteThresholdTicksArg, Double.NaN);
        }

        /**
         * Checks the settings.
         *
         * @param value                 the value's process and the dealer's observation noise
         * @param halfSpreadTicks       positive, finite
         * @param referenceSize         positive
         * @param inventoryLimit        at least {@code referenceSize}
         * @param skewLotSize           positive
         * @param skewTicksPerLot       zero or positive
         * @param maxSkewTicks          zero or positive
         * @param requoteThresholdTicks positive
         * @param counterMinEdgeTicks   zero or positive and finite, or {@code NaN}
         * @throws IllegalArgumentException if a setting is out of range
         */
        public Parameters {
            Objects.requireNonNull(value, "value");
            if (!(halfSpreadTicks > 0.0) || Double.isInfinite(halfSpreadTicks)) {
                throw new IllegalArgumentException("halfSpreadTicks must be positive, was: " + halfSpreadTicks);
            }
            if (referenceSize <= 0L || inventoryLimit < referenceSize || skewLotSize <= 0L) {
                throw new IllegalArgumentException(
                        "referenceSize and skewLotSize must be positive, and inventoryLimit at least referenceSize");
            }
            if (!(skewTicksPerLot >= 0.0) || !(maxSkewTicks >= 0.0) || !(requoteThresholdTicks > 0.0)) {
                throw new IllegalArgumentException(
                        "skewTicksPerLot and maxSkewTicks must be zero or positive, requoteThresholdTicks positive");
            }
            if (!Double.isNaN(counterMinEdgeTicks) && (!(counterMinEdgeTicks >= 0.0)
                    || Double.isInfinite(counterMinEdgeTicks))) {
                throw new IllegalArgumentException("counterMinEdgeTicks must be zero or positive, or NaN, was: "
                        + counterMinEdgeTicks);
            }
        }
    }
}
