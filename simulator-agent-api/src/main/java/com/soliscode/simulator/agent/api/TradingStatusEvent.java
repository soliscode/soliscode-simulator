/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agent.api;

import java.util.Objects;

import org.jspecify.annotations.Nullable;

/**
 * The market's trading status of an instrument the agent trades, as FIX
 * 4.4's SecurityStatus (35=f) gives it (T-0088): its {@code
 * SecurityTradingStatus} (326), and {@code TradingSessionSubID} (625)
 * where the market sends one. Must-deliver: an agent that misses a
 * change goes on acting in a phase that has ended.
 *
 * <p>{@link #phase()} reads the status by FIX 4.4's meaning of each
 * value, not by any one market's use of it. A status that is news about
 * the instrument rather than a change of phase, such as an imbalance or
 * a price indication, has the phase {@link Phase#INFORMATION}. Where the
 * market sends {@code TradingSessionSubID}, its values as later FIX
 * versions enumerate them tell continuous trading outside the regular
 * session ({@link Phase#EXTENDED}: 1, pre-trading, and 5, post-trading)
 * and an opening call from a closing one ({@link #saysOpening()}, 2,
 * and {@link #saysClosing()}, 4) or an intraday one ({@link
 * #saysIntradayAuction()}, 6).
 *
 * @param deliveredAt           simulated time the event was enqueued
 * @param instrument            the instrument's symbol
 * @param securityTradingStatus the value of tag 326, or 0 if absent
 * @param tradingSessionSubId   tag 625, if the market sent it
 */
public record TradingStatusEvent(
        long deliveredAt,
        String instrument,
        int securityTradingStatus,
        @Nullable String tradingSessionSubId
) implements Event {

    /** TradingSessionSubID's pre-trading. */
    public static final String PRE_TRADING = "1";
    /** TradingSessionSubID's opening or opening auction. */
    public static final String OPENING = "2";
    /** TradingSessionSubID's intraday auction, as after a halt. */
    public static final String INTRADAY_AUCTION = "6";
    /** TradingSessionSubID's closing or closing auction. */
    public static final String CLOSING = "4";
    /** TradingSessionSubID's post-trading. */
    public static final String POST_TRADING = "5";

    /**
     * Checks the instrument is present.
     *
     * @param deliveredAt           simulated time the event was enqueued
     * @param instrument            the instrument's symbol
     * @param securityTradingStatus the value of tag 326, or 0 if absent
     * @param tradingSessionSubId   tag 625, if the market sent it
     */
    public TradingStatusEvent {
        Objects.requireNonNull(instrument, "instrument");
    }

    @Override
    public boolean isMustDeliver() {
        return true;
    }

    /**
     * The phase the status puts the instrument in, by FIX 4.4's meaning
     * of tag 326, and continuous trading in a pre- or post-trading
     * session as {@link Phase#EXTENDED}.
     *
     * @return the phase
     */
    public Phase phase() {
        return switch (securityTradingStatus) {
            // Resume, ready to trade (start of session), fast market.
            case 3, 17, 23 -> PRE_TRADING.equals(tradingSessionSubId) || POST_TRADING.equals(tradingSessionSubId)
                    ? Phase.EXTENDED : Phase.TRADING;
            // Opening delay, ITS pre-opening, pre-open, opening rotation.
            case 1, 14, 21, 22 -> Phase.CALL;
            case 2 -> Phase.HALTED;
            // No open or no resume, not available for trading (end of session), not traded on this market.
            case 4, 18, 19 -> Phase.CLOSED;
            // Price, range and imbalance indications, trade dissemination time.
            case 5, 6, 7, 8, 9, 10, 12, 13, 15, 16 -> Phase.INFORMATION;
            default -> Phase.UNKNOWN;
        };
    }

    /**
     * Whether the market said, by {@code TradingSessionSubID} 4, that this is the closing session.
     *
     * @return true if tag 625 is 4
     */
    public boolean saysClosing() {
        return CLOSING.equals(tradingSessionSubId);
    }

    /**
     * Whether the market said, by {@code TradingSessionSubID} 6, that this is an intraday auction.
     *
     * @return true if tag 625 is 6
     */
    public boolean saysIntradayAuction() {
        return INTRADAY_AUCTION.equals(tradingSessionSubId);
    }

    /**
     * Whether the market said, by {@code TradingSessionSubID} 2, that this is the opening session.
     *
     * @return true if tag 625 is 2
     */
    public boolean saysOpening() {
        return OPENING.equals(tradingSessionSubId);
    }

    /** An instrument's trading phase, as an agent acts on it. */
    public enum Phase {
        /** Continuous trading: orders match as they arrive. */
        TRADING,
        /** Continuous trading outside the regular session: pre-market or after-hours. */
        EXTENDED,
        /** A call: orders are taken and rest for an auction, or for the open; nothing matches until then. */
        CALL,
        /** Trading is halted. */
        HALTED,
        /** The instrument does not trade now: the session has ended, or not begun. */
        CLOSED,
        /** News about the instrument, not a change of phase. */
        INFORMATION,
        /** A value FIX 4.4 does not define, or 326 absent (20, Unknown or invalid, among them). */
        UNKNOWN
    }
}
