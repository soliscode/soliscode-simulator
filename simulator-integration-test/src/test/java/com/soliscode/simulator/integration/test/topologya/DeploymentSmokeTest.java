/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.integration.test.topologya;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.LongStream;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.simulator.app.ArtioMarketLink;
import com.soliscode.simulator.app.StopSignal;
import com.soliscode.simulator.cli.SimulatorCli;
import com.soliscode.simulator.connector.ArtioConnectorBootstrap;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Deployment smoke (F-009): one scenario file, unchanged, run through
 * the {@code run} command against the embedded market under two
 * deployment files that differ in which session each agent uses and in
 * how market data is requested. Only the deployment changes.
 */
final class DeploymentSmokeTest {

    private static final Logger LOG = LoggerFactory.getLogger(DeploymentSmokeTest.class);
    private static final String SCENARIO = "scenarios/two-instruments-short.yaml";
    private static final Pattern TRADED = Pattern.compile("traded=(\\d+)");
    private static final Pattern FILLS = Pattern.compile("fills=(\\d+)");

    @TempDir
    private Path directory;
    @Nullable private TopologyAFixture fixture;
    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private final ByteArrayOutputStream err = new ByteArrayOutputStream();

    @AfterEach
    void stopMarket() {
        final TopologyAFixture f = fixture;
        if (f != null) {
            f.close();
        }
    }

    @Test
    void runsUnderADeploymentOfDefaults() throws IOException {
        final List<String> lines = runUnder("deployments/plain.yaml");

        assertThat(lines.subList(1, 4)).allMatch(line -> line.contains(" oe=fix-4.4 md=fix-4.4 "));
        assertThat(lines.get(1)).startsWith("  SIM_AGENT1 ").contains("market_maker[0]");
        assertThat(lines.get(2)).startsWith("  SIM_AGENT2 ").contains("sharper[0]");
        assertThat(lines.get(3)).startsWith("  SIM_AGENT3 ").contains("duller[0]");
    }

    /**
     * F-009 AC-17, F-003 AC-77 (T-0136): the market maker's market data on
     * FIX 4.4 and the value traders' on FIX 5.0 SP2 over FIXT.1.1, the
     * market told to take theirs so, and refusing a BeginString other than
     * its binding's. A value trader trades only on the market data it
     * receives, so trading in both instruments shows that theirs came over
     * FIXT.1.1.
     */
    @Test
    void runsAMixedRunWithTheValueTradersMarketDataOnFix50Sp2() throws IOException {
        final List<String> lines = runUnder("deployments/mixed-protocols.yaml",
                "--market.md-fix.dialects.[SIM_AGENT2.MD]=fix.5.0sp2.standard",
                "--market.md-fix.dialects.[SIM_AGENT3.MD]=fix.5.0sp2.standard");

        assertThat(lines.get(1)).startsWith("  SIM_AGENT1 ").contains(" oe=fix-4.4 md=fix-4.4 ");
        assertThat(lines.get(2)).startsWith("  SIM_AGENT2 ").contains(" oe=fix-4.4 md=fix-5.0sp2 ");
        assertThat(lines.get(3)).startsWith("  SIM_AGENT3 ").contains(" oe=fix-4.4 md=fix-5.0sp2 ");
    }

    /**
     * F-009 AC-20, F-003 R-33 (T-0138): the value traders' order entry on
     * FIXP 1.1 with the market's SBE schema, against the market with binary
     * order entry on, which takes SIM_AGENT2.OE and SIM_AGENT3.OE as FIXP
     * sessions. Their market data, and the maker's sessions, are FIX 4.4.
     * Everything the value traders traded they traded with the maker, and
     * their fills came over FIXP, the only order entry they have.
     */
    @Test
    void runsWithTheValueTradersOrderEntryOnFixp() throws IOException {
        // The fixture's market keeps a clock of its own, which a market already running does not tell `run`:
        // its Negotiate and Establish are stamped in this machine's time, months from the market's, which
        // refuses a timestamp more than its skew away (release 0.1.35, 30 s by default).
        final List<String> lines = runUnder("deployments/fixp-order-entry.yaml", true,
                "--market.order-entry.fixp.timestamp-skew=3650d");

        assertThat(lines.get(1)).startsWith("  SIM_AGENT1 ").contains(" oe=fix-4.4 md=fix-4.4 ");
        assertThat(lines.get(2)).startsWith("  SIM_AGENT2 ").contains(" oe=fixp-1.1 md=fix-4.4 ");
        assertThat(lines.get(3)).startsWith("  SIM_AGENT3 ").contains(" oe=fixp-1.1 md=fix-4.4 ");
        for (final String line : lines.subList(2, 4)) {
            final Matcher fills = FILLS.matcher(line);
            assertThat(fills.find()).as(line).isTrue();
            assertThat(Long.parseLong(fills.group(1))).as("fills over FIXP of %s", line).isPositive();
        }
    }

    @Test
    void runsUnderADeploymentThatRenamesTheAgentsAndCombinesMarketDataRequests() throws IOException {
        final List<String> lines = runUnder("deployments/renamed-combined.yaml");

        // The maker is named outright. The pattern numbers every agent from 0, so the value
        // traders, second and third in the scenario, are 1 and 2.
        assertThat(lines.get(1)).startsWith("  SIM_AGENT3 ").contains("market_maker[0]");
        assertThat(lines.get(2)).startsWith("  SIM_AGENT1 ").contains("sharper[0]");
        assertThat(lines.get(3)).startsWith("  SIM_AGENT2 ").contains("duller[0]");
    }

    /** Run the scenario under one deployment and check what every deployment must give. */
    private List<String> runUnder(final String deploymentResource, final String... marketArgs) throws IOException {
        return runUnder(deploymentResource, false, marketArgs);
    }

    /** As {@link #runUnder(String, String...)}, against the market with binary order entry on if {@code fixp}. */
    private List<String> runUnder(final String deploymentResource, final boolean fixp, final String... marketArgs)
            throws IOException {
        final TopologyAFixture f = fixp
                ? TopologyAFixture.startFixpWithoutConnectors(ArtioConnectorBootstrap.BootstrapConfig.defaults(),
                        marketArgs)
                : TopologyAFixture.startWithoutConnectors(ArtioConnectorBootstrap.BootstrapConfig.defaults(),
                        marketArgs);
        fixture = f;
        final Path scenario = copy(SCENARIO, text -> text);
        final Path deployment = copy(deploymentResource, text -> text
                .replace("FIXP_PORT", Integer.toString(f.fixpPort()))
                .replace("OE_PORT", Integer.toString(f.orderEntryPort()))
                .replace("MD_PORT", Integer.toString(f.marketDataPort())));

        final int status = SimulatorCli.execute(
                new String[] {"run", scenario.toString(), deployment.toString()},
                new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8),
                new StopSignal(), ArtioMarketLink::connect);
        final String printed = out.toString(StandardCharsets.UTF_8);
        LOG.info("Deployment smoke under {}: exit={} output:\n{}{}", deploymentResource, status, printed,
                err.toString(StandardCharsets.UTF_8));

        assertThat(err.toString(StandardCharsets.UTF_8)).isEmpty();
        assertThat(status).isEqualTo(SimulatorCli.EXIT_OK);
        final List<String> lines = printed.lines().toList();
        assertThat(lines).hasSize(4);
        assertThat(lines.get(0)).matches("Scenario two-instruments-short ran 6\\.000 s of simulated time"
                + " in \\d+\\.\\d{3} s and reached its duration\\.");
        final long[] traded = TRADED.matcher(printed).results().mapToLong(m -> Long.parseLong(m.group(1))).toArray();
        assertThat(traded[0]).as("the maker traded").isPositive();
        assertThat(traded[0]).as("everything the value traders traded, they traded with the maker")
                .isEqualTo(traded[1] + traded[2]);
        // Market data reached the value traders for both instruments, or they could not have traded
        // both. Who ends on which side is the business of the price-discovery smokes, not of this one.
        for (final String instrument : List.of("AAPL", "MSFT")) {
            final long[] positions = Pattern.compile(instrument + "=(-?\\d+)").matcher(printed).results()
                    .mapToLong(m -> Long.parseLong(m.group(1))).toArray();
            assertThat(positions).as("a position in %s for each of the three agents", instrument).hasSize(3);
            assertThat(LongStream.of(positions).anyMatch(position -> position != 0L))
                    .as("%s was traded: someone ends with a position in it", instrument).isTrue();
            assertThat(LongStream.of(positions).sum())
                    .as("positions in %s across the three agents net to zero", instrument).isZero();
        }
        for (final String session : List.of("SIM_AGENT1", "SIM_AGENT2", "SIM_AGENT3")) {
            f.awaitNoOrderEntrySession(session + ".OE");
            assertThat(f.dropSessionFromMarket(session + ".OE")).as("%s.OE still logged on", session).isFalse();
        }
        if (fixp) {
            f.awaitNoFixpConnection();
            for (final String session : TopologyAFixture.FIXP_AGENTS) {
                assertThat(f.marketFixpMessagesTaken(session + ".OE"))
                        .as("messages the market took in on %s.OE over FIXP", session).isPositive();
            }
        }
        return lines;
    }

    private Path copy(final String resource, final UnaryOperator<String> edit) throws IOException {
        final Path file = directory.resolve(Path.of(resource).getFileName().toString());
        try (InputStream in = DeploymentSmokeTest.class.getClassLoader().getResourceAsStream(resource)) {
            assertThat(in).as("resource %s", resource).isNotNull();
            Files.writeString(file, edit.apply(new String(in.readAllBytes(), StandardCharsets.UTF_8)));
        }
        return file;
    }
}
