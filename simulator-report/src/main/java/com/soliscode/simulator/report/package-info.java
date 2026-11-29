/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

/**
 * The per-instrument report of a run (F-010 R-08): {@link
 * com.soliscode.simulator.report.MarketTape} records each instrument's best
 * bid and offer and its trades from the events the agents already
 * receive, and {@link com.soliscode.simulator.report.ReportWriter} writes
 * what it measured, beside the instrument table's targets, to the run
 * directory. Far smaller than the report of ADR-010, which is not built.
 */
@NullMarked
package com.soliscode.simulator.report;

import org.jspecify.annotations.NullMarked;
