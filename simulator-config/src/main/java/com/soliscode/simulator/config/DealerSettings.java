/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.config;

import java.util.List;

import com.fasterxml.jackson.databind.JsonNode;
import com.soliscode.simulator.config.ScenarioException.Problem;

/**
 * The single-valued settings of an {@code RfqDealerAgent} population that {@link ScenarioLoader} checks one by one
 * (T-0087, F-005 R-17): its spread multipliers, what it learns, how it answers counters, and its two-way premium.
 * Each reads the population's {@code parameters} leniently, as the loader's third step does, adds a problem for a
 * value out of range, and returns the value to use.
 */
final class DealerSettings {

    private static final double DEFAULT_SPREAD_MULTIPLIER_MIN = 0.5;
    private static final double DEFAULT_SPREAD_MULTIPLIER_MAX = 2.0;

    private final List<Problem> problems;

    DealerSettings(final List<Problem> problemsArg) {
        this.problems = problemsArg;
    }

    /** {@code spread_multiplier_min}: above 0 and at most 1; one that is not is a problem, and taken as 1. */
    double spreadMultiplierMin(final JsonNode p, final String in) {
        final double min = p.path("spread_multiplier_min").asDouble(DEFAULT_SPREAD_MULTIPLIER_MIN);
        if (!(min > 0.0 && min <= 1.0)) {
            problem(in + ".spread_multiplier_min", "must be above 0 and at most 1, was " + min);
        }
        return min > 0.0 && min <= 1.0 ? min : 1.0;
    }

    /** {@code spread_multiplier_max}: at least 1; one that is not is a problem, and taken as 1. */
    double spreadMultiplierMax(final JsonNode p, final String in) {
        final double max = p.path("spread_multiplier_max").asDouble(DEFAULT_SPREAD_MULTIPLIER_MAX);
        if (!(max >= 1.0)) {
            problem(in + ".spread_multiplier_max", "must be at least 1, was " + max);
        }
        return max >= 1.0 ? max : 1.0;
    }

    /**
     * A dealer's {@code cover_weight} or {@code price_weight} (T-0123, F-007 R-17): 0 to 1, {@code
     * absent} when not given, and read only with a {@code learning_rate} above 0, which nothing else reads.
     */
    double learningWeight(final JsonNode p, final String in, final String key, final double absent,
                          final double learning) {
        final JsonNode node = p.path(key);
        if (node.isMissingNode()) {
            return absent;
        }
        if (!(learning > 0.0)) {
            problem(in + "." + key, "is read only with a learning_rate above 0, which is "
                    + (Forms.given(p, "learning_rate") ? "0" : "absent"));
            return absent;
        }
        if (!node.isNumber() || !(node.asDouble() >= 0.0 && node.asDouble() <= 1.0)) {
            problem(in + "." + key, "must be a number from 0 to 1, was " + node);
            return absent;
        }
        return node.asDouble();
    }

    /** A dealer's {@code counter_requote_probability} (T-0121): 0 to 1, default 0.5, only with a least edge. */
    double counterRequote(final JsonNode p, final String in, final boolean answers) {
        final JsonNode node = p.path("counter_requote_probability");
        if (node.isMissingNode()) {
            return KindParameters.RfqDealer.DEFAULT_COUNTER_REQUOTE_PROBABILITY;
        }
        if (!answers) {
            problem(in + ".counter_requote_probability", "is read only with counter_min_edge_ticks or "
                    + "counter_min_edge_bps, which is absent");
            return KindParameters.RfqDealer.DEFAULT_COUNTER_REQUOTE_PROBABILITY;
        }
        if (!node.isNumber() || !(node.asDouble() >= 0.0 && node.asDouble() <= 1.0)) {
            problem(in + ".counter_requote_probability", "must be a number from 0 to 1, was " + node);
            return KindParameters.RfqDealer.DEFAULT_COUNTER_REQUOTE_PROBABILITY;
        }
        return node.asDouble();
    }

    /** A dealer's {@code two_way_premium} (T-0124, F-007 R-15): 0 or more; {@code NaN}, none, when absent. */
    double twoWayPremium(final JsonNode p, final String in) {
        final JsonNode node = p.path("two_way_premium");
        if (node.isMissingNode()) {
            return Double.NaN;
        }
        if (!node.isNumber() || !(node.asDouble() >= 0.0) || Double.isInfinite(node.asDouble())) {
            problem(in + ".two_way_premium", "must be a number, 0 or more, was " + node);
            return Double.NaN;
        }
        return node.asDouble();
    }

    private void problem(final String location, final String message) {
        problems.add(new Problem(location, message));
    }
}
