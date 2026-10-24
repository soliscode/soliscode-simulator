package com.soliscode.simulator.app;

import java.util.ArrayList;
import java.util.List;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.ClOrdId;
import com.soliscode.simulator.agent.api.Event;
import com.soliscode.simulator.agent.api.ExecType;
import com.soliscode.simulator.agent.api.ExecutionReportEvent;
import com.soliscode.simulator.agent.api.OrderCancelRejectEvent;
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
