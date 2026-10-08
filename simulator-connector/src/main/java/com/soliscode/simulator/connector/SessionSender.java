package com.soliscode.simulator.connector;

/**
 * Narrow interface between the {@link ArtioMarketConnector}'s logic and
 * an underlying FIX session. The connector emits {@link
 * FixOutboundMessage} values; implementations adapt those to the
 * specific session technology (real Artio {@code Session} in
 * production, capture-only stubs in tests).
 *
 * <p>Implementations must be safe to call from the agent's drain
 * thread while the underlying transport's I/O thread is running. The
 * transport itself need not be thread-safe — an Artio {@code Session}
 * is not — so an implementation over such a transport serialises its
 * calls against the I/O thread.
 */
public interface SessionSender {

    /**
     * Attempt to send the message on this session. Returns {@code true}
     * if accepted; {@code false} if the outbound buffer cannot accept
     * the message (back-pressure). Throws if the transport fails; the
     * message was not sent.
     */
    boolean send(FixOutboundMessage message);

    /** Whether the session is currently in the FIX {@code LoggedOn} state. */
    boolean isLoggedOn();

    /** Initiate a graceful FIX {@code Logout} on this session. Idempotent. */
    void requestDisconnect();

    /** Session identity (typically the {@code SenderCompID}). */
    String compId();
}
