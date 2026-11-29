/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.config;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.soliscode.simulator.config.ScenarioException.Problem;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link InstrumentTable#parse} (F-010 R-03): the faults of
 * a table's structure that leave it with no rows, each a problem named
 * where the scenario refers to the table.
 */
final class InstrumentTableTest {

    private static final String AT = "instruments.table";

    @Test
    void aQuotedFieldThatIsNotClosedShouldBeRefusedAndTheLineLeftOut() {
        final List<Problem> problems = new ArrayList<>();

        final InstrumentTable table = InstrumentTable.parse("t.csv", "symbol,price\n\"AAA,10\nBBB,20\n", AT, problems);

        assertThat(problems).extracting(Problem::toString)
                .containsExactly(AT + ": t.csv line 2: a quoted field is not closed");
        assertThat(table.rows()).extracting(InstrumentTable.Row::symbol).containsExactly("BBB");
    }

    @Test
    void aTableOfOnlyCommentsAndBlankLinesShouldHaveNoHeader() {
        final List<Problem> problems = new ArrayList<>();

        final InstrumentTable table = InstrumentTable.parse("t.csv", "# figures to come\n\n", AT, problems);

        assertThat(problems).extracting(Problem::toString).containsExactly(
                AT + ": t.csv has no header row; it needs at least the columns symbol and price");
        assertThat(table.columns()).isEmpty();
        assertThat(table.rows()).isEmpty();
    }

    @Test
    void aHeaderWithoutRowsShouldHaveNoInstruments() {
        final List<Problem> problems = new ArrayList<>();

        final InstrumentTable table = InstrumentTable.parse("t.csv", "symbol,price\n", AT, problems);

        assertThat(problems).extracting(Problem::toString).containsExactly(AT + ": t.csv has no instruments");
        assertThat(table.columns()).containsExactly("symbol", "price");
    }

    @Test
    void aHeaderWithoutASymbolColumnShouldSaySoAndNotAlsoThatItHasNoInstruments() {
        final List<Problem> problems = new ArrayList<>();

        InstrumentTable.parse("t.csv", "name,price\n", AT, problems);

        assertThat(problems).extracting(Problem::toString).containsExactly(
                AT + ": t.csv header: the required column symbol is missing; the columns are [name, price]");
    }
}
