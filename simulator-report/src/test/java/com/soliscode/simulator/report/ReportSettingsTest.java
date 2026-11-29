/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.report;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The report's settings (F-010 R-08): the defaults, the copies, and the times refused. */
final class ReportSettingsTest {

    private static final Path DIRECTORY = Path.of("report");

    @Test
    void aReportToADirectoryTakesTheDefaultIntervalsAndEachCopyReplacesOneTime() {
        final ReportSettings settings = ReportSettings.in(DIRECTORY, Map.of());

        assertThat(settings.directory()).isEqualTo(DIRECTORY);
        assertThat(settings.intervalNanos()).isEqualTo(ReportSettings.DEFAULT_INTERVAL_NANOS);
        assertThat(settings.returnIntervalNanos()).isEqualTo(ReportSettings.DEFAULT_RETURN_INTERVAL_NANOS);
        assertThat(settings.sessionNanos()).isEqualTo(ReportSettings.DEFAULT_SESSION_NANOS);
        final ReportSettings shorter = settings.withIntervalNanos(60_000_000_000L);
        assertThat(shorter.intervalNanos()).isEqualTo(60_000_000_000L);
        assertThat(shorter.sessionNanos()).isEqualTo(ReportSettings.DEFAULT_SESSION_NANOS);
        final ReportSettings day = settings.withSessionNanos(3_600_000_000_000L);
        assertThat(day.sessionNanos()).isEqualTo(3_600_000_000_000L);
        assertThat(day.intervalNanos()).isEqualTo(ReportSettings.DEFAULT_INTERVAL_NANOS);
    }

    @Test
    void theTargetsAreCopied() {
        final Map<String, Map<String, String>> targets = new HashMap<>();
        targets.put("BOND", Map.of("spread_bps", "5"));

        final ReportSettings settings = ReportSettings.in(DIRECTORY, targets);
        targets.put("OTHER", Map.of());

        assertThat(settings.targets()).containsOnlyKeys("BOND");
        assertThatThrownBy(() -> settings.targets().put("OTHER", Map.of()))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void anIntervalAReturnIntervalOrASessionNotPositiveIsRefused() {
        final Map<String, Map<String, String>> none = Map.of();

        assertThatThrownBy(() -> new ReportSettings(DIRECTORY, 0L, 1L, 1L, none))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ReportSettings(DIRECTORY, 1L, -1L, 1L, none))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ReportSettings(DIRECTORY, 1L, 1L, 0L, none))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ReportSettings.in(DIRECTORY, none).withSessionNanos(0L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(new ReportSettings(DIRECTORY, 1L, 1L, 1L, none).intervalNanos()).isEqualTo(1L);
    }

    @Test
    void aReportWithoutADirectoryIsRefused() {
        assertThatThrownBy(() -> ReportSettings.in(null, Map.of()))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("directory");
    }
}
