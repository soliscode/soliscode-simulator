package com.soliscode.simulator.integration.test.topologya;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Writes the two configurations a scale measurement needs from a {@link
 * ScaleRun}: the market's instruments, firms, sessions, and limits, as
 * a Spring profile file laid over the fixture's own, and the scenario.
 * Every instrument is given the same price level, so that the agents'
 * parameters, which are in ticks, suit all of them; what is measured
 * is load, not realism. The fundamental values are made to move about
 * 25 ticks either side of the price, several spreads, so that the
 * value traders trade throughout and the makers keep requoting.
 */
final class ScaleConfigFiles {

    /** The price every instrument starts at, in ticks: $100.00 with a one-cent tick. */
    static final long PRICE_TICKS = 10_000L;

    private static final int FIRST_FIRM_ID = 100;
    private static final long NO_LIMIT = 4_000_000_000_000_000_000L;
    private static final List<String> RISK_LIMITS = List.of(
            "max-net-long-position", "max-net-short-position", "max-gross-position", "max-daily-qty",
            "max-daily-notional", "max-open-exposure", "max-firm-open-exposure", "max-order-notional");

    private ScaleConfigFiles() {
    }

    /** The market profile: lists replace the fixture's, limits are set as the run asks. */
    static String marketProfile(final ScaleRun run) {
        final StringBuilder yaml = new StringBuilder();
        yaml.append("market:\n");
        yaml.append("  transport:\n");
        yaml.append("    inbound-queue-capacity: ").append(run.marketQueue()).append('\n');
        yaml.append("    outbound-queue-capacity: ").append(run.marketQueue()).append('\n');
        // Position, quantity, notional, and exposure limits out of the way: at these prices the
        // fixture's are passed by one maker's quotes, and they are not what is being measured.
        yaml.append("  risk:\n");
        for (final String limit : RISK_LIMITS) {
            yaml.append("    ").append(limit).append(": ").append(NO_LIMIT).append('\n');
        }
        yaml.append("  matching:\n");
        yaml.append("    order-state-pool-size: ").append(run.marketOrderPool()).append('\n');
        yaml.append("  pre-trade:\n");
        yaml.append("    max-resting-orders: ").append(run.marketRestingOrders()).append('\n');
        final List<String> symbols = new ArrayList<>();
        final List<String> agents = new ArrayList<>();
        for (int i = 0; i < run.instruments(); i++) {
            symbols.add(ScaleRun.symbol(i));
        }
        for (int a = 0; a < run.agents(); a++) {
            agents.add(ScaleRun.agentName(a));
        }
        return yaml.append(lists(symbols, agents)).toString();
    }

    /**
     * The market profile for a bundle: its {@code market.yaml}, which
     * is the market's own settings under {@code market:}, with the
     * instruments, firms, and sessions derived from the scenario and
     * the deployment appended (F-010 R-06).
     */
    static String marketProfile(final String marketSettings, final List<String> symbols, final List<String> agents) {
        final List<String> topLevel = marketSettings.lines()
                .filter(line -> !line.isBlank() && !line.startsWith("#") && !line.startsWith(" "))
                .toList();
        if (!topLevel.equals(List.of("market:"))) {
            throw new IllegalArgumentException("market.yaml must hold only the market: mapping, has " + topLevel);
        }
        for (final String derived : List.of("instruments:", "firms:", "sessions:")) {
            if (marketSettings.lines().anyMatch(line -> line.equals("  " + derived))) {
                throw new IllegalArgumentException("market.yaml must not give market." + derived
                        + " it is derived from the scenario and the deployment (F-010 R-06)");
            }
        }
        return marketSettings.stripTrailing() + "\n" + lists(symbols, agents);
    }

    /** The {@code instruments}, {@code firms}, and {@code sessions} entries under {@code market:}. */
    private static String lists(final List<String> symbols, final List<String> agents) {
        final StringBuilder yaml = new StringBuilder();
        yaml.append("  instruments:\n");
        for (int i = 0; i < symbols.size(); i++) {
            // Quoted: YAML 1.1, which the market reads, takes a bare ON, YES, or NO for a boolean.
            // Prices are in the market's unit, the wire price x 10,000 (release 1.0.3), and the
            // simulator sends whole ticks as wire prices: one tick, up to 100,000,000 ticks.
            yaml.append("    - { id: ").append(i + 1).append(", symbol: \"").append(symbols.get(i))
                    .append("\", tick-size: 10000, min-price: 10000, max-price: 1000000000000, min-qty: 1,")
                    .append(" max-qty: 10000000,")
                    .append(" lot-size: 1, shard: 0 }\n");
        }
        yaml.append("  firms:\n");
        for (int a = 0; a < agents.size(); a++) {
            yaml.append("    - name: \"Scale Firm ").append(a + 1).append("\"\n");
            yaml.append("      id: ").append(FIRST_FIRM_ID + a).append('\n');
            yaml.append("      sessions:\n");
            yaml.append("        - { target-comp-id: ").append(agents.get(a))
                    .append(".OE, heartbeat-interval: 30, cancel-on-disconnect: false,")
                    .append(" allowed-instruments: \"*\" }\n");
        }
        yaml.append("  sessions:\n");
        yaml.append("    list:\n");
        for (final String agent : agents) {
            yaml.append("      - { target-comp-id: ").append(agent)
                    .append(".MD, heartbeat-interval: 30, cancel-on-disconnect: false,")
                    .append(" session-type: MARKET_DATA }\n");
        }
        return yaml.toString();
    }

    /**
     * The scenario: makers on every instrument, then value, momentum,
     * and noise traders each on a run of instruments that starts where
     * the last trader's ended, wrapping, so that the traders are spread
     * evenly over the instruments. One population per trader, since a
     * population's agents all trade the same instruments.
     */
    static String scenario(final ScaleRun run) {
        final StringBuilder yaml = new StringBuilder();
        yaml.append("schema_version: 1\n");
        yaml.append("scenario: { id: scale-measurement, seed: 54 }\n");
        yaml.append("instruments:\n");
        for (int i = 0; i < run.instruments(); i++) {
            yaml.append("  - { id: ").append(ScaleRun.symbol(i)).append(", starting_price: ").append(PRICE_TICKS)
                    .append(", fundamental: { r_bar: ").append(PRICE_TICKS)
                    .append(", kappa: 0.05, sigma_s: 8.0, initial_value: ").append(PRICE_TICKS).append(" } }\n");
        }
        yaml.append("populations:\n");
        if (run.makers() > 0) {
            yaml.append("  makers:\n");
            yaml.append("    kind: MarketMakerAgent\n");
            yaml.append("    count: ").append(run.makers()).append('\n');
            yaml.append("    instruments: ALL\n");
            yaml.append("    market_data: { depth: ").append(run.depth()).append(" }\n");
            yaml.append("    parameters: { half_spread_ticks: 4, quote_size: 100, skew_lot_size: 100,")
                    .append(" skew_ticks_per_lot: 1, max_skew_ticks: 4, inventory_limit: 5000, requote_interval: ")
                    .append(run.requoteMillis()).append("ms }\n");
        }
        final String rate = String.format(Locale.ROOT, "%.3f", run.traderRateHz());
        int next = 0;
        for (int t = 0; t < run.valueTraders(); t++) {
            yaml.append("  value_").append(t).append(":\n");
            yaml.append("    kind: ValueAgent\n    count: 1\n");
            yaml.append("    instruments: ").append(instrumentList(run, next, run.instrumentsPerTrader())).append('\n');
            yaml.append("    market_data: { depth: ").append(run.depth()).append(" }\n");
            yaml.append("    parameters: { threshold_ticks: 3, order_size: 20, max_position: 1000, wakeup_rate_hz: ")
                    .append(rate).append(" }\n");
            yaml.append("    private_signal: { sigma_n: 4.0, observation_rate_hz: 2 }\n");
            next += run.instrumentsPerTrader();
        }
        for (int t = 0; t < run.momentumTraders(); t++) {
            yaml.append("  momentum_").append(t).append(":\n");
            yaml.append("    kind: MomentumAgent\n    count: 1\n");
            yaml.append("    instruments: ").append(instrumentList(run, next, run.instrumentsPerTrader())).append('\n');
            yaml.append("    market_data: { depth: ").append(run.depth()).append(" }\n");
            yaml.append("    parameters: { short_window: 3, long_window: 8, order_size: 20, max_position: 500,")
                    .append(" wakeup_rate_hz: ").append(rate).append(" }\n");
            next += run.instrumentsPerTrader();
        }
        for (int t = 0; t < run.noiseTraders(); t++) {
            yaml.append("  noise_").append(t).append(":\n");
            yaml.append("    kind: NoiseAgent\n    count: 1\n");
            yaml.append("    instruments: ").append(instrumentList(run, next, 1)).append('\n');
            yaml.append("    market_data: { depth: ").append(run.depth()).append(" }\n");
            yaml.append("    parameters: { wakeup_rate_hz: ").append(rate).append(", order_size: 20 }\n");
            next += 1;
        }
        return yaml.toString();
    }

    private static String instrumentList(final ScaleRun run, final int first, final int count) {
        final StringBuilder list = new StringBuilder("[");
        final int taken = Math.min(count, run.instruments());
        for (int j = 0; j < taken; j++) {
            if (j > 0) {
                list.append(", ");
            }
            list.append(ScaleRun.symbol((first + j) % run.instruments()));
        }
        return list.append(']').toString();
    }
}
