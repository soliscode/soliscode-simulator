/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.config;

import java.util.List;

/**
 * A scenario file that cannot be used. Carries every problem found, not
 * just the first, each with the place in the file it concerns.
 */
public final class ScenarioException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final transient List<Problem> problems;

    /**
     * An exception for every problem found in a scenario.
     *
     * @param source      what to call the scenario in the message: its file or resource name
     * @param problemsArg every problem found, in the order found
     */
    public ScenarioException(final String source, final List<Problem> problemsArg) {
        super(describe(source, problemsArg));
        this.problems = List.copyOf(problemsArg);
    }

    /**
     * Every problem found, in the order found.
     *
     * @return the problems
     */
    public List<Problem> problems() {
        return problems;
    }

    private static String describe(final String source, final List<Problem> problems) {
        final StringBuilder text = new StringBuilder();
        text.append(source).append(": ").append(problems.size())
                .append(problems.size() == 1 ? " problem" : " problems");
        for (final Problem problem : problems) {
            text.append(System.lineSeparator()).append("  ").append(problem);
        }
        return text.toString();
    }

    /**
     * One thing wrong with a scenario.
     *
     * @param location where in the file, as a path of keys and list
     *                 indices such as {@code populations.makers.count};
     *                 empty for the document as a whole
     * @param message  what is wrong
     */
    public record Problem(String location, String message) {

        @Override
        public String toString() {
            return location.isEmpty() ? message : location + ": " + message;
        }
    }
}
