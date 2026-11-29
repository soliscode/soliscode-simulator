/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.config;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import org.jspecify.annotations.Nullable;

import com.soliscode.simulator.config.ScenarioException.Problem;

/**
 * An instrument table (F-010 R-03): CSV with a header row, one row per
 * instrument. {@code symbol} and {@code price} are required columns;
 * every other column is a figure a scenario's parameters may refer to.
 * Blank lines and lines starting with {@code #} are ignored, so the
 * file can say where its figures came from. A field may be quoted with
 * double quotes, and a quote inside one is written twice.
 *
 * <p>Reading checks the structure — the header, the field count of each
 * row, that every symbol is given once — and leaves the figures as text:
 * whether a figure must be a number depends on whether a parameter
 * refers to it, which the scenario decides.
 */
final class InstrumentTable {

    static final String SYMBOL = "symbol";
    static final String PRICE = "price";

    private final String name;
    private final List<String> columns;
    private final List<Row> rows;
    private final Map<String, Row> bySymbol = new HashMap<>();

    private InstrumentTable(final String nameArg, final List<String> columnsArg, final List<Row> rowsArg) {
        this.name = nameArg;
        this.columns = List.copyOf(columnsArg);
        this.rows = List.copyOf(rowsArg);
        for (final Row row : rows) {
            bySymbol.put(row.symbol(), row);
        }
    }

    /**
     * Parse a table, adding a problem for each structural fault. A table
     * with faults still yields the rows that could be read, so that the
     * scenario's own problems are found in the same attempt.
     *
     * @param nameArg  what to call the table in messages, e.g. its file name
     * @param text     the file's contents
     * @param at       where the scenario refers to the table, for problems
     * @param problems where problems are added
     */
    static InstrumentTable parse(final String nameArg, final String text, final String at,
                                 final List<Problem> problems) {
        final String[] lines = text.split("\r?\n", -1);
        List<String> header = null;
        final List<Row> rows = new ArrayList<>();
        final Map<String, Integer> firstLine = new LinkedHashMap<>();
        for (int i = 0; i < lines.length; i++) {
            final String line = lines[i];
            final int lineNumber = i + 1;
            if (line.isBlank() || line.stripLeading().startsWith("#")) {
                continue;
            }
            final List<String> fields = fields(line);
            if (fields == null) {
                problems.add(new Problem(at, nameArg + " line " + lineNumber + ": a quoted field is not closed"));
                continue;
            }
            if (header == null) {
                header = header(nameArg, fields, at, problems);
                continue;
            }
            final Row row = row(nameArg + " line " + lineNumber, lineNumber, header, fields, firstLine, at,
                    problems);
            if (row != null) {
                rows.add(row);
            }
        }
        if (header == null) {
            problems.add(new Problem(at, nameArg + " has no header row; it needs at least the columns "
                    + SYMBOL + " and " + PRICE));
            return new InstrumentTable(nameArg, List.of(), List.of());
        }
        if (rows.isEmpty() && header.contains(SYMBOL)) {
            problems.add(new Problem(at, nameArg + " has no instruments"));
        }
        return new InstrumentTable(nameArg, header, rows);
    }

    /**
     * One line's row, or {@code null} if it has the wrong number of
     * fields, no symbol, or a symbol an earlier line gave, each a problem
     * but for no symbol where the header has no such column.
     */
    private static @Nullable Row row(final String where, final int lineNumber, final List<String> header,
                                     final List<String> fields, final Map<String, Integer> firstLine,
                                     final String at, final List<Problem> problems) {
        if (fields.size() != header.size()) {
            problems.add(new Problem(at, where + ": " + fields.size() + " field(s) where the header has "
                    + header.size()));
            return null;
        }
        final Map<String, String> figures = new LinkedHashMap<>();
        for (int c = 0; c < header.size(); c++) {
            figures.put(header.get(c), fields.get(c).trim());
        }
        final String symbol = figures.getOrDefault(SYMBOL, "");
        if (symbol.isEmpty()) {
            if (header.contains(SYMBOL)) {
                problems.add(new Problem(at, where + ": no symbol"));
            }
            return null;
        }
        final Integer first = firstLine.putIfAbsent(symbol, lineNumber);
        if (first != null) {
            problems.add(new Problem(at, where + ": symbol " + symbol + " is repeated; first given on line "
                    + first));
            return null;
        }
        return new Row(symbol, lineNumber, figures);
    }

    private static List<String> header(final String nameArg, final List<String> fields, final String at,
                                       final List<Problem> problems) {
        final List<String> header = new ArrayList<>();
        for (final String field : fields) {
            final String column = field.trim();
            if (column.isEmpty()) {
                problems.add(new Problem(at, nameArg + " header: column " + (header.size() + 1) + " has no name"));
            } else if (header.contains(column)) {
                problems.add(new Problem(at, nameArg + " header: column " + column + " is repeated"));
            }
            header.add(column);
        }
        for (final String required : List.of(SYMBOL, PRICE)) {
            if (!header.contains(required)) {
                problems.add(new Problem(at, nameArg + " header: the required column " + required
                        + " is missing; the columns are " + header));
            }
        }
        return header;
    }

    /** The fields of one line, or {@code null} if a quoted field is not closed. */
    private static @Nullable List<String> fields(final String line) {
        final List<String> fields = new ArrayList<>();
        final StringBuilder field = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < line.length(); i++) {
            final char c = line.charAt(i);
            if (quoted) {
                if (c == '"' && i + 1 < line.length() && line.charAt(i + 1) == '"') {
                    field.append('"');
                    i++;
                } else if (c == '"') {
                    quoted = false;
                } else {
                    field.append(c);
                }
            } else if (c == '"') {
                quoted = true;
            } else if (c == ',') {
                fields.add(field.toString());
                field.setLength(0);
            } else {
                field.append(c);
            }
        }
        if (quoted) {
            return null;
        }
        fields.add(field.toString());
        return fields;
    }

    String name() {
        return name;
    }

    List<String> columns() {
        return columns;
    }

    /** The rows that could be read, in file order. */
    List<Row> rows() {
        return rows;
    }

    /** The row of a symbol, or {@code null}. */
    @Nullable Row row(final String symbol) {
        return bySymbol.get(symbol);
    }

    /**
     * One instrument's row.
     *
     * @param symbol  the {@code symbol} column
     * @param line    the line of the file it is on, from one
     * @param figures every column's text, by column name
     */
    record Row(String symbol, int line, Map<String, String> figures) {

        private static final Pattern NUMBER = Pattern.compile("[-+]?(\\d+(\\.\\d*)?|\\.\\d+)([eE][-+]?\\d+)?");

        Row {
            figures = Map.copyOf(figures);
        }

        /** The column's figure exactly as written, or {@code null} if it is empty or not a number. */
        @Nullable BigDecimal decimal(final String column) {
            final String text = figures.get(column);
            return text == null || !NUMBER.matcher(text).matches() ? null : new BigDecimal(text);
        }

        /** The column's figure as a number, or {@code null} if it is empty or not a number. */
        @Nullable Double number(final String column) {
            final String text = figures.get(column);
            if (text == null || !NUMBER.matcher(text).matches()) {
                return null;
            }
            final double value = Double.parseDouble(text);
            return Double.isFinite(value) ? value : null;
        }
    }
}
