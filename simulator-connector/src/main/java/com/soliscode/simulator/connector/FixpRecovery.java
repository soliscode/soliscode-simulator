/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The numbering of the market's Recoverable flow on one FIXP session
 * (F-003 R-33, design "Receiving"): which number each message takes, which
 * are delivered, held past a gap or dropped as duplicates, which gaps are
 * asked for again and when, and when the market's finish may be answered.
 *
 * <p>What lasts is the session's, for the life of its id: the last number
 * delivered (every number up to it delivered or given up), the messages
 * held, the gaps still open (oldest first), the numbers given up above the
 * watermark, the lowest number ever given up, and a halved batch. What a
 * connection has in flight is dropped when it closes: the live cursor, the
 * batch being retransmitted, and the one outstanding request. One rule
 * delivers: a message goes to the agent only when every lower number has
 * been delivered or given up, whatever brought it.
 *
 * <p>Used by the session's I/O thread alone; it takes no lock.
 */
final class FixpRecovery {

    /** The most gaps open at once; past it the oldest is given up. */
    static final int MAX_GAPS = 16;

    /** The most bytes held past gaps; past it the oldest gap is given up. */
    static final long MAX_HELD_BYTES = 1L << 20;

    /** How many requests of a range may end without its messages before it is given up. */
    static final int ATTEMPTS = 2;

    /** {@code RetransmitRejectCode.RequestLimitExceeded}. */
    static final int REQUEST_LIMIT_EXCEEDED = 2;

    private static final Logger LOG = LoggerFactory.getLogger(FixpRecovery.class);

    private final String name;
    private final FixpCounters counters;
    private final long timeoutNanos;
    private final long configuredBatch;
    private final Sink sink;

    private long delivered;
    private long highest;
    private final TreeMap<Long, byte[]> held = new TreeMap<>();
    private long heldBytes;
    private final List<Range> gaps = new ArrayList<>();
    private final List<Range> skips = new ArrayList<>();
    private long lowestGivenUp = Long.MAX_VALUE;
    private long batchLimit;
    private long refusedFrom = -1L;
    private long refusedCount = -1L;
    private int refusals;
    private boolean finishing;
    private long finishLast;
    private boolean finishedReceivingSent;
    private boolean finishFailed;

    private boolean requestsAllowed;
    private long live;
    private boolean liveKnown;
    private boolean batchActive;
    private boolean batchMatching;
    private long batchCursor;
    private long batchRemaining;
    private long batchDeadline;
    private boolean requestOutstanding;
    private long requestTimestamp;
    private long requestFrom;
    private long requestCount;
    private long requestDeadline;

    FixpRecovery(final String nameArg, final FixpCounters countersArg, final long timeoutNanosArg,
                 final long batchArg, final Sink sinkArg) {
        this.name = nameArg;
        this.counters = countersArg;
        this.timeoutNanos = timeoutNanosArg;
        this.configuredBatch = batchArg;
        this.batchLimit = batchArg;
        this.sink = sinkArg;
    }

    // ---- The session's numbers -------------------------------------------

    /**
     * The market acknowledged an establishment and gives its next number.
     * At a run's first establishment the numbering starts there and asks
     * for nothing; otherwise it is measured against the highest number
     * known, and one below it is a sequence error.
     *
     * @return false if it was a sequence error, which has ended the connection
     */
    boolean onEstablished(final long nextSeqNo, final boolean firstOfRun) {
        if (firstOfRun) {
            final long skipped = nextSeqNo - 1L - delivered;
            delivered = nextSeqNo - 1L;
            highest = delivered;
            if (skipped > 0L) {
                LOG.info("FIXP session {}: the market's numbering starts at {}; the {} it held for the session "
                        + "before this run are not asked for", name, nextSeqNo, skipped);
                counters.countSkippedAtStart(skipped);
            }
        } else if (!advanceTo(nextSeqNo, "EstablishmentAck")) {
            return false;
        }
        live = nextSeqNo;
        liveKnown = true;
        return true;
    }

    /** The market's {@code Sequence}: it ends a batch, and sets the next live number. */
    void onSequence(final long nextSeqNo) {
        if (batchActive) {
            endBatch("a Sequence");
        }
        if (!advanceTo(nextSeqNo, "Sequence")) {
            return;
        }
        live = nextSeqNo;
        liveKnown = true;
        requestNext();
    }

    /** The market's {@code Retransmission}: the next {@code count} numbered messages are its batch. */
    void onRetransmission(final long timestamp, final long fromSeqNo, final long count, final long now) {
        if (batchActive) {
            endBatch("a Retransmission");
        }
        liveKnown = true;
        boolean matching = requestOutstanding && timestamp == requestTimestamp;
        if (matching && (fromSeqNo < requestFrom || fromSeqNo + count > requestFrom + requestCount)) {
            LOG.error("FIXP session {}: the Retransmission of {} from {} is outside the {} from {} asked for; "
                    + "taken as a stale one", name, count, fromSeqNo, requestCount, requestFrom);
            matching = false;
        } else if (!matching && !overlapsGap(fromSeqNo, count)) {
            LOG.warn("FIXP session {}: a stale Retransmission of {} from {} answers no request outstanding "
                    + "and lies outside every open gap", name, count, fromSeqNo);
        }
        batchActive = true;
        batchMatching = matching;
        batchCursor = fromSeqNo;
        batchRemaining = count;
        batchDeadline = now + timeoutNanos;
        if (count == 0L) {
            onEmptyBatch();
        }
    }

    /** The market's {@code RetransmitReject}: a stale one is ignored; a matching one ends the request. */
    void onRetransmitReject(final long timestamp, final int code, final String reason) {
        if (!requestOutstanding || timestamp != requestTimestamp) {
            LOG.warn("FIXP session {}: a stale RetransmitReject (code {}, {}) answers no request outstanding; "
                    + "ignored", name, code, reason);
            return;
        }
        if (batchActive) {
            endBatch("a RetransmitReject");
        }
        // A matching reject leaves sequenced mode whether or not a batch had begun (FIXP 1.1 §7.3.1.1).
        liveKnown = false;
        requestOutstanding = false;
        final long from = requestFrom;
        final long count = requestCount;
        if (code == REQUEST_LIMIT_EXCEEDED) {
            onLimitExceeded(from, count, reason);
        } else {
            giveUp(from, from + count - 1L, "the market refused to send them again (code " + code + ", "
                    + reason + ")");
        }
        requestNext();
    }

    /**
     * A numbered message: an application message, {@code Applied} or {@code NotApplied}. It takes the
     * batch's next number, or the live flow's, and is delivered, held or dropped.
     *
     * @param buffer the frame's buffer
     * @param offset where its SBE header starts
     * @param length its bytes from there
     */
    void onNumbered(final DirectBuffer buffer, final int offset, final int length) {
        final long number;
        if (batchActive) {
            number = batchCursor++;
            batchRemaining--;
        } else if (liveKnown) {
            number = live++;
        } else {
            LOG.warn("FIXP session {}: a numbered message arrived outside any sequence; dropped", name);
            counters.countDecodeFailure();
            return;
        }
        accept(number, buffer, offset, length);
        if (batchActive && batchRemaining == 0L) {
            completeBatch();
        }
    }

    /**
     * The market's {@code FinishedSending}: what is missing through its last number is asked for, and the
     * finish is answered once every number through it is delivered. A repeat, the finishing market's
     * heartbeat, is answered again once the answer has gone.
     *
     * @param lastSeqNo its {@code LastSeqNo}, or -1 for none
     */
    void onFinishedSending(final long lastSeqNo) {
        if (finishing) {
            if (finishedReceivingSent && !finishFailed) {
                sink.finishedReceiving();
            }
            return;
        }
        finishing = true;
        finishLast = lastSeqNo < 0L ? highest : lastSeqNo;
        if (batchActive) {
            endBatch("a FinishedSending");
            liveKnown = false;
        }
        if (finishLast > highest) {
            openGap(highest + 1L, finishLast);
        }
        if (lowestGivenUp <= finishLast) {
            failFinish();
            return;
        }
        checkFinish();
        requestNext();
    }

    /** Gives every open gap up and delivers what was held, then starts from nothing: a new session id. */
    void reset() {
        finishing = false;
        while (!gaps.isEmpty()) {
            final Range oldest = gaps.get(0);
            giveUp(oldest.from, oldest.to, "a new FIXP session was negotiated");
        }
        delivered = 0L;
        highest = 0L;
        held.clear();
        heldBytes = 0L;
        skips.clear();
        lowestGivenUp = Long.MAX_VALUE;
        batchLimit = configuredBatch;
        refusals = 0;
        finishedReceivingSent = false;
        finishFailed = false;
        onConnectionClosed();
    }

    // ---- The connection's ---------------------------------------------------

    /** The connection is established: requests may go out on it. */
    void allowRequests() {
        requestsAllowed = true;
        requestNext();
    }

    /** The connection closed: what it had in flight is dropped; the session's numbers stay. */
    void onConnectionClosed() {
        requestsAllowed = false;
        liveKnown = false;
        batchActive = false;
        requestOutstanding = false;
    }

    /**
     * The timers: a request unanswered, or a batch stalled, past the timeout ends the connection, and a
     * range whose second attempt ends so is given up.
     *
     * @param now             the time now, in {@link System#nanoTime()}'s units
     * @param requestFlushed  whether the outstanding request's last byte has reached the socket
     */
    void onTick(final long now, final boolean requestFlushed) {
        if (requestOutstanding && requestDeadline == 0L && requestFlushed) {
            requestDeadline = now + timeoutNanos;
        }
        if (batchActive && now - batchDeadline >= 0L) {
            stall(batchCursor, batchCursor + batchRemaining - 1L, batchMatching, "the retransmitted batch "
                    + "stopped with " + batchRemaining + " still to come");
            return;
        }
        // Unless its own batch is coming, the request's deadline holds: stale batches do not keep it outstanding.
        final boolean ownBatchComing = batchActive && batchMatching;
        if (!ownBatchComing && requestOutstanding && requestDeadline != 0L && now - requestDeadline >= 0L) {
            stall(requestFrom, requestFrom + requestCount - 1L, true, "no Retransmission answered the request");
        }
    }

    /**
     * Whether a request is outstanding and its deadline has not yet started.
     *
     * @return true while it waits for its last byte to reach the socket
     */
    boolean awaitingRequestFlush() {
        return requestOutstanding && requestDeadline == 0L;
    }

    /**
     * Whether every gap is filled or given up.
     *
     * @return true if none is open
     */
    boolean isRecovered() {
        return gaps.isEmpty();
    }

    /**
     * Whether the market has begun its finish.
     *
     * @return true after its first {@code FinishedSending}
     */
    boolean isFinishing() {
        return finishing;
    }

    /**
     * Whether the market's finish has been answered with {@code FinishedReceiving}.
     *
     * @return true once it has
     */
    boolean finishAnswered() {
        return finishedReceivingSent;
    }

    long delivered() {
        return delivered;
    }

    long highestKnown() {
        return highest;
    }

    long heldCount() {
        return held.size();
    }

    int gapCount() {
        return gaps.size();
    }

    long batchLimit() {
        return batchLimit;
    }

    long requestTimestamp() {
        return requestTimestamp;
    }

    // ---- Internals ----------------------------------------------------------

    /** Opens the gap a next number past the highest known shows; refuses one below it. */
    private boolean advanceTo(final long next, final String what) {
        final long expected = highest + 1L;
        if (next < expected) {
            LOG.error("FIXP session {}: {} gives next {}, below {}: a sequence error; ending the connection",
                    name, what, next, expected);
            counters.countSequenceError();
            sink.terminate("Sequence error: next " + next + " below " + expected);
            return false;
        }
        if (next > expected) {
            openGap(expected, next - 1L);
        }
        return true;
    }

    private void accept(final long number, final DirectBuffer buffer, final int offset, final int length) {
        if (number <= delivered || held.containsKey(number) || inSkips(number)) {
            LOG.debug("FIXP session {}: message {} taken in already; dropped", name, number);
            counters.countDuplicate();
            return;
        }
        if (number > highest + 1L) {
            openGap(highest + 1L, number - 1L);
        }
        highest = Math.max(highest, number);
        fill(number);
        if (number == delivered + 1L) {
            delivered = number;
            sink.deliver(number, buffer, offset, length);
            advance();
            return;
        }
        final byte[] copy = new byte[length];
        buffer.getBytes(offset, copy);
        held.put(number, copy);
        heldBytes += length;
        if (heldBytes > MAX_HELD_BYTES && !gaps.isEmpty()) {
            final Range oldest = gaps.get(0);
            giveUp(oldest.from, oldest.to, "the hold buffer is full");
        }
    }

    /** Delivers what is held, and passes what is given up, as far as the next missing number. */
    private void advance() {
        while (true) {
            final long next = delivered + 1L;
            if (!skips.isEmpty() && skips.get(0).from == next) {
                delivered = skips.remove(0).to;
                continue;
            }
            final Map.Entry<Long, byte[]> first = held.firstEntry();
            if (first == null || first.getKey() != next) {
                break;
            }
            held.remove(next);
            final byte[] message = first.getValue();
            heldBytes -= message.length;
            delivered = next;
            sink.deliver(next, new UnsafeBuffer(message), 0, message.length);
        }
        checkFinish();
    }

    private void openGap(final long from, final long to) {
        gaps.add(new Range(from, to));
        highest = Math.max(highest, to);
        LOG.info("FIXP session {}: numbers {} to {} missing; asking for them", name, from, to);
        while (gaps.size() > MAX_GAPS) {
            final Range oldest = gaps.get(0);
            giveUp(oldest.from, oldest.to, "more than " + MAX_GAPS + " gaps open");
        }
    }

    /** A number arrived: it is no longer missing. */
    private void fill(final long number) {
        for (int i = 0; i < gaps.size(); i++) {
            final Range gap = gaps.get(i);
            if (number >= gap.from && number <= gap.to) {
                cut(i, number, number);
                return;
            }
        }
    }

    /** Gives up what is still missing of {@code [from, to]}: logged, counted, and passed over. */
    private void giveUp(final long from, final long to, final String why) {
        long lost = 0L;
        long firstLost = Long.MAX_VALUE;
        for (int i = 0; i < gaps.size(); i++) {
            final Range gap = gaps.get(i);
            final long a = Math.max(from, gap.from);
            final long b = Math.min(to, gap.to);
            if (a <= b) {
                lost += b - a + 1L;
                firstLost = Math.min(firstLost, a);
                addSkip(a, b);
                i += cut(i, a, b);
            }
        }
        if (lost == 0L) {
            return;
        }
        LOG.error("FIXP session {}: numbers {} to {} given up ({} lost): {}", name, from, to, lost, why);
        counters.countUnrecovered(lost);
        lowestGivenUp = Math.min(lowestGivenUp, firstLost);
        if (!gaps.isEmpty()) {
            gaps.get(0).failures = 0;
        }
        if (finishing && lowestGivenUp <= finishLast) {
            failFinish();
        }
        advance();
    }

    /**
     * Removes {@code [a, b]}, within it, from the gap at {@code index}, splitting it if need be.
     *
     * @return how far the index moved: -1 if the gap went, 1 if it was split, else 0
     */
    private int cut(final int index, final long a, final long b) {
        final Range gap = gaps.get(index);
        if (a == gap.from && b == gap.to) {
            gaps.remove(index);
            return -1;
        }
        if (a == gap.from) {
            gap.from = b + 1L;
            return 0;
        }
        if (b == gap.to) {
            gap.to = a - 1L;
            return 0;
        }
        final Range after = new Range(b + 1L, gap.to);
        after.failures = gap.failures;
        gap.to = a - 1L;
        gaps.add(index + 1, after);
        return 1;
    }

    private void addSkip(final long a, final long b) {
        int at = 0;
        while (at < skips.size() && skips.get(at).from < a) {
            at++;
        }
        skips.add(at, new Range(a, b));
    }

    private boolean inSkips(final long number) {
        for (final Range skip : skips) {
            if (number >= skip.from && number <= skip.to) {
                return true;
            }
        }
        return false;
    }

    private boolean overlapsGap(final long from, final long count) {
        for (final Range gap : gaps) {
            if (from <= gap.to && from + count - 1L >= gap.from) {
                return true;
            }
        }
        return false;
    }

    private void onLimitExceeded(final long from, final long count, final String reason) {
        if (from == refusedFrom && count == refusedCount) {
            refusals++;
        } else {
            refusedFrom = from;
            refusedCount = count;
            refusals = 1;
        }
        if (refusals < ATTEMPTS) {
            LOG.warn("FIXP session {}: the request of {} from {} was over the market's limit ({}); asking again",
                    name, count, from, reason);
            return;
        }
        refusals = 0;
        refusedCount = -1L;
        if (count > 1L) {
            batchLimit = count / 2L;
            LOG.warn("FIXP session {}: the request of {} from {} was over the market's limit twice; asking for {} "
                    + "at a time", name, count, from, batchLimit);
            return;
        }
        giveUp(from, from, "a request for it alone was over the market's limit twice");
    }

    /** Sends the request for the oldest gap, if none is outstanding and no batch is coming. */
    private void requestNext() {
        if (!requestsAllowed || requestOutstanding || batchActive || gaps.isEmpty()) {
            return;
        }
        final Range oldest = gaps.get(0);
        final long count = Math.min(oldest.to - oldest.from + 1L, batchLimit);
        final long timestamp = sink.request(oldest.from, count);
        if (timestamp < 0L || !requestsAllowed) {
            return;
        }
        requestOutstanding = true;
        requestTimestamp = timestamp;
        requestFrom = oldest.from;
        requestCount = count;
        requestDeadline = 0L;
    }

    /**
     * A {@code Retransmission} of no messages. A matching one is a failed attempt of the oldest gap, as a
     * stall is: asked again, and given up on its second; it does not end the connection, which brought
     * an answer.
     */
    private void onEmptyBatch() {
        batchActive = false;
        if (!batchMatching) {
            requestNext();
            return;
        }
        requestOutstanding = false;
        if (!gaps.isEmpty()) {
            final Range oldest = gaps.get(0);
            oldest.failures++;
            if (oldest.failures >= ATTEMPTS) {
                giveUp(requestFrom, requestFrom + requestCount - 1L,
                        "the market answered its request with no messages, on its last attempt");
            }
        }
        requestNext();
    }

    private void completeBatch() {
        batchActive = false;
        if (batchMatching) {
            requestOutstanding = false;
        }
        requestNext();
    }

    /** A batch ended before its count came: what it did not bring stays missing. */
    private void endBatch(final String by) {
        LOG.warn("FIXP session {}: a retransmitted batch was ended by {} with {} of it still to come", name, by,
                batchRemaining);
        batchActive = false;
        if (batchMatching) {
            requestOutstanding = false;
        }
    }

    /**
     * A request or a batch ran out of time: the connection ends, and a range on its last attempt is lost.
     * Only the outstanding request's own batch, or the request itself, is an attempt of the oldest gap: a
     * stale batch asked for nothing now missing, so it charges nothing.
     */
    private void stall(final long from, final long to, final boolean requested, final String why) {
        if (requested && !gaps.isEmpty()) {
            final Range oldest = gaps.get(0);
            oldest.failures++;
            if (oldest.failures >= ATTEMPTS) {
                giveUp(from, to, why + ", on its last attempt");
            }
        }
        LOG.warn("FIXP session {}: {} within {} ms; ending the connection to ask again", name, why,
                timeoutNanos / 1_000_000L);
        sink.terminate("Retransmission incomplete");
    }

    private void checkFinish() {
        if (finishing && !finishedReceivingSent && !finishFailed && delivered >= finishLast) {
            finishedReceivingSent = true;
            sink.finishedReceiving();
        }
    }

    private void failFinish() {
        if (finishFailed) {
            return;
        }
        finishFailed = true;
        LOG.error("FIXP session {}: the market's finish through {} cannot end cleanly: numbers up to it were "
                + "given up; no FinishedReceiving", name, finishLast);
        counters.countFinishFailed();
        sink.finishFailed();
    }

    /** What the recovery asks of its session. */
    interface Sink {

        /** Hands one numbered message, in order, to the application. */
        void deliver(long number, DirectBuffer buffer, int offset, int length);

        /** Sends a {@code RetransmitRequest}; returns its timestamp, or -1 if it could not be sent. */
        long request(long fromSeqNo, long count);

        /** Ends the connection: {@code Terminate} (UnspecifiedError) with the reason, then the close. */
        void terminate(String reason);

        /** Sends {@code FinishedReceiving}: everything through the market's last number is delivered. */
        void finishedReceiving();

        /** The market's finish cannot end cleanly: a range through its last number is lost. */
        void finishFailed();
    }

    /** A range of numbers, inclusive, and how many of its attempts have ended without it. */
    private static final class Range {
        private long from;
        private long to;
        private int failures;

        private Range(final long fromArg, final long toArg) {
            this.from = fromArg;
            this.to = toArg;
        }
    }
}
