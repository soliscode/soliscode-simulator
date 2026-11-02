package com.soliscode.simulator.integration.test.topologya;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import org.awaitility.Awaitility;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.simulator.agents.core.RfqDealerAgent;
import com.soliscode.simulator.agents.core.RfqRequesterAgent;
import com.soliscode.simulator.agents.core.TradingAgent;
import com.soliscode.simulator.app.LocalScenario;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The market project's RFQ Phase 1 scenario (soliscode/soliscode-market#305),
 * driven by the simulator's RFQ agents against the embedded market (T-0087,
 * F-005 AC-22): one requester and four dealers on one security, built from
 * a scenario.
 *
 * <p>From release 0.1.27, which takes an acceptance and a pass as FIX
 * 4.4 has them (soliscode/soliscode-market#351) and invites every
 * logged-on dealer to an instrument with no dealer list (#352).
 */
final class RfqAgentsSmokeTest {

    private static final Logger LOG = LoggerFactory.getLogger(RfqAgentsSmokeTest.class);
    private static final String SCENARIO = "scenarios/rfq-phase-1.yaml";
    private static final long SECOND = 1_000_000_000L;
    private static final long STEP = 50_000_000L;

    private @Nullable TopologyAFixture fixture;

    @BeforeEach
    void setUp() {
        fixture = TopologyAFixture.start(
                "--market.rfq.enabled=true",
                "--market.rfq.quote-window.timer-seconds=3",
                "--market.rfq.execution-mode=EXPLICIT",
                "--market.rfq.anonymization.strategy=ANONYMOUS",
                "--market.rfq.quote-type.default-value=TRADEABLE",
                "--market.rfq.quote-presentation=LIVE",
                // With quotes, a request outlives its window until the requester chooses, or this passes.
                "--market.rfq.selection-timeout-seconds=1",
                "--market.rfq.done-away-notification=true");
    }

    @AfterEach
    void tearDown() {
        final TopologyAFixture f = fixture;
        if (f == null) {
            return;
        }
        try {
            assertThat(f.inboundDecodeFailures()).as("inbound messages that failed to decode").isZero();
        } finally {
            f.close();
        }
    }

    /** F-005 AC-22. */
    @Test
    void theRequesterAsksTradesWithTheBestOrPassesAndEveryPositionIsWhatTheMarketReported() {
        final Phase1 run = run(30 * SECOND);

        assertThat(run.requester.requestsSent()).as("requests sent").isGreaterThanOrEqualTo(5L);
        assertThat(run.requester.requestsQuoted()).as("requests quoted").isGreaterThanOrEqualTo(3L);
        assertThat(run.requester.quotesShown()).as("several quotes a request")
                .isGreaterThan(run.requester.requestsQuoted());
        assertThat(run.dealers).allSatisfy(d -> assertThat(d.invited()).as("every dealer invited").isPositive());
        assertThat(run.requester.traded()).as("requests traded").isGreaterThanOrEqualTo(2L);
        assertThat(run.requester.passed()).as("requests passed").isPositive();
        assertThat(run.dealers.stream().mapToLong(RfqDealerAgent::won).sum()).as("one winner a trade")
                .isEqualTo(run.requester.traded());
        assertThat(run.dealers.stream().mapToLong(RfqDealerAgent::lost).sum()).as("the others told done away")
                .isPositive();
        // The agents apply their last fills on the kernel's threads, a moment after the ledger has them.
        Awaitility.await("the books agree with the market").atMost(15, TimeUnit.SECONDS)
                .pollInterval(100, TimeUnit.MILLISECONDS)
                .until(() -> run.all().stream().allMatch(
                        a -> a.position(0) == fixture().ledger().netPosition(a.id())));
        long net = 0L;
        for (final TradingAgent agent : run.all()) {
            assertThat(agent.position(0)).as("%s's position", agent.id())
                    .isEqualTo(fixture().ledger().netPosition(agent.id()));
            assertThat(agent.untrackedFills()).as("%s's untracked fills", agent.id()).isZero();
            assertThat(agent.duplicateFillReports()).as("%s's repeated fills", agent.id()).isZero();
            assertThat(agent.businessRejects()).as("%s's messages refused", agent.id()).isZero();
            net += agent.position(0);
        }
        assertThat(net).as("the five positions net to zero").isZero();
    }

    private Phase1 run(final long durationNanos) {
        final TopologyAFixture f = fixture();
        final LocalScenario scenario = f.assemble(SCENARIO);
        final RfqRequesterAgent requester = scenario.agent("client", 0, RfqRequesterAgent.class);
        final List<RfqDealerAgent> dealers = List.of(
                scenario.agent("dealers", 0, RfqDealerAgent.class),
                scenario.agent("dealers", 1, RfqDealerAgent.class),
                scenario.agent("dealers", 2, RfqDealerAgent.class),
                scenario.agent("dealers", 3, RfqDealerAgent.class));
        // Dealers first: only dealers logged on when a request opens are invited.
        for (final RfqDealerAgent dealer : dealers) {
            f.register(dealer);
        }
        f.register(requester);
        scenario.startObservations();
        f.runPaced(durationNanos, STEP);
        LOG.info("RFQ Phase 1: requests={} quoted={} quotes={} accepted={} passed={} traded={} refused={} "
                        + "business-rejects={}; dealers invited={} quoted={} passed={} revised={} won={} lost={}",
                requester.requestsSent(), requester.requestsQuoted(), requester.quotesShown(),
                requester.acceptancesSent(), requester.passed(), requester.traded(), requester.requestsRefused(),
                requester.businessRejects(),
                dealers.stream().mapToLong(RfqDealerAgent::invited).sum(),
                dealers.stream().mapToLong(RfqDealerAgent::quoted).sum(),
                dealers.stream().mapToLong(RfqDealerAgent::passed).sum(),
                dealers.stream().mapToLong(RfqDealerAgent::revised).sum(),
                dealers.stream().mapToLong(RfqDealerAgent::won).sum(),
                dealers.stream().mapToLong(RfqDealerAgent::lost).sum());
        return new Phase1(requester, dealers);
    }

    private TopologyAFixture fixture() {
        return Objects.requireNonNull(fixture, "fixture not started");
    }

    private record Phase1(RfqRequesterAgent requester, List<RfqDealerAgent> dealers) {
        List<TradingAgent> all() {
            return Stream.concat(Stream.of(requester), dealers.stream()).map(TradingAgent.class::cast).toList();
        }
    }
}
