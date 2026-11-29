/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.report;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

import org.jspecify.annotations.Nullable;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.Event;
import com.soliscode.simulator.agent.api.ExecType;
import com.soliscode.simulator.agent.api.ExecutionReportEvent;
import com.soliscode.simulator.agent.api.MailboxSink;
import com.soliscode.simulator.agent.api.MarketDataEvent;
import com.soliscode.simulator.agent.api.Side;

/**
 * What the market did, instrument by instrument (F-010 R-08), recorded
 * from the events the agents already receive, on their way to the
 * agents' mailboxes.
 *
 * <ul>
 *   <li><b>The book.</b> Each market-data event carries the book as an
 *       agent sees it. The tape keeps each instrument's best bid and
 *       offer, with their sizes, and changes it only when they change, so
 *       an instrument counts once however many agents receive the same
 *       update. Between changes it accrues, over simulated time, the
 *       spread in ticks and in basis points of the mid and the mean of the
 *       two top sizes, while the book has both sides.</li>
 *   <li><b>Trades.</b> Every trade is between two agents, and each is told
 *       of its own side. The tape counts the buyer's fill only, so a trade
 *       counts once: its quantity, and its price for the volume-weighted
 *       average.</li>
 *   <li><b>Volatility.</b> The mid is sampled at every multiple of the
 *       return interval from the tape's start, as it stood at that moment,
 *       and the log return between consecutive samples is accumulated. The
 *       daily figure scales their standard deviation by the session length
 *       over the return interval.</li>
 * </ul>
 *
 * <p>An instrument that no event has mentioned is <em>unobserved</em>:
 * nobody subscribed to it, which is not the same as a market that did
 * nothing.
 *
 * <p>Two sets of figures are kept: since the tape started, and since the
 * last {@link #report} that ended an interval. Times are the events'
 * delivery times, the kernel's simulated time. Without RFQ, each event
 * costs a map lookup and arithmetic on arrays, under one lock that only
 * {@link #report} contends, and nothing is allocated per event; with it
 * ({@link #rfq}), the RFQ tape shares the lock with the agents' threads
 * and keeps a small record per request.
 */
public final class MarketTape implements MailboxSink {

    private static final double BASIS_POINTS = 10_000.0;
    private static final double PERCENT = 100.0;

    private final MailboxSink delegate;
    private final String[] symbols;
    private final double[] tickSizes;
    private final Map<String, Integer> index = new HashMap<>();
    private final long returnIntervalNanos;
    private final long sessionNanos;
    private final long startNanos;

    private final boolean[] observed;
    private final long[] bid;
    private final long[] bidSize;
    private final long[] ask;
    private final long[] askSize;
    private final long[] since;
    private final long[] lastPrice;
    private final long[] nextSample;
    private final double[] lastSampledMid;
    private final Totals run;
    private final Totals interval;
    private long intervalStartNanos;
    private volatile @Nullable RfqTape rfq;
    /** Each agent described, by id, in the order described (T-0136); guarded by the tape's lock. */
    private final Map<AgentId, AgentRow> agents = new LinkedHashMap<>();
    /** Market-data events given to each agent's mailbox (T-0136). */
    private final Map<AgentId, LongAdder> bookUpdates = new ConcurrentHashMap<>();

    /**
     * A tape in front of {@code delegateArg}, with nothing recorded yet.
     *
     * @param delegateArg            where every event goes next
     * @param symbolsArg             the instruments, in report order
     * @param tickSizesArg           each instrument's tick, in currency
     * @param startNanosArg          the simulated time the tape starts at
     * @param returnIntervalNanosArg how far apart the mid is sampled for
     *                               volatility
     * @param sessionNanosArg        the length of a trading day, to scale
     *                               volatility to a daily figure
     */
    public MarketTape(final MailboxSink delegateArg, final List<String> symbolsArg, final List<Double> tickSizesArg,
                      final long startNanosArg, final long returnIntervalNanosArg, final long sessionNanosArg) {
        this.delegate = Objects.requireNonNull(delegateArg, "delegate");
        if (symbolsArg.size() != tickSizesArg.size()) {
            throw new IllegalArgumentException("one tick size per instrument");
        }
        if (returnIntervalNanosArg <= 0L || sessionNanosArg <= 0L) {
            throw new IllegalArgumentException("the return interval and the session must be positive");
        }
        final int n = symbolsArg.size();
        this.symbols = symbolsArg.toArray(String[]::new);
        this.tickSizes = new double[n];
        for (int i = 0; i < n; i++) {
            tickSizes[i] = tickSizesArg.get(i);
            index.put(symbols[i], i);
        }
        this.returnIntervalNanos = returnIntervalNanosArg;
        this.sessionNanos = sessionNanosArg;
        this.startNanos = startNanosArg;
        this.intervalStartNanos = startNanosArg;
        this.observed = new boolean[n];
        this.bid = new long[n];
        this.bidSize = new long[n];
        this.ask = new long[n];
        this.askSize = new long[n];
        this.since = new long[n];
        this.lastPrice = new long[n];
        this.nextSample = new long[n];
        this.lastSampledMid = new double[n];
        this.run = new Totals(n);
        this.interval = new Totals(n);
        for (int i = 0; i < n; i++) {
            since[i] = startNanosArg;
            nextSample[i] = startNanosArg + returnIntervalNanosArg;
            lastSampledMid[i] = Double.NaN;
        }
    }

    /**
     * The tape's RFQ part (#116), made the first time it is asked for; a
     * scenario with an RFQ population asks for it before any agent's
     * connector opens, and wraps each agent's connector with {@link
     * RfqTape#record}. Its figures then come with every {@link #report}.
     *
     * @return the RFQ tape, the same one every time
     */
    public synchronized RfqTape rfq() {
        RfqTape quotes = rfq;
        if (quotes == null) {
            quotes = new RfqTape(this, List.of(symbols));
            rfq = quotes;
        }
        return quotes;
    }

    /**
     * Say who an agent is and what its sessions speak, for the report's
     * {@code report-agents.csv} (T-0136, F-009 R-11), before its
     * connector opens.
     *
     * @param agent      the agent
     * @param population its population
     * @param member     its index in the population
     * @param kind       its kind, as the scenario names it
     * @param orderEntry its order-entry session's protocol
     * @param marketData its market-data session's protocol
     */
    public synchronized void describe(final AgentId agent, final String population, final int member,
                                      final String kind, final String orderEntry, final String marketData) {
        agents.put(agent, new AgentRow(agent.value(), population, member, kind, orderEntry, marketData, 0L));
        bookUpdates.computeIfAbsent(agent, id -> new LongAdder());
    }

    @Override
    public void enqueue(final AgentId target, final Event event) {
        if (event instanceof MarketDataEvent book) {
            final LongAdder count = bookUpdates.get(target);
            if (count != null) {
                count.increment();
            }
            book(book);
        } else if (event instanceof ExecutionReportEvent report) {
            trade(report);
        }
        final RfqTape quotes = rfq;
        if (quotes != null && RfqTape.concerns(event)) {
            quotes.inbound(target, event);
        }
        delegate.enqueue(target, event);
    }

    private void book(final MarketDataEvent event) {
        final Integer at = index.get(event.instrument());
        if (at == null) {
            return;
        }
        final int i = at;
        final boolean twoSided = !event.bids().isEmpty() && !event.asks().isEmpty();
        final long newBid = topPrice(event.bids());
        final long newBidSize = topSize(event.bids());
        final long newAsk = topPrice(event.asks());
        final long newAskSize = topSize(event.asks());
        synchronized (this) {
            observed[i] = true;
            if (newBid == bid[i] && newAsk == ask[i] && newBidSize == bidSize[i] && newAskSize == askSize[i]) {
                return;
            }
            advance(i, event.deliveredAt());
            if (twoSided) {
                setTop(i, newBid, newBidSize, newAsk, newAskSize);
            } else {
                // A one-sided book is kept as no book.
                setTop(i, 0L, 0L, 0L, 0L);
            }
        }
    }

    /** The best level's price on one side of a book, or 0 for an empty side. */
    private static long topPrice(final List<MarketDataEvent.DepthLevel> levels) {
        return levels.isEmpty() ? 0L : levels.get(0).priceTicks();
    }

    /** The best level's size on one side of a book, or 0 for an empty side. */
    private static long topSize(final List<MarketDataEvent.DepthLevel> levels) {
        return levels.isEmpty() ? 0L : levels.get(0).quantity();
    }

    /** Instrument {@code i}'s best bid and offer from now on; guarded by the tape's lock. */
    private void setTop(final int i, final long newBid, final long newBidSize, final long newAsk,
                        final long newAskSize) {
        bid[i] = newBid;
        ask[i] = newAsk;
        bidSize[i] = newBidSize;
        askSize[i] = newAskSize;
    }

    private void trade(final ExecutionReportEvent report) {
        if (report.side() != Side.BUY || report.lastQty() <= 0L || !isFill(report.execType())) {
            return;
        }
        final Integer at = index.get(report.instrument());
        if (at == null) {
            return;
        }
        final int i = at;
        synchronized (this) {
            observed[i] = true;
            lastPrice[i] = report.lastPriceTicks();
            run.trade(i, report.lastQty(), report.lastPriceTicks());
            interval.trade(i, report.lastQty(), report.lastPriceTicks());
        }
    }

    /** Accrue instrument {@code i}'s current book up to {@code now}, taking the samples it passes. */
    private void advance(final int i, final long now) {
        final long from = since[i];
        if (now <= from) {
            return;
        }
        final boolean twoSided = bid[i] > 0L && ask[i] > bid[i];
        if (twoSided) {
            final double dt = now - from;
            final double spread = ask[i] - bid[i];
            final double mid = (ask[i] + bid[i]) / 2.0;
            final double size = (bidSize[i] + askSize[i]) / 2.0;
            run.quote(i, dt, spread, spread / mid * BASIS_POINTS, size);
            interval.quote(i, dt, spread, spread / mid * BASIS_POINTS, size);
        }
        while (nextSample[i] <= now) {
            if (twoSided) {
                final double mid = (ask[i] + bid[i]) / 2.0;
                if (!Double.isNaN(lastSampledMid[i])) {
                    final double r = Math.log(mid / lastSampledMid[i]);
                    run.ret(i, r);
                    interval.ret(i, r);
                }
                lastSampledMid[i] = mid;
            } else {
                lastSampledMid[i] = Double.NaN;
            }
            nextSample[i] += returnIntervalNanos;
        }
        since[i] = now;
    }

    /**
     * Every instrument's figures, since the tape started and since the
     * last interval ended, as of {@code nowNanos}.
     *
     * @param nowNanos     the simulated time to report as of
     * @param endsInterval whether this report ends an interval, so that
     *                     the next one's interval figures start from here
     * @return the figures
     */
    public synchronized Report report(final long nowNanos, final boolean endsInterval) {
        for (int i = 0; i < symbols.length; i++) {
            advance(i, nowNanos);
        }
        final List<InstrumentLine> whole = new ArrayList<>();
        final List<InstrumentLine> lately = new ArrayList<>();
        for (int i = 0; i < symbols.length; i++) {
            whole.add(figures(i, run, nowNanos - startNanos));
            lately.add(figures(i, interval, nowNanos - intervalStartNanos));
        }
        final RfqTape quotes = rfq;
        final List<List<RfqLine>> rfqLines = quotes == null ? List.of(List.of(), List.of())
                : quotes.report(nowNanos, endsInterval);
        final Report report = new Report(startNanos, intervalStartNanos, nowNanos, returnIntervalNanos, sessionNanos,
                whole, lately, rfqLines.get(0), rfqLines.get(1), quotes == null ? 0L : quotes.unmatched()[0],
                quotes == null ? 0L : quotes.unmatched()[1], quotes == null ? RfqLists.NONE : quotes.lists(),
                quotes == null ? RfqDealers.NONE : quotes.dealers(), agentRows());
        if (endsInterval) {
            interval.clear();
            intervalStartNanos = nowNanos;
        }
        return report;
    }

    private List<AgentRow> agentRows() {
        final List<AgentRow> rows = new ArrayList<>(agents.size());
        for (final Map.Entry<AgentId, AgentRow> entry : agents.entrySet()) {
            final AgentRow a = entry.getValue();
            final LongAdder count = bookUpdates.get(entry.getKey());
            rows.add(new AgentRow(a.agent(), a.population(), a.index(), a.kind(), a.orderEntry(), a.marketData(),
                    count == null ? 0L : count.sum()));
        }
        return rows;
    }

    private InstrumentLine figures(final int i, final Totals totals, final long spanNanos) {
        final double tick = tickSizes[i];
        final double quoted = totals.quotedNanos[i];
        final long n = totals.returns[i];
        final double variance = n < 2 ? Double.NaN
                : (totals.sumSquares[i] - totals.sum[i] * totals.sum[i] / n) / (n - 1);
        final double daily = Double.isNaN(variance) ? Double.NaN
                : Math.sqrt(Math.max(0.0, variance) * sessionNanos / returnIntervalNanos) * PERCENT;
        return new InstrumentLine(
                symbols[i], observed[i], totals.trades[i], totals.volume[i],
                lastPrice[i] == 0L ? Double.NaN : lastPrice[i] * tick,
                totals.volume[i] == 0L ? Double.NaN : totals.notionalTicks[i] / totals.volume[i] * tick,
                quoted == 0.0 ? Double.NaN : totals.spreadTicksTime[i] / quoted,
                quoted == 0.0 ? Double.NaN : totals.spreadBpsTime[i] / quoted,
                quoted == 0.0 ? Double.NaN : totals.sizeTime[i] / quoted,
                spanNanos <= 0L ? 0.0 : Math.min(1.0, quoted / spanNanos),
                daily, n);
    }

    private static boolean isFill(final ExecType type) {
        return type == ExecType.TRADE || type == ExecType.FILL || type == ExecType.PARTIAL_FILL;
    }

    /** Running sums for every instrument over one period; guarded by the tape's lock. */
    private static final class Totals {

        private final long[] trades;
        private final long[] volume;
        private final double[] notionalTicks;
        private final double[] quotedNanos;
        private final double[] spreadTicksTime;
        private final double[] spreadBpsTime;
        private final double[] sizeTime;
        private final long[] returns;
        private final double[] sum;
        private final double[] sumSquares;

        Totals(final int n) {
            trades = new long[n];
            volume = new long[n];
            notionalTicks = new double[n];
            quotedNanos = new double[n];
            spreadTicksTime = new double[n];
            spreadBpsTime = new double[n];
            sizeTime = new double[n];
            returns = new long[n];
            sum = new double[n];
            sumSquares = new double[n];
        }

        void trade(final int i, final long quantity, final long priceTicks) {
            trades[i]++;
            volume[i] += quantity;
            notionalTicks[i] += (double) quantity * priceTicks;
        }

        void quote(final int i, final double dt, final double spreadTicks, final double spreadBps, final double size) {
            quotedNanos[i] += dt;
            spreadTicksTime[i] += spreadTicks * dt;
            spreadBpsTime[i] += spreadBps * dt;
            sizeTime[i] += size * dt;
        }

        void ret(final int i, final double r) {
            returns[i]++;
            sum[i] += r;
            sumSquares[i] += r * r;
        }

        void clear() {
            Arrays.fill(trades, 0L);
            Arrays.fill(volume, 0L);
            Arrays.fill(notionalTicks, 0.0);
            Arrays.fill(quotedNanos, 0.0);
            Arrays.fill(spreadTicksTime, 0.0);
            Arrays.fill(spreadBpsTime, 0.0);
            Arrays.fill(sizeTime, 0.0);
            Arrays.fill(returns, 0L);
            Arrays.fill(sum, 0.0);
            Arrays.fill(sumSquares, 0.0);
        }
    }
}
