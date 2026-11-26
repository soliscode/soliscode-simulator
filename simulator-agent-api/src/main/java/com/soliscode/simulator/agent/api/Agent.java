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

    protected Agent(final AgentId idArg) {
        this.id = Objects.requireNonNull(idArg, "id");
    }

    public final AgentId id() {
        return id;
    }

    public final LifecycleState state() {
        return Objects.requireNonNull(state.get());
    }

    /**
     * Convenience accessor for the kernel handle once {@code onInit} has
     * fired. Throws {@link IllegalStateException} if called before init.
     */
    protected final KernelHandle kernel() {
        return Objects.requireNonNull(kernel,
                "kernel handle not yet wired; called from before onInit?");
    }

    // ---- handlers; override as needed -------------------------------------

    public void onInit(final InitContext ctx) { }

    public void onStart(final StartContext ctx) { }

    public void onWakeup(final WakeupContext ctx) { }

    public void onMarketData(final MarketDataEvent e) { }

    public void onExecutionReport(final ExecutionReportEvent e) { }

    public void onOrderCancelReject(final OrderCancelRejectEvent e) { }

    public void onMarketDataSubscriptionFailed(final MarketDataSubscriptionFailedEvent e) { }

    public void onSessionState(final SessionStateEvent e) { }

    public void onMarketEvent(final MarketEvent e) { }

    /** The market's trading status of an instrument changed (T-0088). */
    public void onTradingStatus(final TradingStatusEvent e) { }

    /** The market said something about RFQ: an invitation, a quote shown, a status, a refusal, an outcome (T-0087). */
    public void onRfq(final RfqEvent e) { }

    /** The market refused one of the agent's messages at the business level (35=j, T-0087). */
    public void onBusinessReject(final BusinessRejectEvent e) { }

    public void onPrivateSignal(final PrivateSignal s) { }

    public void onControl(final ControlEvent e) { }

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
