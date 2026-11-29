/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agent.api;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

import org.jspecify.annotations.Nullable;

/**
 * Base class for every agent in the simulator. Concrete agent kinds
 * override one or more of the thirteen {@code onX} handlers; default
 * implementations are no-ops so a minimal agent overrides only what it
 * needs.
 *
 * <p>The lifecycle is owned by the kernel — agent code observes the
 * current state via {@link #state()} but does not transition it. Per
 * ADR-004 + ADR-006.
 *
 * <p>Per-agent serialisation is enforced externally by the kernel's
 * {@code AtomicBoolean} guard; agent code is therefore free to use plain
 * fields (no {@code volatile}, no {@code synchronized}) — exactly one
 * thread invokes the agent's handlers at any time.
 */
public abstract class Agent {

    private final AgentId id;
    private final AtomicReference<LifecycleState> state =
            new AtomicReference<>(LifecycleState.NEW);

    @Nullable private KernelHandle kernel;

    /**
     * Creates an agent in state {@link LifecycleState#NEW}, not yet wired to a kernel.
     *
     * @param idArg the agent's identity, unique in the run
     */
    protected Agent(final AgentId idArg) {
        this.id = Objects.requireNonNull(idArg, "id");
    }

    /**
     * The agent's identity.
     *
     * @return the id the agent was created with
     */
    public final AgentId id() {
        return id;
    }

    /**
     * The agent's lifecycle state, as the kernel last set it.
     *
     * @return the current state, readable from any thread
     */
    public final LifecycleState state() {
        return Objects.requireNonNull(state.get());
    }

    /**
     * Convenience accessor for the kernel handle once {@code onInit} has
     * fired. Throws {@link IllegalStateException} if called before init.
     *
     * @return the agent's own kernel handle
     */
    protected final KernelHandle kernel() {
        return Objects.requireNonNull(kernel,
                "kernel handle not yet wired; called from before onInit?");
    }

    // ---- handlers; override as needed -------------------------------------

    /**
     * The agent has been registered and wired to its kernel handle; the run has not started.
     *
     * @param ctx the agent's kernel handle and the time
     */
    public void onInit(final InitContext ctx) { }

    /**
     * The kernel has started the agent.
     *
     * @param ctx the agent's kernel handle and the time
     */
    public void onStart(final StartContext ctx) { }

    /**
     * A wakeup the agent scheduled has fired.
     *
     * @param ctx the wakeup's tag, the time, and the agent's kernel handle
     */
    public void onWakeup(final WakeupContext ctx) { }

    /**
     * A market data update for an instrument the agent subscribed to.
     *
     * @param e the update
     */
    public void onMarketData(final MarketDataEvent e) { }

    /**
     * An execution report for one of the agent's orders.
     *
     * @param e the report
     */
    public void onExecutionReport(final ExecutionReportEvent e) { }

    /**
     * The market refused one of the agent's cancel or replace requests (35=9).
     *
     * @param e the refusal
     */
    public void onOrderCancelReject(final OrderCancelRejectEvent e) { }

    /**
     * A market data subscription the agent asked for was refused or not confirmed.
     *
     * @param e the failure
     */
    public void onMarketDataSubscriptionFailed(final MarketDataSubscriptionFailedEvent e) { }

    /**
     * One of the agent's FIX sessions changed state.
     *
     * @param e the session's new state
     */
    public void onSessionState(final SessionStateEvent e) { }

    /**
     * An exogenous event from the controller (news, earnings, a halt), scoped to instruments.
     *
     * @param e the event
     */
    public void onMarketEvent(final MarketEvent e) { }

    /**
     * The market's trading status of an instrument changed (T-0088).
     *
     * @param e the instrument's new status
     */
    public void onTradingStatus(final TradingStatusEvent e) { }

    /**
     * The market said something about RFQ: an invitation, a quote shown, a status, a refusal, an outcome (T-0087).
     *
     * @param e what the market said
     */
    public void onRfq(final RfqEvent e) { }

    /**
     * The market refused one of the agent's messages at the business level (35=j, T-0087).
     *
     * @param e the refusal
     */
    public void onBusinessReject(final BusinessRejectEvent e) { }

    /**
     * A private signal from the controller to this agent alone, such as a fundamental observation.
     *
     * @param s the signal
     */
    public void onPrivateSignal(final PrivateSignal s) { }

    /**
     * A kernel-level message from the controller (ADR-009).
     *
     * @param e the command
     */
    public void onControl(final ControlEvent e) { }

    /**
     * The kernel is stopping the agent; it moves to {@code STOPPED} once this returns.
     *
     * @param ctx the reason, the time, and the agent's kernel handle
     */
    public void onStop(final StopContext ctx) { }

    // ---- kernel-internal entry points -------------------------------------
    // Package-private — only callable from co-located kernel glue.

    final void setLifecycleState(final LifecycleState newState) {
        this.state.set(newState);
    }

    final boolean compareAndSetLifecycleState(final LifecycleState expected, final LifecycleState newState) {
        return this.state.compareAndSet(expected, newState);
    }

    final void wireKernel(final KernelHandle k) {
        this.kernel = k;
    }

    /**
     * Dispatch an event to the appropriate handler. Package-private and
     * {@code final} — the kernel is the only caller, and the dispatch
     * logic is part of the {@code Agent} contract, not part of the
     * extensibility surface.
     */
    final void accept(final Event e) {
        switch (e) {
            case WakeupEvent w -> onWakeup(WakeupContext.fromEvent(kernel(), w));
            case MarketDataEvent m -> onMarketData(m);
            case ExecutionReportEvent r -> onExecutionReport(r);
            case OrderCancelRejectEvent cr -> onOrderCancelReject(cr);
            case MarketDataSubscriptionFailedEvent sf -> onMarketDataSubscriptionFailed(sf);
            case SessionStateEvent s -> onSessionState(s);
            case MarketEvent me -> onMarketEvent(me);
            case TradingStatusEvent ts -> onTradingStatus(ts);
            case RfqEvent q -> onRfq(q);
            case BusinessRejectEvent b -> onBusinessReject(b);
            case PrivateSignal ps -> onPrivateSignal(ps);
            case ControlEvent c -> onControl(c);
            case StopEvent st -> onStop(StopContext.fromEvent(kernel(), st));
        }
    }
}
