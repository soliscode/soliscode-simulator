/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.app;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;
import java.util.function.Function;

import org.assertj.core.api.InstanceOfAssertFactories;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.CancelRequest;
import com.soliscode.simulator.agent.api.ClOrdId;
import com.soliscode.simulator.agent.api.DealerQuote;
import com.soliscode.simulator.agent.api.ExecType;
import com.soliscode.simulator.agent.api.ExecutionReportEvent;
import com.soliscode.simulator.agent.api.KernelHandle;
import com.soliscode.simulator.agent.api.MailboxSink;
import com.soliscode.simulator.agent.api.MarketConnector;
import com.soliscode.simulator.agent.api.MarketConnectorState;
import com.soliscode.simulator.agent.api.MarketDataSubscriptionRequest;
import com.soliscode.simulator.agent.api.Order;
import com.soliscode.simulator.agent.api.QuoteAcceptance;
import com.soliscode.simulator.agent.api.QuoteId;
import com.soliscode.simulator.agent.api.QuoteReqId;
import com.soliscode.simulator.agent.api.QuoteStatusReqId;
import com.soliscode.simulator.agent.api.ReplaceRequest;
import com.soliscode.simulator.agent.api.RfqRequest;
import com.soliscode.simulator.agent.api.Side;
import com.soliscode.simulator.config.Deployment;
import com.soliscode.simulator.config.Scenario;
import com.soliscode.simulator.config.ScenarioLoader;
import com.soliscode.simulator.kernel.WallClockPacer;
import com.soliscode.simulator.report.ReportSettings;
import com.soliscode.simulator.report.ReportWriter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Unit tests for {@link ScenarioRunner} with no market: connectors that
 * fill every order at once, and a wall clock on which waiting takes no
 * time. They cover when a run ends, the order it shuts down in, what it
 * reports, and each way it refuses to start.
 */
final class ScenarioRunnerTest {

    private static final long SECOND = 1_000_000_000L;
    /** How late the fake market's late answers come, of real time. */
    private static final long LATE_NANOS = 300_000_000L;
    private static final String SCENARIO = """
            schema_version: 1
            scenario: { id: runner%s }
            instruments:
              - { id: AAPL, starting_price: 100 }
              - { id: MSFT, starting_price: 400 }
            populations:
              makers:
                kind: MarketMakerAgent
                count: 1
                instruments: ALL
                parameters: { half_spread_ticks: 2, quote_size: 100, inventory_limit: 100000 }
              noise:
                kind: NoiseAgent
                count: 2
                instruments: ALL
                parameters: { wakeup_rate_hz: 20, order_size: 5, order_type: LIMIT }
            """;

    private static final String RFQ_SCENARIO = """
            schema_version: 1
            scenario: { id: rfq, seed: 7 }
            instruments:
              - { id: UST10Y, tick_size: 0.00390625, starting_price: 100, fundamental: { kappa: 0, sigma_s: 0.01 } }
            populations:
              clients:
                kind: RfqRequesterAgent
                count: 1
                instruments: ALL
                parameters: { request_rate_hz: 1, order_size: 1000, max_position: 5000, max_cost_ticks: 3 }
                private_signal: { sigma_n: 0, observation_rate_hz: 1 }
              dealers:
                kind: RfqDealerAgent
                count: 1
                instruments: ALL
                parameters: { half_spread_ticks: 2, reference_size: 1000, inventory_limit: 10000 }
                private_signal: { sigma_n: 0, observation_rate_hz: 1 }
              noise:
                kind: NoiseAgent
                count: 1
                instruments: ALL
                parameters: { wakeup_rate_hz: 1, order_size: 5, order_type: LIMIT }
            """;

    private final List<String> log = new CopyOnWriteArrayList<>();
    private final FakeLink link = new FakeLink();
    private final FakeWallClock wall = new FakeWallClock();
    private final StopSignal stop = new StopSignal();

    @Test
    void shouldRunABoundedScenarioToItsDurationAndReportWhatHappened() {
        final RunSummary summary = runner().run(scenario(", duration: 2s"), link, stop);

        assertThat(summary.scenarioId()).isEqualTo("runner");
        assertThat(summary.simulatedNanos()).isEqualTo(2 * SECOND);
        assertThat(summary.stoppedOnSignal()).isFalse();
        assertThat(wall.now).as("paced against the wall clock").isEqualTo(2 * SECOND);

        assertThat(summary.agents()).extracting(RunSummary.AgentLine::agentId)
                .as("sessions numbered in the scenario's order").containsExactly("TEST7", "TEST8", "TEST9");
        assertThat(summary.agents()).extracting(RunSummary.AgentLine::population)
                .containsExactly("makers", "noise", "noise");
        assertThat(summary.agents()).extracting(RunSummary.AgentLine::kind)
                .containsExactly("MarketMakerAgent", "NoiseAgent", "NoiseAgent");
        final RunSummary.AgentLine firstNoise = summary.agents().get(1);
        assertThat(firstNoise.fills()).as("about twenty arrivals a second for two seconds, each filled").isPositive();
        assertThat(firstNoise.tradedQuantity()).as("five shares a fill").isEqualTo(5L * firstNoise.fills());
        assertThat(firstNoise.positions()).containsOnlyKeys("AAPL");
        assertThat(summary.agents().get(2).positions()).as("noise agents are dealt one instrument each")
                .containsOnlyKeys("MSFT");
        assertThat(summary.agents().get(0).positions()).containsOnlyKeys("AAPL", "MSFT");
        assertThat(summary.totalFills()).isEqualTo(link.fillsSent.get());
        assertThat(summary.describe()).contains("reached its duration").contains("TEST8").contains("fills=");
    }

    /**
     * F-009 R-11 (T-0136): the summary gives each agent's protocols, and a
     * link that speaks only FIX 4.4 refuses another rather than open FIX
     * 4.4 sessions under its name.
     */
    @Test
    void eachAgentsProtocolsShouldReachTheSummaryAndALinkThatLacksOneShouldRefuseIt() {
        final RunSummary summary = runner().run(scenario(", duration: 1s"), link, stop);
        assertThat(summary.agents()).extracting(RunSummary.AgentLine::protocols)
                .containsOnly(Deployment.AgentProtocols.FIX_4_4);
        assertThat(summary.describe()).contains("TEST8 ").contains(" oe=fix-4.4 md=fix-4.4  fills=");

        final Deployment.AgentProtocols fixt = new Deployment.AgentProtocols(Deployment.Protocol.FIX_4_4,
                new Deployment.Protocol("fix-5.0sp2", Map.of()));
        final ScenarioRunner mixed = new ScenarioRunner(ScenarioRunner.Options.defaults().withSessions("TEST", 7)
                .withProtocols(scenario -> List.of(Deployment.AgentProtocols.FIX_4_4, fixt, fixt)), wall);
        assertThatThrownBy(() -> mixed.run(scenario(", duration: 1s"), new FakeLink(), new StopSignal()))
                .hasStackTraceContaining("this market link speaks only FIX 4.4, with no settings, not ")
                .hasStackTraceContaining("fix-5.0sp2").hasStackTraceContaining(" for TEST8");
    }

    @Test
    void aRunThatFallsBehindTheWallClockShouldSaySoInItsSummary() {
        // After five steps the wall clock jumps three seconds, as if the machine had stalled: the
        // run is 2.95 s behind at the end of the next step, and never waits again.
        wall.afterParks(5, () -> wall.now += 3 * SECOND);

        final RunSummary summary = runner().run(scenario(", duration: 2s"), link, stop);

        assertThat(summary.simulatedNanos()).isEqualTo(2 * SECOND);
        assertThat(summary.wallNanos()).isEqualTo(3_250_000_000L);
        assertThat(summary.mostBehindNanos()).isEqualTo(2_950_000_000L);
        assertThat(summary.fellBehind()).isTrue();
        assertThat(summary.describe().lines().toList()).first(InstanceOfAssertFactories.STRING)
                .isEqualTo("Scenario runner ran 2.000 s of simulated time in 3.250 s and reached its duration.");
        assertThat(summary.describe()).contains("fell behind the wall clock by as much as 2.950 s");
    }

    @Test
    void aRunThatKeepsPaceShouldNotSayItFellBehind() {
        final RunSummary summary = runner().run(scenario(", duration: 2s"), link, stop);

        assertThat(summary.mostBehindNanos()).isZero();
        assertThat(summary.fellBehind()).isFalse();
        assertThat(summary.describe()).doesNotContain("fell behind");
    }

    @Test
    void shouldReportOnTheInstrumentsAtEachIntervalAndAtTheEnd(@TempDir final Path directory) throws IOException {
        final ScenarioRunner reporting = new ScenarioRunner(ScenarioRunner.Options.defaults().withSessions("TEST", 7)
                .withReport(ReportSettings.in(directory, Map.of()).withIntervalNanos(SECOND / 2)), wall);

        reporting.run(scenario(", duration: 2s"), link, stop);

        final List<String> intervals = Files.readAllLines(directory.resolve(ReportWriter.INTERVALS));
        assertThat(intervals.get(0)).startsWith("from_s,to_s,symbol,");
        assertThat(intervals.size() - 1).as("two instruments, every half second and at the end")
                .isGreaterThanOrEqualTo(8);
        assertThat(intervals.get(1)).startsWith("0.000,0.500,AAPL,");
        final List<String> run = Files.readAllLines(directory.resolve(ReportWriter.INSTRUMENTS));
        assertThat(run).hasSize(3);
        assertThat(run.get(1)).startsWith("0.000,2.000,AAPL,");
        assertThat(run.get(2)).startsWith("0.000,2.000,MSFT,");
        assertThat(directory.resolve(ReportWriter.SUMMARY)).exists();
    }

    @Test
    void aLinkLostMidRunShouldEndTheRunWithTheCause(@TempDir final Path directory) {
        wall.afterParks(10, () -> link.lose("the FIX runtime lost its Aeron media driver"));
        final ScenarioRunner reporting = new ScenarioRunner(ScenarioRunner.Options.defaults().withSessions("TEST", 7)
                .withReport(ReportSettings.in(directory, Map.of())), wall);

        assertThatThrownBy(() -> reporting.run(scenario(""), link, stop))
                .isInstanceOf(ScenarioRunException.class)
                .hasMessage("the FIX runtime lost its Aeron media driver");
        assertThat(stop.isRequested()).isTrue();
        assertThat(log).contains("close link");
        assertThat(directory.resolve(ReportWriter.INSTRUMENTS)).as("the report of what ran").exists();
    }

    /**
     * T-0122, T-0136: a scenario with RFQ reports on its RFQ agents by
     * role, as dealer and as client, and on no other agent; every agent is
     * described, with its sessions' protocols, to the report on agents.
     */
    @Test
    void anRfqScenariosReportShouldNameItsRfqAgentsByRole(@TempDir final Path directory) throws IOException {
        stop.request();
        final ScenarioRunner reporting = new ScenarioRunner(ScenarioRunner.Options.defaults().withSessions("TEST", 7)
                .withReport(ReportSettings.in(directory, Map.of())), wall);

        reporting.run(ScenarioLoader.parse("rfq", RFQ_SCENARIO), link, stop);

        assertThat(Files.readAllLines(directory.resolve(ReportWriter.AGENTS))).containsSubsequence(
                "TEST7,clients,0,RfqRequesterAgent,fix-4.4,fix-4.4,0",
                "TEST8,dealers,0,RfqDealerAgent,fix-4.4,fix-4.4,0",
                "TEST9,noise,0,NoiseAgent,fix-4.4,fix-4.4,0");
        final List<String> dealers = Files.readAllLines(directory.resolve(ReportWriter.RFQ_DEALERS));
        assertThat(dealers).as("the dealer, and neither the client nor the noise trader").hasSize(2);
        assertThat(dealers.get(1)).startsWith("TEST8,dealers,,0,");
    }

    @Test
    void optionsShouldRefuseAStepTimeoutThreadCountOrLimitThatIsNotPositive() {
        final Function<Scenario, List<String>> names = scenario -> List.of();

        assertThat(new ScenarioRunner.Options(names, 1L, 1L, 1, null, 1L, false).kernelThreads()).isEqualTo(1);
        assertThatThrownBy(() -> new ScenarioRunner.Options(names, 0L, 1L, 1, null, 1L, false))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("must be positive");
        assertThatThrownBy(() -> new ScenarioRunner.Options(names, 1L, 0L, 1, null, 1L, false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ScenarioRunner.Options(names, 1L, 1L, 0, null, 1L, false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ScenarioRunner.Options(names, 1L, 1L, 1, null, 0L, false))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aRunWithWhichNoAgentHoldsItsSessionsShouldFailOnceTheLimitPasses() {
        // After a second every connector is reconnecting, as against a market that has stopped answering.
        wall.afterParks(20, () -> link.allDown = true);
        final ScenarioRunner limited = new ScenarioRunner(ScenarioRunner.Options.defaults().withSessions("TEST", 7)
                .withUnreachableLimitNanos(3 * SECOND), wall);

        assertThatThrownBy(() -> limited.run(scenario(""), link, stop))
                .isInstanceOf(MarketUnreachableException.class)
                .hasMessage("no agent has held its sessions with the market for more than 3 s "
                        + "(deployment.market.unreachable_limit): the market is not answering");
        assertThat(stop.isRequested()).isTrue();
        assertThat(wall.now).as("the ongoing run ended at the first check past the limit, 1 s + 4 s")
                .isEqualTo(5 * SECOND);
        assertThat(log).as("and still logged out in order")
                .endsWith("disconnect TEST7", "disconnect TEST8", "disconnect TEST9", "close link");
    }

    @Test
    void aRunWithOneAgentStillConnectedShouldGoOn() {
        // Two of the three are reconnecting for the whole run; one holds its sessions.
        link.downAgents.add("TEST7");
        link.downAgents.add("TEST9");
        final ScenarioRunner limited = new ScenarioRunner(ScenarioRunner.Options.defaults().withSessions("TEST", 7)
                .withUnreachableLimitNanos(SECOND), wall);

        final RunSummary summary = limited.run(scenario(", duration: 5s"), link, stop);

        assertThat(summary.simulatedNanos()).isEqualTo(5 * SECOND);
        assertThat(summary.stoppedOnSignal()).isFalse();
    }

    @Test
    void aRunThatNeverStartsShouldWriteNoReport(@TempDir final Path directory) {
        link.failOn = "TEST8";
        final ScenarioRunner reporting = new ScenarioRunner(ScenarioRunner.Options.defaults().withSessions("TEST", 7)
                .withReport(ReportSettings.in(directory.resolve("report"), Map.of())), wall);

        assertThatThrownBy(() -> reporting.run(scenario(", duration: 2s"), link, stop))
                .isInstanceOf(ScenarioRunException.class);
        assertThat(directory.resolve("report")).doesNotExist();
    }

    @Test
    void shouldRunAnOngoingScenarioUntilStopped() {
        wall.afterParks(30, stop::request);

        final RunSummary summary = runner().run(scenario(""), link, stop);

        assertThat(summary.stoppedOnSignal()).isTrue();
        assertThat(summary.simulatedNanos()).as("thirty steps of 50 ms").isEqualTo(30 * 50_000_000L);
        assertThat(summary.describe()).contains("was stopped");
    }

    @Test
    void shouldStopABoundedScenarioEarlyWhenAsked() {
        wall.afterParks(4, stop::request);

        final RunSummary summary = runner().run(scenario(", duration: 1h"), link, stop);

        assertThat(summary.stoppedOnSignal()).isTrue();
        assertThat(summary.simulatedNanos()).isEqualTo(4 * 50_000_000L);
    }

    @Test
    void shouldShutDownInOrder() {
        runner().run(scenario(", duration: 1s"), link, stop);

        final int lastCancel = lastIndexOfPrefix("cancel ");
        final int firstDisconnect = firstIndexOfPrefix("disconnect ");
        assertThat(lastCancel).as("the maker cancelled its working quotes as it stopped").isNotNegative();
        assertThat(firstDisconnect).as("sessions are logged out only after the agents' cancels are sent")
                .isGreaterThan(lastCancel);
        assertThat(log.subList(firstDisconnect, log.size()))
                .containsExactly("disconnect TEST7", "disconnect TEST8", "disconnect TEST9", "await disconnected",
                        "close link");
        assertThat(firstIndexOfPrefix("order ")).as("nothing is sent before every agent is connected")
                .isGreaterThan(log.indexOf("open TEST9"));
    }

    @Test
    void shouldStartNoAgentWhenASessionCannotBeEstablished() {
        link.failOn = "TEST8";

        assertThatThrownBy(() -> runner().run(scenario(", duration: 1s"), link, stop))
                .isInstanceOf(ScenarioRunException.class)
                .hasMessageContaining("TEST8");

        assertThat(log).as("the session that did open is closed again, and nothing was sent on it")
                .containsExactly("open TEST7", "disconnect TEST7", "close link");
        assertThat(wall.parks).as("the run never started").isZero();
    }

    @Test
    void shouldFinishCleanlyWhenOneAgentFailsAndSayWhichOne() {
        // The second agent's connector breaks on every order: its wakeup handler throws each time.
        link.breakOrdersOf = "TEST8";

        final RunSummary summary = runner().run(scenario(", duration: 2s"), link, stop);

        assertThat(summary.simulatedNanos()).as("the run went on to its duration").isEqualTo(2 * SECOND);
        assertThat(summary.failedAgents()).isEqualTo(1L);
        assertThat(summary.agents()).extracting(RunSummary.AgentLine::failed).containsExactly(false, true, false);
        assertThat(summary.agents().get(1).fills()).isZero();
        assertThat(summary.agents().get(2).fills()).as("the other noise trader was unaffected").isPositive();
        assertThat(summary.describe()).containsPattern("TEST8 .*FAILED").doesNotContainPattern("TEST9 .*FAILED");
        assertThat(log.stream().filter(entry -> entry.equals("order attempt TEST8")).count())
                .as("it was stopped after its second error, not left throwing for the rest of the run")
                .isEqualTo(2L);
        assertThat(log).as("and still logged out in order")
                .endsWith("disconnect TEST7", "disconnect TEST8", "disconnect TEST9", "await disconnected",
                        "close link");
    }

    @Test
    void aFillReportedAsTheSessionsLogOutShouldCountInTheSummary() {
        // T-0077: a trade's two reports come on two sessions, and the second can arrive after the agents have
        // stopped. The summary is taken once the sessions are logged out, so it counts both.
        link.fillOnLogout = 30L;

        final RunSummary summary = runner().run(scenario(", duration: 1s"), link, stop);

        assertThat(log).containsSubsequence("disconnect TEST7", "disconnect TEST8", "disconnect TEST9",
                "await disconnected", "close link");
        assertThat(log).filteredOn(entry -> entry.startsWith("disconnect ")).as("each logged out once").hasSize(3);
        assertThat(summary.agents().get(0).fills()).as("the maker's one fill, reported as it logged out")
                .isEqualTo(1L);
        assertThat(summary.agents().get(0).tradedQuantity()).isEqualTo(30L);
        assertThat(summary.totalFills()).isEqualTo(link.fillsSent.get());
    }

    @Test
    void sessionsShouldBeLoggedOutOnlyOnceTheCancelledOrdersHaveTheirFinalReports() {
        // T-0077: the maker's quotes, cancelled as it stops, had filled, and the market reports the fills a while
        // later. Logged out sooner, the maker would never hear of them; a market may answer the Logout first.
        link.cancels = CancelAnswer.FILLED_LATE;

        final RunSummary summary = runner().run(scenario(", duration: 1s"), link, stop);

        final long answered = log.stream().filter(entry -> entry.equals("cancel answered TEST7")).count();
        assertThat(answered).as("the maker's quotes, filled").isPositive();
        assertThat(log.indexOf("disconnect TEST7")).as("logged out after the last of them")
                .isGreaterThan(log.lastIndexOf("cancel answered TEST7"));
        assertThat(summary.agents().get(0).fills()).isEqualTo(answered);
        assertThat(summary.totalFills()).isEqualTo(link.fillsSent.get());
    }

    @Test
    void aMarketThatNeverAnswersACancelShouldDelayTheLogoutOnlyByTheStopTimeout() {
        link.cancels = CancelAnswer.UNANSWERED;
        final ScenarioRunner.Options defaults = ScenarioRunner.Options.defaults().withSessions("TEST", 7);
        final ScenarioRunner impatient = new ScenarioRunner(new ScenarioRunner.Options(defaults.sessionNames(),
                defaults.stepNanos(), LATE_NANOS, defaults.kernelThreads(), null, defaults.unreachableLimitNanos(),
                false),
                wall);

        final long started = System.nanoTime();
        final RunSummary summary = impatient.run(scenario(", duration: 1s"), link, stop);

        assertThat(summary.stoppedOnSignal()).isFalse();
        assertThat(System.nanoTime() - started).as("of real time: the fake wall clock paces the run itself")
                .isGreaterThanOrEqualTo(LATE_NANOS).isLessThan(20 * LATE_NANOS);
        assertThat(log).endsWith("disconnect TEST7", "disconnect TEST8", "disconnect TEST9", "await disconnected",
                "close link");
    }

    @Test
    void whatAConnectorSendsAsItOpensShouldReachTheAgentOnceItStarts() {
        // The run opens every connector before it registers any agent (R-04), and a connector reports as it
        // opens. A fill sent then, on an order the agent does not know, shows in its position if it arrived.
        link.fillOnOpen = 7L;
        final Scenario quiet = ScenarioLoader.parse("test", """
                schema_version: 1
                scenario: { id: opening, duration: 1s }
                instruments:
                  - { id: AAPL, starting_price: 100 }
                populations:
                  idle:
                    kind: NoiseAgent
                    count: 1
                    instruments: ALL
                    parameters: { wakeup_rate_hz: 0.001, order_size: 5, order_type: LIMIT }
                """);

        final RunSummary summary = runner().run(quiet, link, stop);

        assertThat(summary.agents().get(0).positions()).as("held for the agent until it was registered")
                .containsEntry("AAPL", 7L);
    }

    @Test
    void shouldRefuseAcceleratedTimeAgainstAMarketWhoseClockItDidNotSet() {
        assertThatThrownBy(() -> runner().run(scenario(", duration: 1s, time_mode: ACCELERATED, time_rate: 10"),
                link, stop))
                .isInstanceOf(ScenarioRunException.class)
                .hasMessageContaining("ACCELERATED")
                .hasMessageContaining("a market whose clock runs at its time_rate");

        assertThat(log).as("refused before any session is opened").containsExactly("close link");
    }

    // ---- helpers -----------------------------------------------------------

    // ---- session drops (T-0131, F-008 R-15) --------------------------------

    @Test
    void aPopulationWithASessionDropRateShouldHaveItsConnectionsDroppedAndCounted() {
        final RunSummary summary = runner().run(dropping(3600.0), link, stop);

        assertThat(link.drops).as("one an agent a second on average, for ten seconds, noise only")
                .isNotEmpty().allMatch(d -> d.startsWith("TEST8@") || d.startsWith("TEST9@"));
        assertThat(link.drops).anyMatch(d -> d.startsWith("TEST8@")).anyMatch(d -> d.startsWith("TEST9@"));
        assertThat(summary.sessionDrops())
                .containsExactly(new RunSummary.DropLine("noise", link.drops.size(), 0L));
        assertThat(summary.describe()).contains("  Sessions dropped on purpose: noise " + link.drops.size()
                + " (skipped 0)" + System.lineSeparator());

        final FakeLink again = new FakeLink();
        runner().run(dropping(3600.0), again, new StopSignal());
        assertThat(again.drops).as("the same seed drops the same agents at the same simulated times")
                .isEqualTo(link.drops);
    }

    @Test
    void aDropWhileTheConnectorIsNotReadyShouldBeSkippedAndCountedSo() {
        link.ready = false;

        final RunSummary summary = runner().run(dropping(3600.0), link, stop);

        assertThat(link.drops).isNotEmpty();
        assertThat(summary.sessionDrops())
                .containsExactly(new RunSummary.DropLine("noise", 0L, link.drops.size()));
        assertThat(summary.describe()).contains("Sessions dropped on purpose: noise 0 (skipped "
                + link.drops.size() + ")");
    }

    @Test
    void aRunWithNoSessionDropRateShouldDropNothingAndNotSaySo() {
        final RunSummary summary = runner().run(scenario(", duration: 2s, seed: 7"), link, stop);

        assertThat(link.drops).isEmpty();
        assertThat(summary.sessionDrops()).isEmpty();
        assertThat(summary.describe()).doesNotContain("Sessions dropped");
    }

    @Test
    void aSessionDropRateShouldBeRefusedBeforeAnySessionOpensWhenTheConnectorDoesNotReconnect() {
        link.reconnect = false;

        assertThatThrownBy(() -> runner().run(dropping(0.002), link, stop))
                .isInstanceOf(ScenarioRunException.class)
                .hasMessageContaining("population noise")
                .hasMessageContaining("simulator.connector.reconnect.enabled");
        assertThat(log).as("no session opened").noneMatch(line -> line.startsWith("open "));
        assertThat(log).contains("close link");

        final FakeLink noDrops = new FakeLink();
        noDrops.reconnect = false;
        runner().run(scenario(", duration: 1s"), noDrops, new StopSignal());
        assertThat(log).as("a scenario that drops nothing runs without reconnect").contains("open TEST7");
    }

    /** The scenario, seeded and ten seconds long, with its noise population's connections dropped at a rate. */
    private static Scenario dropping(final double perHour) {
        return ScenarioLoader.parse("test", String.format(SCENARIO, ", duration: 10s, seed: 7")
                .replace("count: 2", "count: 2\n    session_drops_per_hour: " + perHour));
    }

    private ScenarioRunner runner() {
        return new ScenarioRunner(ScenarioRunner.Options.defaults().withSessions("TEST", 7), wall);
    }

    private static Scenario scenario(final String headerClause) {
        return ScenarioLoader.parse("test", String.format(SCENARIO, headerClause));
    }

    private int firstIndexOfPrefix(final String prefix) {
        for (int i = 0; i < log.size(); i++) {
            if (log.get(i).startsWith(prefix)) {
                return i;
            }
        }
        return -1;
    }

    private int lastIndexOfPrefix(final String prefix) {
        for (int i = log.size() - 1; i >= 0; i--) {
            if (log.get(i).startsWith(prefix)) {
                return i;
            }
        }
        return -1;
    }

    /** A wall clock on which waiting takes no real time, and which can act after a number of waits. */
    private static final class FakeWallClock implements WallClockPacer.WallClock {

        private long now;
        private int parks;
        private int actAfter = -1;
        private Runnable action = () -> { };

        void afterParks(final int count, final Runnable actionArg) {
            this.actAfter = count;
            this.action = actionArg;
        }

        @Override
        public long nanoTime() {
            return now;
        }

        @Override
        public void parkNanos(final long nanos) {
            now += nanos;
            parks++;
            if (parks == actAfter) {
                action.run();
            }
        }
    }

    /** How the fake market answers a cancel. */
    private enum CancelAnswer {
        /** At once, cancelled. */
        CANCELLED,
        /** With a fill of the whole order, {@link #LATE_NANOS} later: the order filled before the cancel came. */
        FILLED_LATE,
        /** Never. */
        UNANSWERED
    }

    /** A market that fills every limit order in full the moment it is sent. */
    private final class FakeLink implements MarketLink {

        private final AtomicInteger fillsSent = new AtomicInteger();
        private final List<Consumer<String>> lostListeners = new CopyOnWriteArrayList<>();
        private String failOn = "";
        private String breakOrdersOf = "";
        /** Agents whose connectors say they are reconnecting, and whether every connector does. */
        private final List<String> downAgents = new CopyOnWriteArrayList<>();
        private volatile boolean allDown;
        /** A fill, on an order the agent never sent, delivered as the connector opens; none if zero. */
        private long fillOnOpen;
        /** How the market answers a cancel. */
        private CancelAnswer cancels = CancelAnswer.CANCELLED;
        /** A fill for the first agent, delivered while the sessions log out; none if zero. */
        private long fillOnLogout;
        private final List<MailboxSink> mailboxes = new CopyOnWriteArrayList<>();
        /** Each drop asked for, as {@code <agent>@<simulated nanos>}, in the order asked (T-0131). */
        private final List<String> drops = new CopyOnWriteArrayList<>();
        private final Map<AgentId, KernelHandle> kernels = new ConcurrentHashMap<>();
        /** Whether the connectors reconnect, and whether a drop finds them READY. */
        private volatile boolean reconnect = true;
        private volatile boolean ready = true;

        @Override
        public MarketConnector open(final AgentId agent, final KernelHandle kernel, final MailboxSink mailbox) {
            if (agent.value().equals(failOn)) {
                throw new ScenarioRunException("could not log on the sessions of " + agent.value());
            }
            log.add("open " + agent.value());
            kernels.put(agent, kernel);
            mailboxes.add(mailbox);
            if (fillOnOpen > 0L) {
                mailbox.enqueue(agent, new ExecutionReportEvent(0L, new ClOrdId("BEFORE-START"), null, "AAPL",
                        Side.BUY, ExecType.FILL, 0L, fillOnOpen, fillOnOpen, 100L, null));
            }
            return new FakeConnector(agent, mailbox, fillsSent, agent.value().equals(breakOrdersOf));
        }

        void lose(final String why) {
            lostListeners.forEach(listener -> listener.accept(why));
        }

        @Override
        public boolean drop(final AgentId agent) {
            final KernelHandle kernel = kernels.get(agent);
            drops.add(agent.value() + "@" + (kernel == null ? "never opened" : kernel.currentTime()));
            return ready;
        }

        @Override
        public boolean reconnects() {
            return reconnect;
        }

        @Override
        public void onLost(final Consumer<String> listener) {
            lostListeners.add(listener);
        }

        @Override
        public boolean awaitDisconnected() {
            log.add("await disconnected");
            if (fillOnLogout > 0L && !mailboxes.isEmpty()) {
                fillsSent.incrementAndGet();
                mailboxes.get(0).enqueue(new AgentId("TEST7"), new ExecutionReportEvent(0L, new ClOrdId("LATE"), null,
                        "AAPL", Side.SELL, ExecType.TRADE, 0L, fillOnLogout, fillOnLogout, 100L, null));
            }
            return true;
        }

        @Override
        public void close() {
            log.add("close link");
        }
    }

    private final class FakeConnector implements MarketConnector {

        private final AgentId agent;
        private final MailboxSink mailbox;
        private final AtomicInteger fillsSent;
        private final AtomicInteger nextId = new AtomicInteger();
        private final List<ClOrdId> resting = new ArrayList<>();
        private final boolean broken;

        FakeConnector(final AgentId agentArg, final MailboxSink mailboxArg, final AtomicInteger fillsSentArg,
                      final boolean brokenArg) {
            this.agent = agentArg;
            this.mailbox = mailboxArg;
            this.fillsSent = fillsSentArg;
            this.broken = brokenArg;
        }

        @Override
        public void connect() { }

        @Override
        public void disconnect() {
            log.add("disconnect " + agent.value());
        }

        @Override
        public ClOrdId submit(final Order order) {
            if (broken) {
                log.add("order attempt " + agent.value());
                throw new IllegalStateException("connector bug");
            }
            final ClOrdId id = new ClOrdId(agent.value() + "-" + nextId.incrementAndGet());
            log.add("order " + id.value());
            if (order.quantity() == 5L) {
                // A noise trader's order: filled in full at its price.
                fillsSent.incrementAndGet();
                mailbox.enqueue(agent, new ExecutionReportEvent(0L, id, null, order.instrument(), order.side(),
                        ExecType.TRADE, 0L, order.quantity(), order.quantity(), order.limitPriceTicks(), null));
            } else {
                // A maker's quote: acknowledged and left resting.
                resting.add(id);
                mailbox.enqueue(agent, new ExecutionReportEvent(0L, id, null, order.instrument(), order.side(),
                        ExecType.NEW, order.quantity(), 0L, 0L, 0L, null));
            }
            return id;
        }

        @Override
        public ClOrdId cancel(final CancelRequest request) {
            log.add("cancel " + agent.value());
            final ClOrdId id = new ClOrdId(agent.value() + "-" + nextId.incrementAndGet());
            switch (link.cancels) {
                case CANCELLED -> mailbox.enqueue(agent, new ExecutionReportEvent(0L, id, request.origClOrdId(),
                        request.instrument(), request.side(), ExecType.CANCELED, 0L, 0L, 0L, 0L, null));
                case FILLED_LATE -> {
                    // Too late to cancel: the order filled, and its report comes a while after.
                    final Thread late = new Thread(() -> {
                        LockSupport.parkNanos(LATE_NANOS);
                        fillsSent.incrementAndGet();
                        log.add("cancel answered " + agent.value());
                        mailbox.enqueue(agent, new ExecutionReportEvent(0L, request.origClOrdId(), null,
                                request.instrument(), request.side(), ExecType.TRADE, 0L, request.quantity(),
                                request.quantity(), 100L, null));
                    }, "late-report");
                    late.setDaemon(true);
                    late.start();
                }
                case UNANSWERED -> {
                    // A market that never answers.
                }
            }
            return id;
        }

        @Override
        public ClOrdId replace(final ReplaceRequest request) {
            return new ClOrdId(agent.value() + "-" + nextId.incrementAndGet());
        }

        @Override
        public void subscribe(final MarketDataSubscriptionRequest request) { }

        @Override
        public MarketConnectorState state() {
            return link.allDown || link.downAgents.contains(agent.value())
                    ? MarketConnectorState.DEGRADED : MarketConnectorState.READY;
        }

        @Override
        public QuoteReqId requestQuote(final RfqRequest request) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ClOrdId acceptQuote(final QuoteAcceptance acceptance) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void passQuote(final QuoteId quote, final String instrument) {
            throw new UnsupportedOperationException();
        }

        @Override
        public QuoteId sendQuote(final DealerQuote quote) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void withdrawQuote(final QuoteReqId request, final QuoteId quote, final String instrument) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void declineRequest(final QuoteReqId request, final String instrument) {
            throw new UnsupportedOperationException();
        }

        @Override
        public QuoteStatusReqId requestQuoteStatus(final String instrument) {
            throw new UnsupportedOperationException();
        }

        @Override
        public AgentId agentId() {
            return agent;
        }
    }
}
