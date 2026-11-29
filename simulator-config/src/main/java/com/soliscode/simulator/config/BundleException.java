/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.config;

import java.util.List;

/**
 * A bundle that cannot be used. Carries every problem found in every
 * file of it, each with the file it concerns.
 */
public final class BundleException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final transient List<Problem> problems;

    /**
     * An exception for every problem found in a bundle.
     *
     * @param directory   the bundle's directory, as the message names it
     * @param problemsArg every problem found, in the order found
     */
    public BundleException(final String directory, final List<Problem> problemsArg) {
        super(describe(directory, problemsArg));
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

    private static String describe(final String directory, final List<Problem> problems) {
        final StringBuilder text = new StringBuilder();
        text.append(directory).append(": ").append(problems.size())
                .append(problems.size() == 1 ? " problem" : " problems");
        for (final Problem problem : problems) {
            text.append(System.lineSeparator()).append("  ").append(problem);
        }
        return text.toString();
    }

    /**
     * One thing wrong with a bundle.
     *
     * @param file    the file it concerns, by name within the bundle;
     *                empty for the bundle as a whole
     * @param problem what is wrong, and where in the file
     */
    public record Problem(String file, ScenarioException.Problem problem) {

        @Override
        public String toString() {
            return file.isEmpty() ? problem.toString() : file + ": " + problem;
        }
    }
}
