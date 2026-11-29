/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agents.core;

import java.util.List;
import java.util.Random;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.soliscode.simulator.agent.api.AgentDriver;
import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.MarketConnectorState;
import com.soliscode.simulator.agent.api.Order;
import com.soliscode.simulator.agent.api.OrderType;
import com.soliscode.simulator.agent.api.PrivateSignal;
import com.soliscode.simulator.agent.api.Side;
import com.soliscode.simulator.agent.api.StartContext;
import com.soliscode.simulator.agent.api.TimeInForce;
import com.soliscode.simulator.agent.api.TradingStatusEvent;
import com.soliscode.simulator.agent.api.TradingStatusEvent.Phase;
import com.soliscode.simulator.agent.api.WakeupContext;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

/**
 * Unit tests for the agents' phase awareness (T-0088): what a taker, a
 * maker and a noise trader do in each trading phase the market reports,
 * fed {@link TradingStatusEvent}s directly, with no market.
 */
final class PhaseAwareAgentsTest {

    private static final long SECOND = 1_000_000_000L;
    private static final int CONTINUOUS = 17;
    private static final int PRE_OPEN = 21;
    private static final int HALTED = 2;
    private static final int CLOSED = 18;
    private static final int IMBALANCE = 15;

    private FakeConnector connector;
    private FakeKernel kernel;
    /** How many of the connector's requests {@link #settle} has answered. */
    private int sentBefore;

    @BeforeEach
    void setUp() {
        connector = new FakeConnector();
        kernel = new FakeKernel();
    }

    // ---- the phase an agent holds ------------------------------------------

    @Test
    void anAgentUnawareOfPhasesTakesEveryInstrumentToTradeContinuously() {
        final ValueAgent agent = valueAgent(PhaseBehaviour.UNAWARE);

        status(agent, CLOSED, null);

        assertThat(agent.phase(0)).isEqualTo(Phase.TRADING);
        mispriced(agent);
        assertThat(connector.orders()).hasSize(1);
        assertThat(connector.last().order().tif()).isEqualTo(TimeInForce.IMMEDIATE_OR_CANCEL);
    }

    @Test
    void anAwareAgentHoldsTheLastPhaseAndIgnoresNewsAndUnknownStatuses() {
        final ValueAgent agent = valueAgent(aware(0.0, OrderType.LIMIT, 1.0));

        status(agent, HALTED, null);
        status(agent, IMBALANCE, null);
        status(agent, 20, null);

        assertThat(agent.phase(0)).isEqualTo(Phase.HALTED);
    }

    @Test
    void anAwareAgentIgnoresTheStatusOfAnInstrumentItDoesNotTrade() {
        final ValueAgent agent = valueAgent(aware(0.0, OrderType.LIMIT, 1.0));

        agent.onTradingStatus(new TradingStatusEvent(1L, Events.MSFT, CLOSED, null));

        assertThat(agent.phase(0)).isEqualTo(Phase.TRADING);
    }

    // ---- a taker -----------------------------------------------------------

    @Test
    void aTakerTakesLiquidityWhileTheInstrumentTradesContinuously() {
        final ValueAgent agent = valueAgent(aware(1.0, OrderType.LIMIT, 1.0));

        status(agent, CONTINUOUS, null);
        mispriced(agent);

        assertThat(connector.last().order().tif()).isEqualTo(TimeInForce.IMMEDIATE_OR_CANCEL);
    }

    @Test
    void aTakerSendsNothingWhileTheInstrumentIsHaltedOrClosed() {
        final ValueAgent agent = valueAgent(aware(1.0, OrderType.LIMIT, 1.0));

        status(agent, HALTED, null);
        mispriced(agent);
        status(agent, CLOSED, null);
        mispriced(agent);

        assertThat(connector.orders()).isEmpty();
    }

    @Test
    void aTakerSendsALimitOrderForTheOpeningCrossInTheOpeningCall() {
        final ValueAgent agent = valueAgent(aware(1.0, OrderType.LIMIT, 1.0));

        status(agent, PRE_OPEN, null);
        mispriced(agent);

        final Order order = connector.last().order();
        assertThat(order.type()).isEqualTo(OrderType.LIMIT);
        assertThat(order.tif()).isEqualTo(TimeInForce.AT_THE_OPENING);
        assertThat(order.side()).isEqualTo(Side.BUY);
        assertThat(order.limitPriceTicks()).as("the best opposite quote").isEqualTo(106L);
    }

    @Test
    void aCallAfterContinuousTradingIsTheClosingCall() {
        final ValueAgent agent = valueAgent(aware(1.0, OrderType.LIMIT, 1.0));

        status(agent, CONTINUOUS, null);
        status(agent, PRE_OPEN, null);
        mispriced(agent);

        assertThat(agent.inClosingCall(0)).isTrue();
        assertThat(connector.last().order().tif()).isEqualTo(TimeInForce.AT_THE_CLOSE);
    }

    @Test
    void aCallAfterATradeSeenArrivingIsTheClosingCallThoughTheMarketNeverSaidItWasTrading() {
        // A market may send no status for an instrument in continuous trading: silence means trading.
        final ValueAgent agent = valueAgent(aware(1.0, OrderType.LIMIT, 1.0));
        agent.onMarketData(Events.bookWithTrade(new long[] {104, 500}, new long[] {106, 500}, 105L, 10L));
        agent.onMarketData(Events.bookWithTrade(new long[] {104, 500}, new long[] {106, 500}, 106L, 20L));

        status(agent, 22, null);

        assertThat(agent.inClosingCall(0)).isTrue();
    }

    @Test
    void aReconnectFromTheOpeningCallIntoTheClosingCallIsTakenForTheClose() {
        final ValueAgent agent = valueAgent(aware(1.0, OrderType.LIMIT, 1.0));
        agent.onMarketData(Events.bookWithTrade(new long[] {104, 500}, new long[] {106, 500}, 105L, 10L));
        status(agent, PRE_OPEN, null);
        assertThat(agent.inClosingCall(0)).isFalse();

        // The sessions drop in the opening call and come back in the closing one: the restored market data,
        // which shows the day's trading, comes before the answer to the status request, a call with no 625.
        agent.onSessionState(Events.state(MarketConnectorState.DEGRADED));
        agent.onMarketData(Events.bookWithTrade(new long[] {107, 500}, new long[] {109, 500}, 108L, 300L));
        agent.onSessionState(Events.state(MarketConnectorState.READY));
        status(agent, 22, null);

        assertThat(agent.inClosingCall(0)).isTrue();
        mispriced(agent);
        assertThat(connector.last().order().tif()).isEqualTo(TimeInForce.AT_THE_CLOSE);
    }

    @Test
    void aReconnectWithinTheOpeningCallKeepsItTheOpeningCall() {
        final ValueAgent agent = valueAgent(aware(1.0, OrderType.LIMIT, 1.0));
        agent.onMarketData(Events.bookWithTrade(new long[] {104, 500}, new long[] {106, 500}, 105L, 10L));
        status(agent, PRE_OPEN, null);

        agent.onSessionState(Events.state(MarketConnectorState.DEGRADED));
        // Nothing has traded: the restored market data repeats the last trade.
        agent.onMarketData(Events.bookWithTrade(new long[] {103, 500}, new long[] {106, 500}, 105L, 10L));
        agent.onSessionState(Events.state(MarketConnectorState.READY));
        status(agent, 22, null);

        assertThat(agent.inClosingCall(0)).isFalse();
    }

    @Test
    void theLastTradeInTheFirstMarketDataIsNotATradeSinceTheClose() {
        final ValueAgent agent = valueAgent(aware(1.0, OrderType.LIMIT, 1.0));
        // Yesterday's last trade, in the snapshot taken in the pre-open, and repeated by later updates.
        agent.onMarketData(Events.bookWithTrade(new long[] {104, 500}, new long[] {106, 500}, 105L, 10L));
        agent.onMarketData(Events.bookWithTrade(new long[] {103, 500}, new long[] {106, 500}, 105L, 10L));

        status(agent, PRE_OPEN, null);

        assertThat(agent.inClosingCall(0)).isFalse();
    }

    @Test
    void theMarketsWordOnWhichCallItIsTakesPrecedence() {
        final ValueAgent opening = valueAgent(aware(1.0, OrderType.LIMIT, 1.0));
        status(opening, CONTINUOUS, null);
        status(opening, PRE_OPEN, TradingStatusEvent.OPENING);
        assertThat(opening.inClosingCall(0)).isFalse();

        final ValueAgent closing = valueAgent(aware(1.0, OrderType.LIMIT, 1.0));
        status(closing, PRE_OPEN, TradingStatusEvent.CLOSING);
        assertThat(closing.inClosingCall(0)).isTrue();
    }

    @Test
    void aCallAfterTheInstrumentClosedIsTheOpeningCallAgain() {
        final ValueAgent agent = valueAgent(aware(1.0, OrderType.LIMIT, 1.0));

        status(agent, CONTINUOUS, null);
        status(agent, CLOSED, null);
        status(agent, PRE_OPEN, null);

        assertThat(agent.inClosingCall(0)).isFalse();
    }

    @Test
    void aCallAfterAHaltReopensTheInstrumentAndATakerSendsNothingIntoIt() {
        final ValueAgent agent = valueAgent(aware(1.0, OrderType.LIMIT, 1.0));

        status(agent, CONTINUOUS, null);
        status(agent, HALTED, null);
        status(agent, PRE_OPEN, null);
        mispriced(agent);

        assertThat(agent.inReopeningCall(0)).isTrue();
        assertThat(agent.inClosingCall(0)).as("not the close, though it has traded").isFalse();
        assertThat(connector.orders()).isEmpty();

        status(agent, CONTINUOUS, null);
        mispriced(agent);
        assertThat(connector.last().order().tif()).as("trading again").isEqualTo(TimeInForce.IMMEDIATE_OR_CANCEL);
    }

    @Test
    void theMarketsWordOnWhichCallItIsDecidesEvenAfterAHalt() {
        final ValueAgent agent = valueAgent(aware(1.0, OrderType.LIMIT, 1.0));

        status(agent, CONTINUOUS, null);
        status(agent, HALTED, null);
        status(agent, PRE_OPEN, TradingStatusEvent.CLOSING);

        assertThat(agent.inReopeningCall(0)).isFalse();
        assertThat(agent.inClosingCall(0)).isTrue();
    }

    @Test
    void aPreTradingSessionBeginsANewDaySoTheNextCallIsTheOpeningOne() {
        final ValueAgent agent = valueAgent(aware(1.0, OrderType.LIMIT, 1.0));

        status(agent, CONTINUOUS, null);
        status(agent, CONTINUOUS, TradingStatusEvent.POST_TRADING);
        // Straight from after-hours to the next pre-market, with no CLOSED between.
        status(agent, CONTINUOUS, TradingStatusEvent.PRE_TRADING);
        status(agent, PRE_OPEN, null);

        assertThat(agent.inClosingCall(0)).isFalse();
    }

    @Test
    void aCallTheMarketSaysIsAnIntradayAuctionReopensTheInstrumentTooUntilTheNextCall() {
        final ValueAgent agent = valueAgent(aware(1.0, OrderType.LIMIT, 1.0));

        status(agent, CONTINUOUS, null);
        status(agent, PRE_OPEN, TradingStatusEvent.INTRADAY_AUCTION);
        assertThat(agent.inReopeningCall(0)).isTrue();
        status(agent, 22, null);
        assertThat(agent.inReopeningCall(0)).as("one call following another keeps what it was").isTrue();

        status(agent, CONTINUOUS, null);
        status(agent, PRE_OPEN, null);
        assertThat(agent.inReopeningCall(0)).isFalse();
        assertThat(agent.inClosingCall(0)).isTrue();
    }

    @Test
    void aTakerSendsAMarketOrderForTheCrossWhenToldTo() {
        final ValueAgent agent = valueAgent(aware(1.0, OrderType.MARKET, 1.0));

        status(agent, PRE_OPEN, null);
        mispriced(agent);

        assertThat(connector.last().order().type()).isEqualTo(OrderType.MARKET);
        assertThat(connector.last().order().tif()).isEqualTo(TimeInForce.AT_THE_OPENING);
    }

    @Test
    void aTakerKeepsOneAuctionOrderWorkingAtATime() {
        final ValueAgent agent = valueAgent(aware(1.0, OrderType.LIMIT, 1.0));

        status(agent, PRE_OPEN, null);
        mispriced(agent);
        mispriced(agent);

        assertThat(connector.orders()).hasSize(1);
    }

    @Test
    void aTakerSendsNoAuctionOrderWhenItsProbabilityIsZero() {
        final ValueAgent agent = valueAgent(aware(0.0, OrderType.LIMIT, 1.0));

        status(agent, PRE_OPEN, null);
        mispriced(agent);

        assertThat(connector.orders()).isEmpty();
    }

    @Test
    void aTakerSendsAuctionOrdersAtAboutTheShareOfArrivalsItIsGiven() {
        final ValueAgent agent = valueAgent(aware(0.25, OrderType.LIMIT, 1.0));
        status(agent, PRE_OPEN, null);
        observe(agent, 110.0);
        agent.onMarketData(Events.book(new long[] {104, 500}, new long[] {106, 500}));

        int sent = 0;
        for (int i = 0; i < 2_000; i++) {
            agent.onWakeup(new WakeupContext(kernel, 1L, "arrival"));
            if (!connector.orders().isEmpty()) {
                sent++;
                // The order rests for the cross; take it away again so that the next arrival may send.
                agent.onExecutionReport(Events.cancelled(connector.last().id(), connector.last().id(), Side.BUY));
                connector.clear();
            }
        }

        assertThat(sent).isBetween(400, 600);
    }

    @Test
    void aTakerActsAtTheShareOfArrivalsItIsGivenInExtendedHours() {
        final ValueAgent none = valueAgent(aware(0.0, OrderType.LIMIT, 0.0));
        status(none, CONTINUOUS, TradingStatusEvent.PRE_TRADING);
        mispriced(none);
        assertThat(none.phase(0)).isEqualTo(Phase.EXTENDED);
        assertThat(connector.orders()).isEmpty();

        final ValueAgent all = valueAgent(aware(0.0, OrderType.LIMIT, 1.0));
        status(all, CONTINUOUS, TradingStatusEvent.POST_TRADING);
        mispriced(all);
        assertThat(connector.orders()).hasSize(1);
        assertThat(connector.last().order().tif()).isEqualTo(TimeInForce.IMMEDIATE_OR_CANCEL);
    }

    @Test
    void extendedHoursDoNotMakeTheNextCallAClosingOne() {
        final ValueAgent agent = valueAgent(aware(1.0, OrderType.LIMIT, 1.0));

        status(agent, CONTINUOUS, TradingStatusEvent.PRE_TRADING);
        status(agent, PRE_OPEN, null);

        assertThat(agent.inClosingCall(0)).as("pre-market, then the opening call").isFalse();
    }

    // ---- a maker -----------------------------------------------------------

    @Test
    void aMakerWithdrawsItsQuotesInAHaltAndQuotesAgainWhenTradingResumes() {
        final MarketMakerAgent maker = maker();
        status(maker, CONTINUOUS, null);
        maker.onStart(new StartContext(kernel));
        assertThat(maker.bidQuote(0)).isNotNull();
        maker.onExecutionReport(Events.acknowledged(connector.sent().get(0).id(), Side.BUY, 100));
        maker.onExecutionReport(Events.acknowledged(connector.sent().get(1).id(), Side.SELL, 100));
        connector.clear();

        status(maker, HALTED, null);

        assertThat(connector.cancels()).hasSize(2);
        for (final FakeConnector.Sent sent : connector.sent()) {
            maker.onExecutionReport(Events.cancelled(sent.id(), sent.cancel().origClOrdId(), sent.cancel().side()));
        }
        assertThat(maker.bidQuote(0)).isNull();
        connector.clear();
        status(maker, CONTINUOUS, null);
        assertThat(connector.orders()).as("a new bid and ask").hasSize(2);
    }

    @Test
    void anAwareMakerQuotesNothingUntilToldThePhaseThenQuotesAtOnce() {
        final MarketMakerAgent maker = maker();

        maker.onStart(new StartContext(kernel));
        assertThat(connector.orders()).as("not yet told the phase").isEmpty();

        status(maker, CONTINUOUS, null);
        assertThat(connector.orders()).as("a bid and an ask").hasSize(2);
    }

    @Test
    void anAwareMakerToldNothingTakesTheInstrumentToTradeOnceItsWaitIsOver() {
        final MarketMakerAgent maker = maker();
        maker.onStart(new StartContext(kernel));
        assertThat(connector.orders()).isEmpty();

        kernel.advanceSeconds(1.0);
        maker.onWakeup(new WakeupContext(kernel, 1L, "requote"));
        assertThat(connector.orders()).as("still waiting").isEmpty();
        kernel.advanceSeconds(1.0);
        maker.onWakeup(new WakeupContext(kernel, 1L, "requote"));

        assertThat(connector.orders()).as("the market said nothing in 2 s").hasSize(2);
    }

    @Test
    void anInstrumentTakenToTradeBecauseTheWaitRanOutIsCountedOnce() {
        final MarketMakerAgent told = maker();
        told.onStart(new StartContext(kernel));
        status(told, CONTINUOUS, null);
        final MarketMakerAgent untold = maker();
        untold.onStart(new StartContext(kernel));
        assertThat(untold.phasesAssumed()).as("still waiting").isZero();

        kernel.advanceSeconds(2.0);
        told.onWakeup(new WakeupContext(kernel, 1L, "requote"));
        untold.onWakeup(new WakeupContext(kernel, 1L, "requote"));
        kernel.advanceSeconds(1.0);
        untold.onWakeup(new WakeupContext(kernel, 1L, "requote"));
        status(untold, CONTINUOUS, null);
        untold.onWakeup(new WakeupContext(kernel, 1L, "requote"));

        assertThat(told.phasesAssumed()).as("the market said its phase in time").isZero();
        assertThat(untold.phasesAssumed()).as("one instrument, however often asked, and though told later")
                .isEqualTo(1);
        assertThat(valueAgent(PhaseBehaviour.UNAWARE).phasesAssumed()).as("unaware: never waits").isZero();
    }

    @Test
    void anAwareTakerSendsNothingUntilToldThePhase() {
        final ValueAgent agent = valueAgent(aware(1.0, OrderType.LIMIT, 1.0));

        mispriced(agent);
        assertThat(connector.orders()).isEmpty();

        status(agent, CONTINUOUS, null);
        mispriced(agent);
        assertThat(connector.orders()).hasSize(1);
    }

    @Test
    void aMakerSendsNothingWhileClosedAndQuotesWhenTheInstrumentOpens() {
        final MarketMakerAgent maker = maker();
        status(maker, CONTINUOUS, null);
        maker.onStart(new StartContext(kernel));
        settle(maker);
        final List<FakeConnector.Sent> quotes = List.copyOf(connector.sent());
        assertThat(quotes).as("a bid and an ask").hasSize(2);
        connector.clear();
        sentBefore = 0;

        status(maker, CLOSED, null);
        maker.onWakeup(new WakeupContext(kernel, 1L, "requote"));
        assertThat(connector.sent()).as("no cancel, which a closed instrument refuses").isEmpty();

        // The venue ends the day orders at its close and says so, unasked.
        for (final FakeConnector.Sent quote : quotes) {
            maker.onExecutionReport(Events.cancelled(quote.id(), quote.id(), quote.order().side()));
        }
        assertThat(maker.bidQuote(0)).isNull();
        assertThat(maker.askQuote(0)).isNull();
        maker.onWakeup(new WakeupContext(kernel, 1L, "requote"));
        assertThat(connector.sent()).as("still closed: nothing sent").isEmpty();

        status(maker, PRE_OPEN, null);
        assertThat(connector.orders()).as("a new bid and ask for the opening call").hasSize(2);
        assertThat(maker.bidQuote(0)).isNotNull();
        assertThat(maker.askQuote(0)).isNotNull();
    }

    @Test
    void inACallAMakerDoesNotMoveAwayFromAnOrderForTheCrossPricedAtItsQuote() {
        final MarketMakerAgent maker = maker();
        status(maker, CONTINUOUS, null);
        maker.onStart(new StartContext(kernel));
        maker.onExecutionReport(Events.acknowledged(connector.sent().get(0).id(), Side.BUY, 100));
        maker.onExecutionReport(Events.acknowledged(connector.sent().get(1).id(), Side.SELL, 100));
        status(maker, PRE_OPEN, null);
        connector.clear();

        // A value trader's buy for the cross, at the maker's ask of 102, shows in the book.
        maker.onMarketData(Events.book(new long[] {102, 40, 98, 100}, new long[] {102, 100}));
        maker.onWakeup(new WakeupContext(kernel, 1L, "requote"));

        assertThat(connector.sent()).as("its ask stays at 102, where the cross can meet it").isEmpty();
        assertThat(maker.askQuote(0).priceTicks()).isEqualTo(102L);
    }

    @Test
    void inACallAMakerWithInventoryHoldsItsQuotesWhenOneSitsAtTheLastTrade() {
        final MarketMakerAgent maker = maker();
        status(maker, CONTINUOUS, null);
        maker.onStart(new StartContext(kernel));
        settle(maker);
        // Bought 200 at its bid: two lots of skew, 2 ticks, the half spread.
        for (int i = 0; i < 2; i++) {
            final OpenOrder bid = maker.bidQuote(0);
            maker.onExecutionReport(Events.fill(bid.clOrdId(), Side.BUY, 100, bid.priceTicks(), 100, 0));
            settle(maker);
        }
        assertThat(maker.position(0)).isEqualTo(200L);
        // Someone else trades at the maker's ask; then the opening call.
        maker.onMarketData(Events.bookWithTrade(new long[] {}, new long[] {}, maker.askQuote(0).priceTicks(), 10L));
        settle(maker);
        status(maker, PRE_OPEN, null);
        settle(maker);
        final long ask = maker.askQuote(0).priceTicks();
        connector.clear();
        sentBefore = 0;

        for (int i = 0; i < 4; i++) {
            maker.onMarketData(Events.bookWithTrade(new long[] {}, new long[] {}, ask, 10L));
            maker.onWakeup(new WakeupContext(kernel, 1L, "requote"));
            settle(maker);
        }

        assertThat(connector.replaces()).as("its quotes stand through the call").isEmpty();
        assertThat(maker.askQuote(0).priceTicks()).isEqualTo(ask);
    }

    @Test
    void aCallTheMarketMarksPreTradingIsTheOpeningCall() {
        final ValueAgent agent = valueAgent(aware(1.0, OrderType.LIMIT, 1.0));

        status(agent, CONTINUOUS, null);
        status(agent, CONTINUOUS, TradingStatusEvent.POST_TRADING);
        status(agent, PRE_OPEN, TradingStatusEvent.PRE_TRADING);

        assertThat(agent.inClosingCall(0)).isFalse();
        assertThat(agent.inReopeningCall(0)).isFalse();
    }

    @Test
    void aMakerHoldsToTheLastTradeInACallRatherThanTheOtherQuotes() {
        final MarketMakerAgent maker = maker();
        status(maker, CONTINUOUS, null);
        maker.onStart(new StartContext(kernel));
        maker.onMarketData(Events.bookWithTrade(new long[] {108, 500, 98, 100}, new long[] {102, 100, 112, 500},
                101L, 10L));
        assertThat(maker.fairValue(0)).as("trading: the others' mid").isEqualTo(110L);

        status(maker, PRE_OPEN, null);

        assertThat(maker.fairValue(0)).as("in a call: the last trade").isEqualTo(101L);
    }

    // ---- a noise trader ----------------------------------------------------

    @Test
    void aNoiseTraderSendsOnlyWhileItsInstrumentTradesContinuously() {
        final NoiseAgent noise = new NoiseAgent(new AgentId("NOISE"), connector, new Random(1L), 10.0, 0L,
                Events.AAPL, 10L, 100L);
        noise.setPhaseBehaviour(aware(0.0, OrderType.LIMIT, 1.0));
        AgentDriver.wireKernel(noise, kernel);

        status(noise, CLOSED, null);
        noise.onWakeup(new WakeupContext(kernel, 1L, "arrival"));
        assertThat(connector.orders()).isEmpty();

        status(noise, CONTINUOUS, null);
        noise.onWakeup(new WakeupContext(kernel, 1L, "arrival"));
        assertThat(connector.orders()).hasSize(1);
    }

    // ---- the behaviour itself ----------------------------------------------

    @Test
    void theBehaviourRefusesAProbabilityOutsideZeroToOneAndAnOrderTypeOtherThanLimitOrMarket() {
        assertThatIllegalArgumentException().isThrownBy(() -> aware(1.5, OrderType.LIMIT, 1.0));
        assertThatIllegalArgumentException().isThrownBy(() -> aware(0.5, OrderType.LIMIT, -0.1));
        assertThatIllegalArgumentException().isThrownBy(() -> aware(Double.NaN, OrderType.LIMIT, 1.0));
        assertThatIllegalArgumentException().isThrownBy(() -> aware(0.5, OrderType.STOP, 1.0));
    }

    // ---- helpers -----------------------------------------------------------


    /** Acknowledge every new order and replace the agent has sent since the last call, as a market would. */
    private void settle(final TradingAgent agent) {
        final List<FakeConnector.Sent> sent = connector.sent();
        for (int i = sentBefore; i < sent.size(); i++) {
            final FakeConnector.Sent s = sent.get(i);
            if (s.order() != null) {
                agent.onExecutionReport(Events.acknowledged(s.id(), s.order().side(), s.order().quantity()));
            } else if (s.replace() != null) {
                agent.onExecutionReport(Events.replaced(s.id(), s.replace().origClOrdId(), s.replace().side(),
                        s.replace().quantity()));
            }
        }
        sentBefore = sent.size();
    }

    private static PhaseBehaviour aware(final double callProbability, final OrderType type,
                                        final double extendedActivity) {
        return new PhaseBehaviour(true, callProbability, type, extendedActivity);
    }

    private ValueAgent valueAgent(final PhaseBehaviour behaviour) {
        final ValueAgent agent = new ValueAgent(new AgentId("VALUE"), connector, Events.AAPL, new Random(3L), 10.0,
                new ValueAgent.Parameters(100.0, 0.5, 2.0, 0.0, 3.0, 10L, 1_000L, 5));
        agent.setPhaseBehaviour(behaviour);
        AgentDriver.wireKernel(agent, kernel);
        return agent;
    }

    private MarketMakerAgent maker() {
        final MarketMakerAgent maker = new MarketMakerAgent(new AgentId("MM"), connector, Events.AAPL,
                new MarketMakerAgent.Parameters(100L, 2L, 100L, 100L, 1L, 5L, 300L, 1_000_000L, 5));
        maker.setPhaseBehaviour(aware(0.0, OrderType.LIMIT, 1.0));
        AgentDriver.wireKernel(maker, kernel);
        return maker;
    }

    private static void status(final TradingAgent agent, final int securityTradingStatus,
                               final @Nullable String subId) {
        agent.onTradingStatus(new TradingStatusEvent(1L, Events.AAPL, securityTradingStatus, subId));
    }

    private static void observe(final ValueAgent agent, final double value) {
        agent.onPrivateSignal(new PrivateSignal(SECOND, PrivateSignal.FUNDAMENTAL_OBSERVATION, Events.AAPL, value));
    }

    /** The value is 110 and the market offers at 106, beyond the threshold of 3: the agent wants to buy. */
    private void mispriced(final ValueAgent agent) {
        observe(agent, 110.0);
        agent.onMarketData(Events.book(new long[] {104, 500}, new long[] {106, 500}));
        agent.onWakeup(new WakeupContext(kernel, 1L, "arrival"));
    }
}
