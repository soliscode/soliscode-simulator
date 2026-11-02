package com.soliscode.simulator.agents.core;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Random;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.BusinessRejectEvent;
import com.soliscode.simulator.agent.api.ClOrdId;
import com.soliscode.simulator.agent.api.MarketConnector;
import com.soliscode.simulator.agent.api.PrivateSignal;
import com.soliscode.simulator.agent.api.QuoteId;
import com.soliscode.simulator.agent.api.QuoteReqId;
import com.soliscode.simulator.agent.api.QuoteRequestEvent;
import com.soliscode.simulator.agent.api.QuoteResponseEvent;
import com.soliscode.simulator.agent.api.QuoteStatusEvent;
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
 * a loss narrows it, at its learning rate. It does not hedge, reads no
 * market data and acts on no trading phase.
 */
public class RfqDealerAgent extends TradingAgent {

    static final String QUOTE_TAG_PREFIX = "rfq-quote:";
    static final String SWEEP_TAG = "rfq-sweep";
    /** Simulated time between sweeps for invitations the market has not ended. */
    static final long SWEEP_INTERVAL_NANOS = 10_000_000_000L;

    private static final Logger LOG = LoggerFactory.getLogger(RfqDealerAgent.class);
    private static final double NANOS_PER_SECOND = 1_000_000_000.0;

    private final Random rng;
    private final Settings settings;
    private final Parameters[] parameters;
    private final ValueEstimates values;
    private final double[] spreadMultiplier;
    private final Map<String, Response> byRequest = new HashMap<>();
    private final Map<String, Response> byQuote = new HashMap<>();

    private long invited;
    private long quoted;
    private long passed;
    private long declined;
    private long revised;
    private long withdrawn;
    private long won;
    private long lost;
    private long endedWithoutOutcome;
    private long quotesRefused;
    private long forgotten;

    /**
     * A dealer in several instruments, each with its own settings.
     *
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
        this.spreadMultiplier = new double[n];
        Arrays.fill(spreadMultiplier, 1.0);
    }

    // ---- counts -------------------------------------------------------------

    /** Invitations in instruments it trades. */
    public final long invited() {
        return invited;
    }

    /** Invitations it quoted. */
    public final long quoted() {
        return quoted;
    }

    /** Invitations it passed on by its own appetite: at random, or for its limit. */
    public final long passed() {
        return passed;
    }

    /** Invitations it declined at once: two-way, indicative, or in an instrument it does not trade. */
    public final long declined() {
        return declined;
    }

    /** Revisions of a live quote. */
    public final long revised() {
        return revised;
    }

    /** Quotes it withdrew. */
    public final long withdrawn() {
        return withdrawn;
    }

    /** Requests it won: its quote traded. */
    public final long won() {
        return won;
    }

    /** Requests it lost: done away, or covered, with a quote of its live. */
    public final long lost() {
        return lost;
    }

    /** Requests that ended without an outcome for it: expired, passed by the requester, removed. */
    public final long endedWithoutOutcome() {
        return endedWithoutOutcome;
    }

    /** Quotes the market refused. */
    public final long quotesRefused() {
        return quotesRefused;
    }

    /** Invitations forgotten after its timeout. */
    public final long forgotten() {
        return forgotten;
    }

    /** Invitations held: waiting to be quoted, or quoted and not ended. */
    public final int openResponses() {
        return byRequest.size();
    }

    /** Its spread multiplier in the instrument, which starts at 1. */
    public final double spreadMultiplier(final int instrument) {
        return spreadMultiplier[instrument];
    }

    /** Its estimate of the instrument's value, in ticks. */
    public final double estimate(final int instrument) {
        return values.estimate(instrument);
    }

    /**
     * The price it would quote now, in ticks, to a requester on {@code
     * requesterSide} for {@code quantity}: an offer to a buyer, a bid to a seller.
     */
    public final long priceFor(final int instrument, final Side requesterSide, final long quantity) {
        final Parameters p = parameters[instrument];
        final double sizeRatio = (double) quantity / p.referenceSize();
        final double halfSpread = p.halfSpreadTicks()
                * (1.0 + settings.sizePremium() * Math.max(0.0, sizeRatio - 1.0)) * spreadMultiplier[instrument];
        final long position = position(instrument);
        final double skew = Math.signum((double) position)
                * Math.min(p.maxSkewTicks(), Math.abs((double) position) / p.skewLotSize() * p.skewTicksPerLot());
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
            if (r != null && r.dueToQuote) {
                quote(r);
            }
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
            case QuoteStatusEvent s -> onQuoteStatus(s);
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
            won++;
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
        final Response byItsQuote = byQuote.get(ref);
        if (byItsQuote != null) {
            refused(byItsQuote, new QuoteId(ref));
            return;
        }
        final Response byItsRequest = byRequest.get(ref);
        if (byItsRequest != null) {
            end(byItsRequest);
        }
    }

    /**
     * After a drop of either session it cannot know which quotes the
     * market withdrew while it was away: it withdraws each live one, takes
     * whatever answer comes, and forgets every invitation.
     */
    @Override
    protected void onReconnected() {
        super.onReconnected();
        for (final Response r : new ArrayList<>(byRequest.values())) {
            final Sent live = r.live();
            if (live != null) {
                withdrawQuote(r.request, live.quote, r.instrument);
            }
            end(r);
        }
    }

    @Override
    public void onStop(final StopContext ctx) {
        super.onStop(ctx);
        for (final Response r : byRequest.values()) {
            final Sent live = r.live();
            if (live != null && withdrawQuote(r.request, live.quote, r.instrument)) {
                live.withdrawn = true;
                withdrawn++;
            }
        }
    }

    // ---- internals ----------------------------------------------------------

    private void onInvitation(final QuoteRequestEvent q) {
        final String key = q.request().value();
        if (byRequest.containsKey(key)) {
            return;
        }
        final int i = indexOf(q.instrument());
        final Side requesterSide = q.side();
        if (i < 0 || requesterSide == null || !q.tradeable()) {
            declined++;
            declineRequest(q.request(), q.instrument());
            return;
        }
        invited++;
        final long quantity = q.quantity() > 0L ? q.quantity() : parameters[i].referenceSize();
        if (values.observations(i) == 0L || rng.nextDouble() < settings.passProbability()
                || wouldBreach(i, requesterSide, quantity)) {
            passed++;
            declineRequest(q.request(), q.instrument());
            return;
        }
        final Response r = new Response(q.request(), i, requesterSide, quantity, kernel().currentTime());
        byRequest.put(key, r);
        final double seconds = -Math.log(1.0 - rng.nextDouble()) * settings.responseTimeNanos() / NANOS_PER_SECOND;
        kernel().scheduleWakeup(Math.max(1L, (long) (seconds * NANOS_PER_SECOND)), QUOTE_TAG_PREFIX + key);
    }

    private void quote(final Response r) {
        r.dueToQuote = false;
        if (wouldBreach(r.instrument, r.side, r.size)) {
            passed++;
            declineRequest(r.request, instrument(r.instrument));
            end(r);
            return;
        }
        final long price = priceFor(r.instrument, r.side, r.size);
        final QuoteId id = sendQuote(r.request, r.instrument, r.side, price, r.size);
        if (id == null) {
            end(r);
            return;
        }
        quoted++;
        r.add(id, price);
        byQuote.put(id.value(), r);
    }

    /** At a new observation of the value: revise each live quote it moves far enough, withdraw one now too large. */
    private void reprice(final int instrument) {
        for (final Response r : new ArrayList<>(byRequest.values())) {
            if (r.instrument != instrument) {
                continue;
            }
            final Sent live = r.live();
            if (live == null) {
                continue;
            }
            if (wouldBreach(instrument, r.side, r.size)) {
                if (withdrawQuote(r.request, live.quote, r.instrument)) {
                    live.withdrawn = true;
                    withdrawn++;
                }
                continue;
            }
            if (r.revisionsRefused) {
                // The market has refused a revision: quoting has closed, or it takes none. Ask no more.
                continue;
            }
            final long price = priceFor(instrument, r.side, r.size);
            if (Math.abs(price - live.price) >= parameters[instrument].requoteThresholdTicks()) {
                final QuoteId id = sendQuote(r.request, instrument, r.side, price, r.size);
                if (id != null) {
                    revised++;
                    r.add(id, price);
                    byQuote.put(id.value(), r);
                }
            }
        }
    }

    private void onQuoteStatus(final QuoteStatusEvent s) {
        final QuoteId quote = s.quote();
        final Response r = quote == null ? null : byQuote.get(quote.value());
        if (r == null) {
            return;
        }
        switch (s.status()) {
            case REJECTED -> refused(r, quote);
            case REMOVED_FROM_MARKET -> {
                final Sent live = r.live();
                // Only for its latest live quote: a quote it has since revised is removed as a matter of course.
                if (live != null && live.quote.equals(quote)) {
                    endedWithoutOutcome++;
                    end(r);
                }
            }
            case EXPIRED -> {
                endedWithoutOutcome++;
                end(r);
            }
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

    /** A quote of its refused: the one before it, if live, is live again; with none, its part is over. */
    private void refused(final Response r, final QuoteId quote) {
        quotesRefused++;
        final Sent s = r.find(quote);
        if (s != null) {
            s.refused = true;
        }
        r.revisionsRefused = true;
        if (r.live() == null) {
            endedWithoutOutcome++;
            end(r);
        }
    }

    private void onOutcome(final QuoteResponseEvent a) {
        final QuoteId quote = a.quote();
        final Response r = quote == null ? null : byQuote.get(quote.value());
        if (r == null) {
            // A request it was invited to and had not quoted: its quote, when it comes, is refused.
            return;
        }
        switch (a.responseType()) {
            case DONE_AWAY, COVER -> {
                if (r.live() != null) {
                    lost++;
                    learn(r.instrument, false);
                } else {
                    endedWithoutOutcome++;
                }
            }
            default -> endedWithoutOutcome++;
        }
        end(r);
    }

    private void learn(final int instrument, final boolean win) {
        final double rate = settings.learningRate();
        if (rate <= 0.0) {
            return;
        }
        final double next = spreadMultiplier[instrument] * (win ? 1.0 + rate : 1.0 - rate);
        spreadMultiplier[instrument] = Math.max(settings.spreadMultiplierMin(),
                Math.min(settings.spreadMultiplierMax(), next));
    }

    /** Whether trading {@code quantity} with a requester on {@code requesterSide} takes it past its limit. */
    private boolean wouldBreach(final int instrument, final Side requesterSide, final long quantity) {
        final long after = position(instrument) + (requesterSide == Side.BUY ? -quantity : quantity);
        return Math.abs(after) > parameters[instrument].inventoryLimit();
    }

    private void forgetStale(final long now) {
        for (final Response r : new ArrayList<>(byRequest.values())) {
            if (now - r.invitedAt > settings.requestTimeoutNanos()) {
                forgotten++;
                LOG.warn("Agent {}: invitation {} not ended by the market after {} ms; forgetting it", id(),
                        r.request, settings.requestTimeoutNanos() / 1_000_000L);
                end(r);
            }
        }
    }

    /** Its part in the request is over: forget it, and every id it went by. */
    private void end(final Response r) {
        byRequest.remove(r.request.value());
        for (final Sent s : r.quotes) {
            byQuote.remove(s.quote.value());
        }
        r.quotes.clear();
        r.dueToQuote = false;
    }

    /** One invitation the dealer is answering. */
    private static final class Response {
        private final QuoteReqId request;
        private final int instrument;
        private final Side side;
        private final long size;
        private final long invitedAt;
        private final List<Sent> quotes = new ArrayList<>(2);
        private boolean dueToQuote = true;
        /** The market has refused a quote of this request's: it is not revised again. */
        private boolean revisionsRefused;

        private Response(final QuoteReqId requestArg, final int instrumentArg, final Side sideArg, final long sizeArg,
                         final long invitedAtArg) {
            this.request = requestArg;
            this.instrument = instrumentArg;
            this.side = sideArg;
            this.size = sizeArg;
            this.invitedAt = invitedAtArg;
        }

        private void add(final QuoteId quote, final long price) {
            quotes.add(new Sent(quote, price));
        }

        /** The quote it means to be live: the latest neither refused nor withdrawn. */
        private @Nullable Sent live() {
            for (int k = quotes.size() - 1; k >= 0; k--) {
                final Sent s = quotes.get(k);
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

    /** One quote sent for an invitation. */
    private static final class Sent {
        private final QuoteId quote;
        private final long price;
        private boolean withdrawn;
        private boolean refused;

        private Sent(final QuoteId quoteArg, final long priceArg) {
            this.quote = quoteArg;
            this.price = priceArg;
        }
    }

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
     */
    public record Settings(double sizePremium, double passProbability, long responseTimeNanos, double learningRate,
                           double spreadMultiplierMin, double spreadMultiplierMax, long requestTimeoutNanos) {

        public Settings {
            if (!(sizePremium >= 0.0) || Double.isInfinite(sizePremium)) {
                throw new IllegalArgumentException("sizePremium must be zero or positive, was: " + sizePremium);
            }
            if (!(passProbability >= 0.0 && passProbability <= 1.0)) {
                throw new IllegalArgumentException("passProbability must be 0 to 1, was: " + passProbability);
            }
            if (!(learningRate >= 0.0 && learningRate <= 1.0)) {
                throw new IllegalArgumentException("learningRate must be 0 to 1, was: " + learningRate);
            }
            if (!(spreadMultiplierMin > 0.0 && spreadMultiplierMin <= 1.0 && spreadMultiplierMax >= 1.0)
                    || Double.isInfinite(spreadMultiplierMax)) {
                throw new IllegalArgumentException("the spread multiplier's bounds must hold 1, the lower above 0");
            }
            if (responseTimeNanos <= 0L || requestTimeoutNanos <= 0L) {
                throw new IllegalArgumentException("responseTime and requestTimeout must be positive");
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
     */
    public record Parameters(ValueModel value, double halfSpreadTicks, long referenceSize, long inventoryLimit,
                             long skewLotSize, double skewTicksPerLot, double maxSkewTicks,
                             double requoteThresholdTicks) {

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
        }
    }
}
