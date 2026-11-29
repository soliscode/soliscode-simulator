/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.config;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link InstrumentFigures} (F-010 R-08): the rows of a
 * table that can be read, and a figure as a number or none.
 */
final class InstrumentFiguresTest {

    @TempDir
    private Path directory;

    @Test
    void shouldReadTheRowsThatCanBeReadInTheTablesOrder() throws IOException {
        final Map<String, Map<String, String>> figures = read("""
                symbol,price,vol_pct
                BBB,20.05,3.0
                AAA,10
                AAA,230.00,1.5
                """);

        assertThat(figures.keySet()).as("the short row is left out").containsExactly("BBB", "AAA");
        assertThat(figures.get("AAA")).containsEntry("vol_pct", "1.5");
    }

    @Test
    void aFigureShouldBeANumberOrNone() throws IOException {
        final Map<String, Map<String, String>> figures = read("""
                symbol,price,vol_pct,name,blank
                AAA,230.00, 1.5 ,Alpha,
                """);

        assertThat(InstrumentFigures.number(figures, "AAA", "price")).isEqualTo(230.0);
        assertThat(InstrumentFigures.number(figures, "AAA", "vol_pct")).as("trimmed").isEqualTo(1.5);
        assertThat(InstrumentFigures.number(figures, "AAA", "name")).as("not a number").isNull();
        assertThat(InstrumentFigures.number(figures, "AAA", "blank")).as("blank").isNull();
        assertThat(InstrumentFigures.number(figures, "AAA", "spread_bps")).as("no such column").isNull();
        assertThat(InstrumentFigures.number(figures, "ZZZ", "price")).as("no such symbol").isNull();
    }

    @Test
    void aBlankFigureShouldBeNone() {
        assertThat(InstrumentFigures.number(Map.of("AAA", Map.of("vol_pct", "  ")), "AAA", "vol_pct")).isNull();
    }

    private Map<String, Map<String, String>> read(final String table) throws IOException {
        return InstrumentFigures.read(Files.writeString(directory.resolve("instruments.csv"), table));
    }
}
