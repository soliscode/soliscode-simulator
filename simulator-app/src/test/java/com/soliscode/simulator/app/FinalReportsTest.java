/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.app;

import java.util.ArrayList;
import java.util.List;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.BusinessRejectEvent;
import com.soliscode.simulator.agent.api.ClOrdId;
import com.soliscode.simulator.agent.api.Event;
import com.soliscode.simulator.agent.api.ExecType;
import com.soliscode.simulator.agent.api.ExecutionReportEvent;
import com.soliscode.simulator.agent.api.OrderCancelRejectEvent;
import com.soliscode.simulator.agent.api.QuoteEvent;
import com.soliscode.simulator.agent.api.QuoteId;
import com.soliscode.simulator.agent.api.QuoteReqId;
import com.soliscode.simulator.agent.api.QuoteResponseEvent;
import com.soliscode.simulator.agent.api.QuoteStatusEvent;
import com.soliscode.simulator.agent.api.RfqEvent;
import com.soliscode.simulator.agent.api.Side;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link FinalReports} (T-0077): which reports say all the
 * market will of an order, under which ids, and only once armed.
 */
final class FinalReportsTest {

    private static final AgentId AGENT = new AgentId("A");
    private static final int TOO_LATE = 0;
    private static final int UNKNOWN_ORDER = 1;
    private static final int OTHER = 2;

    private final List<Event> delivered = new ArrayList<>();
    private final FinalReports finals = new FinalReports((target, event) -> delivered.add(event));

    @Test
    void shouldNoteNothingUntilArmedAndPassEverythingOn() {
        finals.enqueue(AGENT, report("O1", null, ExecType.CANCELED, 0L));
        finals.arm();
        finals.enqueue(AGENT, report("O2", null, ExecType.CANCELED, 0L));

        assertThat(finals.isAnswered(id("O1"))).isFalse();
        assertThat(finals.isAnswered(id("O2"))).isTrue();
        assertThat(delivered).hasSize(2);
    }

    @Test
    void shouldTakeAReportThatLeavesNothingWorkingUnderEitherId() {
        finals.arm();
        finals.enqueue(AGENT, report("C1", "O1", ExecType.CANCELED, 0L));
        finals.enqueue(AGENT, report("O2", null, ExecType.TRADE, 0L));
        finals.enqueue(AGENT, report("O3", null, ExecType.PARTIAL_FILL, 20L));
        finals.enqueue(AGENT, report("O4", null, ExecType.NEW, 100L));

        assertThat(finals.isAnswered(id("O1"))).as("the cancelled order, by OrigClOrdID").isTrue();
        assertThat(finals.isAnswered(id("C1"))).isTrue();
        assertThat(finals.isAnswered(id("O2"))).as("filled in full").isTrue();
        assertThat(finals.isAnswered(id("O3"))).as("still working").isFalse();
        assertThat(finals.isAnswered(id("O4"))).isFalse();
    }

    @Test
    void shouldTakeACancelRejectUnlessItSaysTheFinalReportIsStillToCome() {
        finals.arm();
        finals.enqueue(AGENT, reject("C1", "O1", TOO_LATE));
        finals.enqueue(AGENT, reject("C2", "O2", UNKNOWN_ORDER));
        finals.enqueue(AGENT, reject("C3", "O3", OTHER));

        assertThat(finals.isAnswered(id("O1"))).as("finished: the report that finished it is due").isFalse();
        assertThat(finals.isAnswered(id("O2"))).as("unknown to the market").isTrue();
        assertThat(finals.isAnswered(id("O3"))).as("refused, and still working").isTrue();
    }

    /** T-0087, F-008 R-07: what answers an acceptance in flight, or a quote withdrawn, at stop. */
    @Test
    void shouldTakeTheAnswerToAnRfqMessage() {
        finals.arm();
        finals.enqueue(AGENT, new ExecutionReportEvent(0L, id("A1"), null, "AAPL", Side.BUY, ExecType.TRADE, 0L,
                100L, 100L, 100L, null, true));
        finals.enqueue(AGENT, new ExecutionReportEvent(0L, id("A2"), null, "AAPL", Side.BUY, ExecType.REJECTED, 0L,
                0L, 0L, 0L, "not live", true));
        finals.enqueue(AGENT, new QuoteStatusEvent(0L, null, new QuoteId("Q1"), "AAPL",
                QuoteStatusEvent.Status.CANCELED_FOR_SYMBOL, 1, null));
        finals.enqueue(AGENT, new QuoteResponseEvent(0L, new QuoteId("Q2"), "AAPL",
                QuoteResponseEvent.ResponseType.DONE_AWAY, 5, RfqEvent.NO_PRICE, null));
        finals.enqueue(AGENT, new BusinessRejectEvent(0L, "AJ", "A3", 6, null));
        finals.enqueue(AGENT, new QuoteStatusEvent(0L, new QuoteReqId("R1"), null, "AAPL",
                QuoteStatusEvent.Status.EXPIRED, 7, null));
        finals.enqueue(AGENT, new QuoteStatusEvent(0L, null, new QuoteId("Q3"), "AAPL",
                QuoteStatusEvent.Status.ACCEPTED, 0, null));

        assertThat(finals.isAnswered(id("A1"))).as("an acceptance's fill").isTrue();
        assertThat(finals.isAnswered(id("A2"))).as("an acceptance refused").isTrue();
        assertThat(finals.isAnswered(id("Q1"))).as("a withdrawal confirmed").isTrue();
        assertThat(finals.isAnswered(id("Q2"))).as("a quote done away").isTrue();
        assertThat(finals.isAnswered(id("A3"))).as("a message refused").isTrue();
        assertThat(finals.isAnswered(id("R1"))).as("a status of a request names no message owed").isFalse();
        assertThat(finals.isAnswered(id("Q3"))).as("an acknowledgement: a withdrawal may still be due").isFalse();
    }

    /** T-0121, F-005 R-22: what answers a counter at stop, beside a fill or a business reject under its id. */
    @Test
    void shouldTakeTheAnswerToACounter() {
        finals.arm();
        finals.enqueue(AGENT, new QuoteStatusEvent(0L, new QuoteReqId("R2"), new QuoteId("Q4"), "AAPL",
                QuoteStatusEvent.Status.ACCEPTED, 0, "Counter declined: the quote stands", null,
                RfqEvent.NO_PRICE, 0L, RfqEvent.NO_PRICE, 0L, true, null, "K1"));
        finals.enqueue(AGENT, new QuoteStatusEvent(0L, null, new QuoteId("R3"), "AAPL",
                QuoteStatusEvent.Status.REJECTED, 5, null, null, RfqEvent.NO_PRICE, 0L, RfqEvent.NO_PRICE, 0L, true,
                null, "K2"));
        finals.enqueue(AGENT, new QuoteEvent(0L, new QuoteReqId("R4"), new QuoteId("Q5"), "AAPL", RfqEvent.NO_PRICE,
                0L, 100L, 10L, true, null, null, "K3"));
        finals.enqueue(AGENT, new QuoteEvent(0L, new QuoteReqId("R4"), new QuoteId("Q6"), "AAPL", RfqEvent.NO_PRICE,
                0L, 100L, 10L, true, null, null));
        finals.enqueue(AGENT, new QuoteStatusEvent(0L, new QuoteReqId("R5"), new QuoteId("Q7"), "AAPL",
                QuoteStatusEvent.Status.ACCEPTED, 0, null));

        assertThat(finals.isAnswered(id("K1"))).as("a decline, by its QuoteRespID, at status 0").isTrue();
        assertThat(finals.isAnswered(id("Q4"))).as("the countered quote is not ended by it").isFalse();
        assertThat(finals.isAnswered(id("K2"))).as("a counter refused").isTrue();
        assertThat(finals.isAnswered(id("K3"))).as("a re-quote naming the counter").isTrue();
        assertThat(finals.isAnswered(id("Q6"))).as("a quote that answers no counter").isFalse();
        assertThat(finals.isAnswered(id("Q7"))).as("a 0 naming no counter").isFalse();
    }

    private static ClOrdId id(final String value) {
        return new ClOrdId(value);
    }

    private static ExecutionReportEvent report(final String clOrdId, final @Nullable String origClOrdId,
                                               final ExecType type, final long leaves) {
        return new ExecutionReportEvent(0L, id(clOrdId), origClOrdId == null ? null : id(origClOrdId), "AAPL",
                Side.BUY, type, leaves, 100L - leaves, type == ExecType.NEW ? 0L : 10L, 100L, null);
    }

    private static OrderCancelRejectEvent reject(final String clOrdId, final String origClOrdId, final int reason) {
        return new OrderCancelRejectEvent(0L, id(clOrdId), id(origClOrdId), OrderCancelRejectEvent.ResponseTo.CANCEL,
                reason, null);
    }
}
