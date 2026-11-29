/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.app.orchestrator;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * A run's own directory: {@code <runs>/<scenario id>-<yyyyMMdd-HHmmss>},
 * with {@code -2}, {@code -3} for another run of the same scenario in the
 * same second. Its name is the run's id. Used by {@code up} and {@code
 * run} alike.
 */
public final class RunDirectories {

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

    private RunDirectories() { }

    /**
     * The path a new run directory would have, without making it: for a
     * run that makes it only once it has something to write.
     *
     * @param runs       the directory run directories are made in
     * @param scenarioId the scenario's id
     * @param clock      the clock the time in the name is read from
     * @return the first such path that does not exist yet
     */
    public static Path next(final Path runs, final String scenarioId, final Clock clock) {
        final String stem = scenarioId + "-" + LocalDateTime.now(clock).format(TIME);
        for (int n = 1; ; n++) {
            final Path candidate = runs.resolve(n == 1 ? stem : stem + "-" + n);
            if (!Files.exists(candidate)) {
                return candidate;
            }
        }
    }

    /**
     * Make a new run directory.
     *
     * @param runs       the directory run directories are made in, made too if it does not exist
     * @param scenarioId the scenario's id
     * @param clock      the clock the time in the name is read from
     * @return the directory made
     * @throws IllegalStateException if it cannot be made
     */
    public static Path create(final Path runs, final String scenarioId, final Clock clock) {
        final String stem = scenarioId + "-" + LocalDateTime.now(clock).format(TIME);
        try {
            Files.createDirectories(runs);
            for (int n = 1; ; n++) {
                final Path candidate = runs.resolve(n == 1 ? stem : stem + "-" + n);
                try {
                    return Files.createDirectory(candidate);
                } catch (final FileAlreadyExistsException e) {
                    // Another run started in the same second: take the next name.
                }
            }
        } catch (final IOException e) {
            throw new IllegalStateException("cannot create a run directory under " + runs + ": " + e.getMessage(), e);
        }
    }
}
