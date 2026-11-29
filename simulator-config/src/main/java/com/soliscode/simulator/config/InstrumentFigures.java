/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.config;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.jspecify.annotations.Nullable;

import com.soliscode.simulator.config.ScenarioException.Problem;

/**
 * The figures of an instrument table (F-010 R-03) as text, by symbol and
 * column, for a reader that wants the table's own figures rather than the
 * scenario built from them, such as the report setting the table's
 * targets beside what it measured (F-010 R-08). The table is read as the
 * scenario reads it; its problems were reported when the scenario was
 * loaded, so a row that cannot be read is left out here.
 */
public final class InstrumentFigures {

    private InstrumentFigures() { }

    /**
     * Every row of a table: symbol to column to figure, in the table's order.
     *
     * @param table the instrument table's file
     * @return the rows that could be read, by symbol
     * @throws IOException if the file cannot be read
     */
    public static Map<String, Map<String, String>> read(final Path table) throws IOException {
        Objects.requireNonNull(table, "table");
        final List<Problem> problems = new ArrayList<>();
        final InstrumentTable parsed = InstrumentTable.parse(table.getFileName().toString(),
                Files.readString(table, StandardCharsets.UTF_8), "", problems);
        final Map<String, Map<String, String>> rows = new LinkedHashMap<>();
        for (final InstrumentTable.Row row : parsed.rows()) {
            rows.put(row.symbol(), Map.copyOf(row.figures()));
        }
        return rows;
    }

    /**
     * A figure as a number, or {@code null} if the table has no such
     * column for the symbol or the figure is not a number.
     *
     * @param figures the table, as {@link #read} gives it
     * @param symbol  the instrument
     * @param column  the column
     * @return the figure, or {@code null}
     */
    public static @Nullable Double number(final Map<String, Map<String, String>> figures, final String symbol,
                                          final String column) {
        final Map<String, String> row = figures.get(symbol);
        final String text = row == null ? null : row.get(column);
        if (text == null || text.isBlank()) {
            return null;
        }
        try {
            return Double.valueOf(text.trim());
        } catch (final NumberFormatException e) {
            return null;
        }
    }
}
