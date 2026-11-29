/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.config;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Durations as scenario files write them: {@code 100ms}, {@code 30s}, {@code 6h30m}, {@code 7d}. */
public final class Durations {

    private static final Pattern PART = Pattern.compile("(\\d+(?:\\.\\d+)?)(ns|us|ms|s|m|h|d)");
    private static final List<String> LARGEST_FIRST = List.of("d", "h", "m", "s", "ms", "us", "ns");

    private Durations() { }

    /** A positive duration in the largest unit it is a whole number of, e.g. {@code 90s} or {@code 250ms}. */
    static String format(final long nanos) {
        for (final String unit : LARGEST_FIRST) {
            final long per = nanosPer(unit);
            if (nanos % per == 0L) {
                return nanos / per + unit;
            }
        }
        return nanos + "ns";
    }

    /**
     * A positive duration as a person writes it, largest unit first, in
     * whole parts: {@code 6h30m}, {@code 1m30s}, {@code 16h}. For messages;
     * {@link #parseNanos} reads it back.
     */
    static String describe(final long nanos) {
        final StringBuilder text = new StringBuilder();
        long left = nanos;
        for (final String unit : LARGEST_FIRST) {
            final long per = nanosPer(unit);
            if (left >= per) {
                text.append(left / per).append(unit);
                left %= per;
            }
        }
        return text.isEmpty() ? "0s" : text.toString();
    }

    /**
     * The duration in nanoseconds: one or more number-and-unit parts
     * with nothing between them.
     *
     * @param text the duration as written, such as {@code 6h30m}
     * @return the duration, or {@code -1} if the text is not one
     */
    public static long parseNanos(final String text) {
        final Matcher part = PART.matcher(text.trim());
        double nanos = 0.0;
        int end = 0;
        while (part.find()) {
            if (part.start() != end) {
                return -1L;
            }
            nanos += Double.parseDouble(part.group(1)) * nanosPer(part.group(2));
            end = part.end();
        }
        if (end == 0 || end != text.trim().length() || nanos > Long.MAX_VALUE) {
            return -1L;
        }
        return Math.round(nanos);
    }

    /** The nanoseconds in one of a unit, which is one of those {@link #PART} reads. */
    private static long nanosPer(final String unit) {
        return switch (unit) {
            case "ns" -> 1L;
            case "us" -> 1_000L;
            case "ms" -> 1_000_000L;
            case "s" -> 1_000_000_000L;
            case "m" -> 60_000_000_000L;
            case "h" -> 3_600_000_000_000L;
            case "d" -> 86_400_000_000_000L;
            default -> throw new IllegalArgumentException("not a unit of duration: " + unit);
        };
    }
}
