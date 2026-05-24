package com.soliscode.simulator.agent.api;

/**
 * Session topology for a {@link MarketConnector}. Per ADR-003 and
 * F-003 R-03.
 *
 * <p>{@link #SPLIT} — default and industry norm. Each agent owns two
 * FIX sessions: one to the market's order-entry acceptor (Port A),
 * one to the market's market-data acceptor (Port B). The market under
 * test rejects cross-port messages with {@code BusinessMessageReject}
 * by default (market ADR-008 AC-FS-14/15).
 *
 * <p>{@link #SHARED} — opt-in alternative. Each agent owns one FIX
 * session carrying both order-entry and market-data messages. Only
 * valid against a market configured with a combined acceptor port.
 */
public enum SessionMode {
    SPLIT,
    SHARED
}
