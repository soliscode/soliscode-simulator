package com.soliscode.simulator.connector;

/**
 * Narrow interface between the {@link ArtioMarketConnector}'s logic and
 * an underlying FIX session. The connector emits {@link
 * FixOutboundMessage} values; implementations adapt those to the
 * specific session technology (real Artio {@code Session} in
 * production, capture-only stubs in tests).
 *
 * <p>Methods are thread-safe with respect to concurrent calls from the
 * agent's drain thread and the underlying transport's I/O thread —
 * matching the Artio session contract (sessions are pure data; the
 * {@code trySend} write path and the inbound dispatch read path use
 * disjoint internal state).
 */
public interface SessionSender {

    /**
     * Attempt to send the message on this session. Returns {@code true}
     * if accepted; {@code false} if the outbound buffer cannot accept
     * the message (back-pressure).
     */
    boolean send(FixOutboundMessage message);

    /** Whether the session is currently in the FIX {@code LoggedOn} state. */
    boolean isLoggedOn();

    /** Initiate a graceful FIX {@code Logout} on this session. Idempotent. */
    void requestDisconnect();

    /** Session identity (typically the {@code SenderCompID}). */
    String compId();
}
