/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.config;

import java.util.List;

import com.soliscode.simulator.config.ScenarioException.Problem;

/**
 * A deployment file that cannot be used, on its own or with the
 * scenario it is paired with. Carries every problem found, each with
 * the place in the deployment file it concerns.
 */
public final class DeploymentException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final transient List<Problem> problems;

    /**
     * An exception for every problem found in a deployment.
     *
     * @param source      what to call the deployment in the message: its file name, or a description
     * @param problemsArg every problem found, in the order found
     */
    public DeploymentException(final String source, final List<Problem> problemsArg) {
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
}
