/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.config;

import java.util.Objects;
import java.util.Random;

import org.jspecify.annotations.Nullable;

/**
 * Where a run's random number generators come from. A scenario with a
 * seed gives every named stream the same generator on every run, and
 * different streams different generators; a scenario without one gives
 * each stream a generator seeded by the JVM, different every time
 * (ADR-009: reproducibility is opt-in).
 */
public final class SeedSource {

    private static final long GOLDEN_GAMMA = 0x9E3779B97F4A7C15L;

    private final @Nullable Long seed;

    private SeedSource(final @Nullable Long seedArg) {
        this.seed = seedArg;
    }

    /**
     * A source for the given scenario seed, or an unseeded one for {@code null}.
     *
     * @param seed the scenario's seed, or {@code null} for none
     * @return the source
     */
    public static SeedSource of(final @Nullable Long seed) {
        return new SeedSource(seed);
    }

    /**
     * Whether the source has a seed, and so gives the same generators on every run.
     *
     * @return whether it is seeded
     */
    public boolean isSeeded() {
        return seed != null;
    }

    /**
     * The generator for one stream.
     *
     * @param stream what the generator is for, e.g. a population name
     * @param index  which of several, e.g. the agent's index in its
     *               population
     * @return the generator: the same on every run for a seeded source
     */
    public Random random(final String stream, final int index) {
        Objects.requireNonNull(stream, "stream");
        final Long s = seed;
        if (s == null) {
            return new Random();
        }
        long h = mix(s);
        for (int i = 0; i < stream.length(); i++) {
            h = mix(h + stream.charAt(i));
        }
        return new Random(mix(h + index));
    }

    /** The SplitMix64 finaliser: nearby inputs give unrelated outputs. */
    private static long mix(final long value) {
        long z = value + GOLDEN_GAMMA;
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }
}
