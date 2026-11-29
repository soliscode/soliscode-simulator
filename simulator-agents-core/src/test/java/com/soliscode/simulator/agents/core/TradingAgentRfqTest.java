/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agents.core;

import java.util.ArrayList;
import java.util.List;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.soliscode.simulator.agent.api.AgentDriver;
import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.BusinessRejectEvent;
import com.soliscode.simulator.agent.api.ClOrdId;
import com.soliscode.simulator.agent.api.ExecType;
import com.soliscode.simulator.agent.api.ExecutionReportEvent;
import com.soliscode.simulator.agent.api.MarketConnector;
import com.soliscode.simulator.agent.api.MarketConnectorState;
import com.soliscode.simulator.agent.api.QuoteId;
import com.soliscode.simulator.agent.api.QuoteReqId;
import com.soliscode.simulator.agent.api.Side;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * RFQ trades in {@link TradingAgent} (T-0087, F-005 R-15, AC-18): an RFQ
 * fill is the agent's trade, applied by the rise in {@code CumQty} under
 * its id, once; the RFQ send helpers count a refusal as the order
 * helpers do.
 */
final class TradingAgentRfqTest {

    private FakeConnector connector;
    private RfqAgent agent;

    @BeforeEach
    void setUp() {
        connector = new FakeConnector();
        agent = new RfqAgent(connector);
    }

    @Test
    void anRfqFillMovesThePositionAtItsPriceAndReachesTheHook() {
        final ClOrdId acceptance = agent.acceptOne();

        agent.onExecutionReport(rfqFill(acceptance, Side.BUY, 5_000L, 5_000L, 25_476L, true));

        assertThat(agent.position(0)).isEqualTo(5_000L);
        assertThat(agent.boughtQuantity(0)).isEqualTo(5_000L);
        assertThat(agent.rfqFills()).isEqualTo(1L);
        assertThat(agent.untrackedFills()).isZero();
        assertThat(agent.untrackedReports()).isZero();
        assertThat(agent.hooked).containsExactly("UST10Y BUY 5000 @25476 " + acceptance.value());
    }

    @Test
    void aRepeatOfAnRfqFillChangesNothingAndIsCounted() {
        final ClOrdId acceptance = agent.acceptOne();
        final ExecutionReportEvent fill = rfqFill(acceptance, Side.BUY, 5_000L, 5_000L, 25_476L, true);

        agent.onExecutionReport(fill);
        agent.onExecutionReport(fill);

        assertThat(agent.position(0)).isEqualTo(5_000L);
        assertThat(agent.rfqFills()).isEqualTo(1L);
        assertThat(agent.duplicateFillReports()).isEqualTo(1L);
    }

    @Test
    void aQuoteFilledInTwoPartsCountsBoth() {
        final QuoteId quote = agent.quote();
        final ClOrdId asOrder = new ClOrdId(quote.value());

        agent.onExecutionReport(rfqFill(asOrder, Side.SELL, 2_000L, 2_000L, 25_480L, true));
        agent.onExecutionReport(rfqFill(asOrder, Side.SELL, 3_000L, 5_000L, 25_480L, true));

        assertThat(agent.position(0)).isEqualTo(-5_000L);
        assertThat(agent.rfqFills()).isEqualTo(2L);
    }

    @Test
    void aFillUnderOneOfTheAgentsRfqIdsWithoutOrdTypeDIsAnRfqFillToo() {
        final ClOrdId acceptance = agent.acceptOne();

        agent.onExecutionReport(rfqFill(acceptance, Side.BUY, 1_000L, 1_000L, 25_476L, false));

        assertThat(agent.position(0)).isEqualTo(1_000L);
        assertThat(agent.rfqFills()).isEqualTo(1L);
        assertThat(agent.untrackedFills()).isZero();
    }

    @Test
    void aFillUnderTheRequestsOwnIdIsAnRfqFill() {
        final QuoteReqId request = agent.request();

        agent.onExecutionReport(rfqFill(new ClOrdId(request.value()), Side.BUY, 1_000L, 1_000L, 25_476L, false));

        assertThat(agent.rfqFills()).isEqualTo(1L);
    }

    @Test
    void aRefusedAcceptanceChangesNothing() {
        final ClOrdId acceptance = agent.acceptOne();

        agent.onExecutionReport(new ExecutionReportEvent(0L, acceptance, null, "UST10Y", Side.BUY, ExecType.REJECTED,
                0L, 0L, 0L, 0L, "not live", true));

        assertThat(agent.position(0)).isZero();
        assertThat(agent.rfqFills()).isZero();
        assertThat(agent.untrackedReports()).isZero();
        assertThat(agent.reports).hasSize(1);
    }

    @Test
    void anRfqFillInAnInstrumentNotTradedIsCountedUntracked() {
        agent.onExecutionReport(new ExecutionReportEvent(0L, new ClOrdId("999"), null, "UST30Y", Side.BUY,
                ExecType.TRADE, 0L, 1_000L, 1_000L, 25_476L, null, true));

        assertThat(agent.untrackedFills()).isEqualTo(1L);
        assertThat(agent.rfqFills()).isZero();
    }

    @Test
    void theRfqSendHelpersCountARefusal() {
        connector.setState(MarketConnectorState.DEGRADED);

        assertThat(agent.request()).isNull();
        assertThat(agent.acceptOne()).isNull();
        assertThat(agent.quote()).isNull();
        assertThat(agent.pass()).isFalse();
        assertThat(agent.withdraw()).isFalse();
        assertThat(agent.decline()).isFalse();
        assertThat(agent.sendFailures()).isEqualTo(6L);
    }

    @Test
    void aBusinessRejectIsCountedAndReachesTheHook() {
        agent.onBusinessReject(new BusinessRejectEvent(0L, "AJ", "456", 6, "Not authorized"));

        assertThat(agent.businessRejects()).isEqualTo(1L);
        assertThat(agent.rejects).hasSize(1);
    }

    @Test
    void theLatestIdsAreRememberedAndTheOldestForgotten() {
        final ClOrdId oldest = agent.acceptOne();
        for (int k = 0; k < RfqFills.CAPACITY; k++) {
            agent.acceptOne();
        }

        // Forgotten: without OrdType D, a fill under it is an order's report, of an order not tracked.
        agent.onExecutionReport(rfqFill(oldest, Side.BUY, 1_000L, 1_000L, 25_476L, false));

        assertThat(agent.rfqFills()).isZero();
        assertThat(agent.untrackedFills()).isEqualTo(1L);
    }

    private static ExecutionReportEvent rfqFill(final ClOrdId id, final Side side, final long lastQty,
                                                final long cumQty, final long price, final boolean previouslyQuoted) {
        return new ExecutionReportEvent(0L, id, null, "UST10Y", side, ExecType.TRADE, 0L, cumQty, lastQty, price, null,
                previouslyQuoted);
    }

    /** A trading agent with no strategy, exposing the RFQ helpers and recording what the hooks see. */
    private static final class RfqAgent extends TradingAgent {
        private final List<String> hooked = new ArrayList<>();
        private final List<ExecutionReportEvent> reports = new ArrayList<>();
        private final List<BusinessRejectEvent> rejects = new ArrayList<>();

        private RfqAgent(final MarketConnector connectorArg) {
            super(new AgentId("AGENT"), connectorArg, List.of("UST10Y"));
            AgentDriver.wireKernel(this, new FakeKernel());
        }

        @Nullable QuoteReqId request() {
            return requestQuote(0, Side.BUY, 1_000L);
        }

        @Nullable ClOrdId acceptOne() {
            return acceptQuote(new QuoteId("Q1"), 0, Side.BUY, 1_000L);
        }

        @Nullable QuoteId quote() {
            return sendQuote(new QuoteReqId("R1"), 0, Side.BUY, 25_480L, 5_000L);
        }

        boolean pass() {
            return passQuote(new QuoteId("Q1"), 0);
        }

        boolean withdraw() {
            return withdrawQuote(new QuoteReqId("R1"), new QuoteId("Q1"), 0);
        }

        boolean decline() {
            return declineRequest(new QuoteReqId("R1"), "UST10Y");
        }

        @Override
        protected void onRfqFill(final int instrument, final Side side, final long quantity, final long priceTicks,
                                 final ClOrdId clOrdId) {
            hooked.add(instrument(instrument) + " " + side + " " + quantity + " @" + priceTicks + " "
                    + clOrdId.value());
        }

        @Override
        protected void afterExecutionReport(final ExecutionReportEvent e) {
            reports.add(e);
        }

        @Override
        protected void afterBusinessReject(final BusinessRejectEvent e) {
            rejects.add(e);
        }
    }
}
