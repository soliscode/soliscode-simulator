/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.app;

import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.jspecify.annotations.Nullable;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.BusinessRejectEvent;
import com.soliscode.simulator.agent.api.ClOrdId;
import com.soliscode.simulator.agent.api.Event;
import com.soliscode.simulator.agent.api.ExecutionReportEvent;
import com.soliscode.simulator.agent.api.MailboxSink;
import com.soliscode.simulator.agent.api.OrderCancelRejectEvent;
import com.soliscode.simulator.agent.api.QuoteEvent;
import com.soliscode.simulator.agent.api.QuoteResponseEvent;
import com.soliscode.simulator.agent.api.QuoteStatusEvent;

/**
 * Notes, once armed, the orders of which the market has said all it
 * will, on their way to the agents' mailboxes: an execution report that
 * leaves nothing of the order working, or a cancel reject for any reason
 * but that the order is already finished, after which the order is
 * unknown or still working and no report of it is due. A reject saying
 * it is already finished is not enough: the report that finished it is
 * still to come. A run arms it before it stops its agents. Once they
 * have stopped they see no more reports, so it is this that tells the
 * run when the answer to each cancel they sent has come, and the
 * sessions can be logged out without losing it (T-0077).
 */
final class FinalReports implements MailboxSink {

    /** FIX {@code CxlRejReason} 0, too late to cancel: the order is finished, and its final report is due. */
    private static final int TOO_LATE = 0;

    private final MailboxSink delegate;
    private final Set<ClOrdId> answered = ConcurrentHashMap.newKeySet();
    private volatile boolean armed;

    FinalReports(final MailboxSink delegateArg) {
        this.delegate = Objects.requireNonNull(delegateArg, "delegate");
    }

    /** Start noting the orders answered for; until now nothing is kept. */
    void arm() {
        armed = true;
    }

    /** Whether the market has said all it will of the order by this id, since {@link #arm}. */
    boolean isAnswered(final ClOrdId order) {
        return answered.contains(order);
    }

    @Override
    public void enqueue(final AgentId target, final Event event) {
        if (armed) {
            noteAnswered(event);
        }
        delegate.enqueue(target, event);
    }

    /** Note what the event answers for, if it is the last the market will say of an order, a quote or a counter. */
    private void noteAnswered(final Event event) {
        if (event instanceof ExecutionReportEvent report && isFinal(report)) {
            note(report.clOrdId(), report.origClOrdId());
        } else if (event instanceof OrderCancelRejectEvent reject && reject.rejectReason() != TOO_LATE) {
            note(reject.clOrdId(), reject.origClOrdId());
        } else if (event instanceof QuoteStatusEvent status) {
            noteQuoteStatus(status);
        } else if (event instanceof QuoteEvent quote && quote.counter() != null) {
            // A re-quote answering a counter (T-0121).
            answered.add(new ClOrdId(quote.counter()));
        } else if (event instanceof QuoteResponseEvent response && response.quote() != null) {
            answered.add(new ClOrdId(response.quote().value()));
        } else if (event instanceof BusinessRejectEvent reject && reject.refId() != null) {
            answered.add(new ClOrdId(reject.refId()));
        }
    }

    /** Note the quote a status ends, and the counter it answers, if it does either. */
    private void noteQuoteStatus(final QuoteStatusEvent status) {
        if (status.quote() != null && ends(status)) {
            // A withdrawn quote's confirmation, or its refusal, removal or expiry (T-0087); not an
            // acknowledgement.
            answered.add(new ClOrdId(status.quote().value()));
        }
        final String counter = status.responseId();
        if (counter != null) {
            // A counter's decline, expiry or refusal, whatever its status (T-0121, F-005 R-22).
            answered.add(new ClOrdId(counter));
        }
    }

    /** A report under either id, the order's own or a cancel's, can be the one that answers for it. */
    private void note(final ClOrdId id, final @Nullable ClOrdId origId) {
        answered.add(id);
        if (origId != null) {
            answered.add(origId);
        }
    }

    /** A quote's status after which nothing more of it is due: not 0, an acknowledgement. */
    private static boolean ends(final QuoteStatusEvent status) {
        return switch (status.status()) {
            case CANCELED_FOR_SYMBOL, CANCELED_ALL, REJECTED, REMOVED_FROM_MARKET, EXPIRED, QUOTE_NOT_FOUND -> true;
            default -> false;
        };
    }

    private static boolean isFinal(final ExecutionReportEvent report) {
        return switch (report.execType()) {
            case CANCELED, REJECTED, EXPIRED, DONE_FOR_DAY -> true;
            case TRADE, FILL, PARTIAL_FILL -> report.leavesQty() == 0L;
            default -> false;
        };
    }
}
