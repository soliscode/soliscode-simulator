/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

/**
 * The highest {@code MsgSeqNum} of an application message the market has
 * sent on one session name that has been taken in, kept across the
 * session's reconnects (T-0082).
 * A reconnect logs on expecting the number after it, so the market
 * resends whatever it sent after that while the session was down, and
 * a resent message at or below it, marked {@code PossDupFlag=Y}, was
 * taken in before and is not delivered again.
 *
 * <p>Written by the library's poll thread as messages arrive, and read
 * by the reconnect, on the timer thread, once the session is down.
 */
final class InboundSequence {

    private volatile int lastTaken;

    /**
     * Whether a message is to be taken in, noting its number if it is.
     * One resent ({@code possDup}) at or below the last number taken is
     * not. One not resent always is, even below it: the market has
     * started its numbers again, as at an end of day, and the count
     * starts again from it.
     *
     * @param msgSeqNum the message's {@code MsgSeqNum}
     * @param possDup   whether it carries {@code PossDupFlag=Y}
     * @return {@code true} if the message is new
     */
    boolean take(final int msgSeqNum, final boolean possDup) {
        if (possDup && msgSeqNum <= lastTaken) {
            return false;
        }
        lastTaken = msgSeqNum;
        return true;
    }

    /** The highest number taken in, or 0 if none has been. */
    int lastTaken() {
        return lastTaken;
    }
}
