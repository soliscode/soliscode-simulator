package com.soliscode.simulator.agents.core;

import java.util.List;
import java.util.Map;
import java.util.Random;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.soliscode.simulator.agent.api.AgentDriver;
import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.BusinessRejectEvent;
import com.soliscode.simulator.agent.api.ClOrdId;
import com.soliscode.simulator.agent.api.ExecType;
import com.soliscode.simulator.agent.api.ExecutionReportEvent;
import com.soliscode.simulator.agent.api.LifecycleState;
import com.soliscode.simulator.agent.api.MarketConnectorState;
import com.soliscode.simulator.agent.api.PrivateSignal;
import com.soliscode.simulator.agent.api.QuoteAcceptance;
import com.soliscode.simulator.agent.api.QuoteEvent;
import com.soliscode.simulator.agent.api.QuoteId;
import com.soliscode.simulator.agent.api.QuoteReqId;
import com.soliscode.simulator.agent.api.QuoteRequestEvent;
import com.soliscode.simulator.agent.api.QuoteRequestRejectEvent;
import com.soliscode.simulator.agent.api.QuoteStatusEvent;
import com.soliscode.simulator.agent.api.RfqEvent;
import com.soliscode.simulator.agent.api.RfqRequest;
import com.soliscode.simulator.agent.api.SessionStateEvent;
import com.soliscode.simulator.agent.api.Side;
import com.soliscode.simulator.agent.api.StopContext;
import com.soliscode.simulator.agent.api.WakeupContext;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link RfqRequesterAgent} (T-0087, F-005 R-16, AC-19): when it asks,
 * how it chooses among the quotes shown, and how a request ends. No
 * market: the market's messages are fed in directly.
 */
final class RfqRequesterAgentTest {

    private static final String BOND = "UST10Y";
    private static final double VALUE = 25_600.0;
    private static final long SIZE = 1_000L;
    private static final double MAX_COST = 4.0;
    private static final long SECOND = 1_000_000_000L;

    private FakeConnector connector;
    private FakeKernel kernel;
    private RfqRequesterAgent agent;

    @BeforeEach
    void setUp() {
        connector = new FakeConnector();
        kernel = new FakeKernel();
        agent = requester(5_000L, 1L);
        observe(VALUE);
    }

    // ---- asking -------------------------------------------------------------

    @Test
    void itAsksAtAnArrivalForItsSizeAndOnlyOnceAnInstrument() {
        arrive();
        agent.onWakeup(new WakeupContext(kernel, kernel.currentTime(), RfqRequesterAgent.ARRIVAL_TAG));

        final List<FakeConnector.RfqSent> requests = connector.rfq("R");
        assertThat(requests).hasSize(1);
        final RfqRequest request = (RfqRequest) requests.get(0).payload();
        assertThat(request.instrument()).isEqualTo(BOND);
        assertThat(request.quantity()).isEqualTo(SIZE);
        assertThat(agent.requestsSent()).isEqualTo(1L);
        assertThat(agent.hasOpenRequest(0)).isTrue();
        assertThat(kernel.wakeupTags()).contains(RfqRequesterAgent.CHOOSE_TAG);
    }

    @Test
    void itAsksNothingBeforeItHasAnEstimate() {
        final RfqRequesterAgent fresh = requester(5_000L, 2L);

        fresh.onWakeup(new WakeupContext(kernel, kernel.currentTime(), RfqRequesterAgent.ARRIVAL_TAG));

        assertThat(connector.rfq("R")).isEmpty();
    }

    @Test
    void atItsLimitItAsksOnTheSideThatReducesItsPosition() {
        for (long seed = 1; seed <= 8; seed++) {
            connector.clearRfq();
            final RfqRequesterAgent limited = requester(SIZE, seed);
            limited.onPrivateSignal(new PrivateSignal(0L, PrivateSignal.FUNDAMENTAL_OBSERVATION, BOND, VALUE));
            // Long its whole limit, by a trade of an earlier request.
            limited.onExecutionReport(rfqReport(new ClOrdId("EARLIER"), Side.BUY, ExecType.TRADE, SIZE));

            limited.onWakeup(new WakeupContext(kernel, kernel.currentTime(), RfqRequesterAgent.ARRIVAL_TAG));

            assertThat(((RfqRequest) connector.rfq("R").get(0).payload()).side()).as("seed %d", seed)
                    .isEqualTo(Side.SELL);
        }
    }

    @Test
    void anInvitationToQuoteIsDeclined() {
        agent.onRfq(new QuoteRequestEvent(0L, new QuoteReqId("R9"), BOND, Side.BUY, SIZE, true, null));

        assertThat(connector.rfq("AG")).hasSize(1);
        assertThat(agent.invitationsDeclined()).isEqualTo(1L);
    }

    // ---- choosing -----------------------------------------------------------

    @Test
    void afterItsWaitItAcceptsTheBestLiveQuoteWithinItsCostTheEarliestOfEquals() {
        final QuoteReqId request = arrive();
        show(request, "Q1", 3);
        show(request, "Q2", 2);
        show(request, "Q3", 2);

        chooseAfter(3.0);

        assertThat(accepted().quote()).isEqualTo(new QuoteId("Q2"));
        assertThat(accepted().quantity()).isEqualTo(SIZE);
        assertThat(agent.acceptancesSent()).isEqualTo(1L);
        assertThat(agent.requestsQuoted()).isEqualTo(1L);
        assertThat(agent.quotesShown()).isEqualTo(3L);
    }

    @Test
    void itPassesOnTheBestQuoteWhenNoneIsWithinItsCost() {
        final QuoteReqId request = arrive();
        show(request, "Q1", 10);
        show(request, "Q2", 7);

        chooseAfter(3.0);

        assertThat(connector.rfq("ACCEPT")).isEmpty();
        assertThat(connector.rfq("PASS")).extracting(FakeConnector.RfqSent::payload)
                .containsExactly(new QuoteId("Q2"));
        assertThat(agent.passed()).isEqualTo(1L);
        assertThat(agent.hasOpenRequest(0)).isFalse();
    }

    @Test
    void aQuoteReportedRemovedOrExpiredIsNotChosen() {
        final QuoteReqId request = arrive();
        show(request, "Q1", 3);
        show(request, "Q2", 1);
        show(request, "Q3", 0);
        agent.onRfq(status(request, "Q2", QuoteStatusEvent.Status.REMOVED_FROM_MARKET));
        agent.onRfq(status(request, "Q3", QuoteStatusEvent.Status.EXPIRED));

        chooseAfter(3.0);

        assertThat(accepted().quote()).isEqualTo(new QuoteId("Q1"));
    }

    @Test
    void aQuoteWithoutAPriceOnItsSideIsIgnored() {
        final QuoteReqId request = arrive();
        final Side side = sideOf(0);
        agent.onRfq(new QuoteEvent(kernel.currentTime(), request, new QuoteId("Q1"), BOND,
                side == Side.BUY ? 25_590L : RfqEvent.NO_PRICE, SIZE,
                side == Side.BUY ? RfqEvent.NO_PRICE : 25_610L, SIZE, true, null));

        chooseAfter(3.0);

        assertThat(agent.quotesShown()).isZero();
        assertThat(connector.rfq("ACCEPT")).isEmpty();
        assertThat(connector.rfq("PASS")).isEmpty();
    }

    @Test
    void withNoQuoteByItsWaitItChoosesAGatheringTimeAfterTheFirstAmongAllThatCame() {
        final QuoteReqId request = arrive();
        chooseAfter(3.0);
        assertThat(connector.rfq("ACCEPT")).isEmpty();

        kernel.advanceSeconds(10.0);
        show(request, "Q1", 3);
        show(request, "Q2", 1);
        assertThat(kernel.wakeupDelays()).contains(200_000_000L);
        chooseAfter(0.2);

        assertThat(accepted().quote()).isEqualTo(new QuoteId("Q2"));
    }

    @Test
    void withNoQuoteAtAllItSendsNothingAndTheMarketEndsTheRequest() {
        final QuoteReqId request = arrive();
        chooseAfter(3.0);

        agent.onRfq(new QuoteStatusEvent(kernel.currentTime(), request, null, BOND,
                QuoteStatusEvent.Status.EXPIRED, 7, "No quotes"));

        assertThat(connector.rfq("PASS")).isEmpty();
        assertThat(agent.endedByMarket()).isEqualTo(1L);
        assertThat(agent.hasOpenRequest(0)).isFalse();
    }

    @Test
    void aStatusNamingAQuoteItWasNotShownIsAboutTheRequest() {
        final QuoteReqId request = arrive();

        agent.onRfq(new QuoteStatusEvent(kernel.currentTime(), request, new QuoteId("RFQ-LEVEL"), BOND,
                QuoteStatusEvent.Status.CANCELED_ALL, 4, null));

        assertThat(agent.hasOpenRequest(0)).isFalse();
        assertThat(agent.endedByMarket()).isEqualTo(1L);
    }

    @Test
    void afterARefusedAcceptanceItChoosesAgainAmongTheLiveQuotes() {
        final QuoteReqId request = arrive();
        show(request, "Q1", 3);
        show(request, "Q2", 1);
        chooseAfter(3.0);
        final ClOrdId first = new ClOrdId(connector.rfq("ACCEPT").get(0).id());

        agent.onExecutionReport(rfqReport(first, sideOf(0), ExecType.REJECTED, 0L));

        assertThat(connector.rfq("ACCEPT")).hasSize(2);
        assertThat(((QuoteAcceptance) connector.rfq("ACCEPT").get(1).payload()).quote())
                .isEqualTo(new QuoteId("Q1"));
        assertThat(agent.acceptancesRefused()).isEqualTo(1L);
    }

    // ---- outcomes -----------------------------------------------------------

    @Test
    void aFillEndsTheRequestTradedAndMovesThePosition() {
        final QuoteReqId request = arrive();
        show(request, "Q1", 1);
        chooseAfter(3.0);
        final ClOrdId acceptance = new ClOrdId(connector.rfq("ACCEPT").get(0).id());
        assertThat(agent.rfqAnswersDue()).containsExactly(acceptance);

        agent.onExecutionReport(rfqReport(acceptance, sideOf(0), ExecType.TRADE, SIZE));

        assertThat(agent.traded()).isEqualTo(1L);
        assertThat(agent.hasOpenRequest(0)).isFalse();
        assertThat(Math.abs(agent.position(0))).isEqualTo(SIZE);
        assertThat(agent.rfqAnswersDue()).isEmpty();
    }

    @Test
    void aRepeatOrALaterPartOfTheFillAfterTheRequestEndedIsMeasuredNotAddedAgain() {
        final QuoteReqId request = arrive();
        show(request, "Q1", 1);
        chooseAfter(3.0);
        final ClOrdId acceptance = new ClOrdId(connector.rfq("ACCEPT").get(0).id());
        final Side side = sideOf(0);

        agent.onExecutionReport(rfqReport(acceptance, side, ExecType.TRADE, 400L));
        agent.onExecutionReport(rfqReport(acceptance, side, ExecType.TRADE, 400L));
        agent.onExecutionReport(rfqReport(acceptance, side, ExecType.TRADE, SIZE));

        assertThat(Math.abs(agent.position(0))).as("the whole size, once").isEqualTo(SIZE);
        assertThat(agent.duplicateFillReports()).isEqualTo(1L);
        assertThat(agent.traded()).isEqualTo(1L);
    }

    @Test
    void anAcceptanceRefusedWithoutOrdTypeIsStillRecognised() {
        final QuoteReqId request = arrive();
        show(request, "Q1", 3);
        show(request, "Q2", 1);
        chooseAfter(3.0);
        final ClOrdId first = new ClOrdId(connector.rfq("ACCEPT").get(0).id());

        agent.onExecutionReport(new ExecutionReportEvent(0L, first, null, BOND, sideOf(0), ExecType.REJECTED, 0L,
                0L, 0L, 0L, null, false));

        assertThat(connector.rfq("ACCEPT")).hasSize(2);
    }

    @Test
    void aRefusalOrABusinessRejectEndsTheRequest() {
        final QuoteReqId request = arrive();
        agent.onRfq(new QuoteRequestRejectEvent(kernel.currentTime(), request, BOND, 2, "Exchange closed"));
        assertThat(agent.requestsRefused()).isEqualTo(1L);
        assertThat(agent.hasOpenRequest(0)).isFalse();

        kernel.advanceSeconds(1.0);
        final QuoteReqId second = arrive();
        agent.onBusinessReject(new BusinessRejectEvent(kernel.currentTime(), "R", second.value(), 6, null));
        assertThat(agent.hasOpenRequest(0)).isFalse();
    }

    @Test
    void aRequestTheMarketHasNotEndedIsForgottenAfterItsTimeout() {
        arrive();
        kernel.advanceSeconds(601.0);

        arrive();

        assertThat(agent.forgotten()).isEqualTo(1L);
        assertThat(connector.rfq("R")).hasSize(2);
    }

    @Test
    void atAReconnectItPassesOnAndForgetsEveryOpenRequest() {
        final QuoteReqId request = arrive();
        show(request, "Q1", 3);

        agent.onSessionState(new SessionStateEvent(kernel.currentTime(), MarketConnectorState.DEGRADED.name()));
        agent.onSessionState(new SessionStateEvent(kernel.currentTime(), MarketConnectorState.READY.name()));

        assertThat(connector.rfq("PASS")).extracting(FakeConnector.RfqSent::payload)
                .containsExactly(new QuoteId("Q1"));
        assertThat(agent.hasOpenRequest(0)).isFalse();
    }

    @Test
    void atStopItPassesOnAnOpenRequestAndOwesTheAnswerToAnAcceptanceInFlight() {
        final RfqRequesterAgent two = new RfqRequesterAgent(new AgentId("REQ2"), connector, List.of(BOND, "UST30Y"),
                new Random(3L), timing(), Map.of(BOND, parameters(5_000L), "UST30Y", parameters(5_000L)));
        AgentDriver.wireKernel(two, kernel);
        two.onPrivateSignal(new PrivateSignal(0L, PrivateSignal.FUNDAMENTAL_OBSERVATION, BOND, VALUE));
        two.onPrivateSignal(new PrivateSignal(0L, PrivateSignal.FUNDAMENTAL_OBSERVATION, "UST30Y", VALUE));
        two.onWakeup(new WakeupContext(kernel, kernel.currentTime(), RfqRequesterAgent.ARRIVAL_TAG));
        two.onWakeup(new WakeupContext(kernel, kernel.currentTime(), RfqRequesterAgent.ARRIVAL_TAG));
        final List<FakeConnector.RfqSent> requests = connector.rfq("R");
        assertThat(requests).hasSize(2);
        final RfqRequest firstAsked = (RfqRequest) requests.get(0).payload();
        final int first = two.indexOf(firstAsked.instrument());
        final int second = 1 - first;
        two.onRfq(quote(new QuoteReqId(requests.get(0).id()), "QA", firstAsked.side(), 1));
        final RfqRequest secondAsked = (RfqRequest) requests.get(1).payload();
        two.onRfq(quote(new QuoteReqId(requests.get(1).id()), "QB", secondAsked.side(), 10));
        kernel.advanceSeconds(3.0);
        two.onWakeup(new WakeupContext(kernel, kernel.currentTime(), RfqRequesterAgent.CHOOSE_TAG));
        // The first was accepted; the second passed on, being too dear.
        assertThat(two.hasOpenRequest(first)).isTrue();
        assertThat(two.hasOpenRequest(second)).isFalse();

        AgentDriver.setLifecycleState(two, LifecycleState.STOPPING);
        two.onStop(new StopContext(kernel, "test"));

        assertThat(two.rfqAnswersDue()).hasSize(1);
    }

    // ---- helpers ------------------------------------------------------------

    private RfqRequesterAgent requester(final long maxPosition, final long seed) {
        final RfqRequesterAgent a = new RfqRequesterAgent(new AgentId("REQ"), connector, List.of(BOND),
                new Random(seed), timing(), Map.of(BOND, parameters(maxPosition)));
        AgentDriver.wireKernel(a, kernel);
        return a;
    }

    private static RfqRequesterAgent.Timing timing() {
        return new RfqRequesterAgent.Timing(1.0, 3 * SECOND, 200_000_000L, 600 * SECOND);
    }

    private static RfqRequesterAgent.Parameters parameters(final long maxPosition) {
        return new RfqRequesterAgent.Parameters(new ValueModel(VALUE, 0.0, 1.0, 0.0), SIZE, maxPosition, MAX_COST);
    }

    private void observe(final double value) {
        agent.onPrivateSignal(new PrivateSignal(kernel.currentTime(), PrivateSignal.FUNDAMENTAL_OBSERVATION, BOND,
                value));
    }

    private QuoteReqId arrive() {
        final int before = connector.rfq("R").size();
        agent.onWakeup(new WakeupContext(kernel, kernel.currentTime(), RfqRequesterAgent.ARRIVAL_TAG));
        final List<FakeConnector.RfqSent> requests = connector.rfq("R");
        assertThat(requests.size()).isGreaterThan(before);
        return new QuoteReqId(requests.get(requests.size() - 1).id());
    }

    private Side sideOf(final int instrument) {
        final List<FakeConnector.RfqSent> requests = connector.rfq("R");
        return ((RfqRequest) requests.get(requests.size() - 1).payload()).side();
    }

    /** A quote shown, {@code ticksWorse} from the value against the requester: above it to a buyer. */
    private void show(final QuoteReqId request, final String quote, final long ticksWorse) {
        agent.onRfq(quote(request, quote, sideOf(0), ticksWorse));
    }

    private QuoteEvent quote(final QuoteReqId request, final String quote, final Side side, final long ticksWorse) {
        final long price = side == Side.BUY ? (long) VALUE + ticksWorse : (long) VALUE - ticksWorse;
        return new QuoteEvent(kernel.currentTime(), request, new QuoteId(quote), BOND,
                side == Side.SELL ? price : RfqEvent.NO_PRICE, side == Side.SELL ? SIZE : 0L,
                side == Side.BUY ? price : RfqEvent.NO_PRICE, side == Side.BUY ? SIZE : 0L, true, null);
    }

    private QuoteStatusEvent status(final QuoteReqId request, final String quote, final QuoteStatusEvent.Status s) {
        return new QuoteStatusEvent(kernel.currentTime(), request, new QuoteId(quote), BOND, s, s.code(), null);
    }

    private void chooseAfter(final double seconds) {
        kernel.advanceSeconds(seconds);
        agent.onWakeup(new WakeupContext(kernel, kernel.currentTime(), RfqRequesterAgent.CHOOSE_TAG));
    }

    private QuoteAcceptance accepted() {
        final List<FakeConnector.RfqSent> acceptances = connector.rfq("ACCEPT");
        assertThat(acceptances).isNotEmpty();
        return (QuoteAcceptance) acceptances.get(acceptances.size() - 1).payload();
    }

    private static ExecutionReportEvent rfqReport(final ClOrdId id, final Side side, final ExecType type,
                                                  final long quantity) {
        return new ExecutionReportEvent(0L, id, null, BOND, side, type, 0L, quantity, quantity,
                (long) VALUE, null, true);
    }
}
