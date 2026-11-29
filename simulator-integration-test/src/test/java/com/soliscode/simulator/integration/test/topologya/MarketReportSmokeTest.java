/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.integration.test.topologya;

import java.util.List;
import java.util.concurrent.TimeUnit;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.soliscode.simulator.agents.core.ScenarioAgents;
import com.soliscode.simulator.app.LocalScenario;
import com.soliscode.simulator.connector.ArtioConnectorBootstrap;
import com.soliscode.simulator.report.InstrumentLine;
import com.soliscode.simulator.report.MarketTape;
import com.soliscode.simulator.report.Report;
import com.soliscode.simulator.report.ReportSettings;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The market tape against the embedded market (F-010 R-08, AC-09): the
 * two-instrument scenario runs with the tape in front of the fixture's
 * fill ledger, and the trades and volume the tape counts, once a trade,
 * agree with the ledger, which counts every fill report on both sides.
 * Both instruments are observed and quoted.
 */
final class MarketReportSmokeTest {

    private static final String SCENARIO = "scenarios/two-instruments.yaml";
    private static final long RUN_NANOS = TimeUnit.SECONDS.toNanos(10);
    private static final long STEP_NANOS = TimeUnit.MILLISECONDS.toNanos(50);

    @Nullable private TopologyAFixture fixture;

    @AfterEach
    void stop() {
        final TopologyAFixture f = fixture;
        if (f != null) {
            f.close();
        }
    }

    @Test
    void theTapeShouldCountTheTradesTheLedgerSees() {
        final TopologyAFixture f = TopologyAFixture.startWithoutConnectors(
                ArtioConnectorBootstrap.BootstrapConfig.defaults());
        fixture = f;
        final MarketTape[] tape = new MarketTape[1];
        f.tap(ledger -> {
            tape[0] = new MarketTape(ledger, List.of("AAPL", "MSFT"), List.of(1.0, 1.0),
                    f.scheduler().currentTime(), TimeUnit.SECONDS.toNanos(1), ReportSettings.DEFAULT_SESSION_NANOS);
            return tape[0];
        });
        final LocalScenario scenario = f.assemble(SCENARIO);
        for (final ScenarioAgents.Member member : scenario.members()) {
            f.register(member.agent());
        }
        scenario.startObservations();

        f.runPaced(RUN_NANOS, STEP_NANOS);
        final long end = f.scheduler().currentTime();
        // Closing logs every session out, so that no event is still on its way to the ledger or the tape.
        f.close();
        fixture = null;
        final Report report = tape[0].report(end, false);

        long trades = 0L;
        long volume = 0L;
        for (final InstrumentLine line : report.run()) {
            trades += line.trades();
            volume += line.volume();
            assertThat(line.observed()).as("%s observed", line.symbol()).isTrue();
            assertThat(line.spreadTicks()).as("%s spread", line.symbol()).isPositive();
            assertThat(line.quotedFraction()).as("%s quoted", line.symbol()).isGreaterThan(0.5);
        }
        assertThat(trades).as("trades").isPositive();
        assertThat(trades * 2).as("each trade's two fill reports, as the ledger counts them")
                .isEqualTo(f.ledger().fills());
        assertThat(volume * 2).as("the quantity of both sides").isEqualTo(f.ledger().tradedQuantity());
    }
}
