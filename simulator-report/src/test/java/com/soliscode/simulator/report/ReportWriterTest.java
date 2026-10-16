package com.soliscode.simulator.report;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link ReportWriter}: the whole run with the table's
 * targets beside it, interval rows appended, the summary, and a failure
 * to write that does not throw.
 */
final class ReportWriterTest {

    private static final long SECOND = 1_000_000_000L;

    @TempDir
    private Path directory;

    @Test
    void shouldWriteEachInstrumentBesideItsTargets() throws IOException {
        final ReportWriter writer = new ReportWriter(directory, Map.of(
                "AAA", Map.of("symbol", "AAA", "price", "100.00", "spread_bps", "2", "daily_volatility_pct", "1.5")));

        assertThat(writer.write(report(SECOND, 2 * SECOND), true)).isTrue();
        assertThat(writer.write(report(2 * SECOND, 3 * SECOND), true)).isTrue();

        final List<String> run = Files.readAllLines(directory.resolve(ReportWriter.INSTRUMENTS));
        assertThat(run).hasSize(3);
        assertThat(run.get(0)).startsWith("from_s,to_s,symbol,observed,trades,volume,last_price,price_target,");
        assertThat(run.get(1)).isEqualTo("0.000,3.000,AAA,true,4,400,101.0000,100.0000,1.000,100.5000,2.000,"
                + "3.000,2.000,1.500,50.0,90.0,3.000,1.500,2.000,12");
        assertThat(run.get(2)).isEqualTo("0.000,3.000,BBB,false,0,0,,,,,,,,,,0.0,,,,0");
        final List<String> intervals = Files.readAllLines(directory.resolve(ReportWriter.INTERVALS));
        assertThat(intervals).hasSize(5);
        assertThat(intervals.get(1)).startsWith("1.000,2.000,AAA,");
        assertThat(intervals.get(3)).startsWith("2.000,3.000,AAA,");
        assertThat(Files.readString(directory.resolve(ReportWriter.SUMMARY)))
                .contains("Report from 0.000 s to 3.000 s of simulated time: 2 instrument(s), 4 trade(s), 400 traded.")
                .contains("Unobserved (nobody subscribed): BBB")
                .contains("spread / table spread:        min 1.50, median 1.50");
    }

    @Test
    void aFailureToWriteShouldBeReportedNotThrown() throws IOException {
        final Path file = Files.writeString(directory.resolve("not-a-directory"), "x");

        assertThat(new ReportWriter(file, Map.of()).write(report(0L, SECOND), true)).isFalse();
    }

    private static Report report(final long intervalStart, final long at) {
        final InstrumentLine aaa = new InstrumentLine("AAA", true, 4, 400, 101.0, 100.5, 2.0, 3.0, 50.0, 0.9, 3.0,
                12);
        final InstrumentLine bbb = new InstrumentLine("BBB", false, 0, 0, Double.NaN, Double.NaN, Double.NaN,
                Double.NaN, Double.NaN, 0.0, Double.NaN, 0);
        return new Report(0L, intervalStart, at, 30 * SECOND, ReportSettings.DEFAULT_SESSION_NANOS,
                List.of(aaa, bbb), List.of(aaa, bbb));
    }
}
