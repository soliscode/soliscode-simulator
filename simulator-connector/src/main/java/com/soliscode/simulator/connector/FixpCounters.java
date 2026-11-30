/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

import java.util.concurrent.atomic.LongAdder;

/**
 * What the FIXP session layer of one bootstrap has counted, over all its
 * sessions (F-003 R-33). Duplicates, decode failures and off-tick prices
 * are not here: they go to the bootstrap's own counts, which FIX's
 * sessions use ({@link ArtioConnectorBootstrap#inboundDuplicates} and its
 * neighbours). Safe to read from any thread.
 */
public final class FixpCounters {

    private final LongAdder negotiations = new LongAdder();
    private final LongAdder establishments = new LongAdder();
    private final LongAdder applied = new LongAdder();
    private final LongAdder notApplied = new LongAdder();
    private final LongAdder unrecovered = new LongAdder();
    private final LongAdder sequenceErrors = new LongAdder();
    private final LongAdder frameErrors = new LongAdder();
    private final LongAdder numberMismatches = new LongAdder();
    private final LongAdder skippedAtStart = new LongAdder();
    private final LongAdder finishFailed = new LongAdder();
    private final Runnable onDuplicate;
    private final Runnable onDecodeFailure;
    private final PriceGrid.OffTickListener offTick;

    FixpCounters(final Runnable onDuplicateArg, final Runnable onDecodeFailureArg,
                 final PriceGrid.OffTickListener offTickArg) {
        this.onDuplicate = onDuplicateArg;
        this.onDecodeFailure = onDecodeFailureArg;
        this.offTick = offTickArg;
    }

    /**
     * FIXP sessions negotiated: the run's first of each session name, and each renegotiation.
     *
     * @return the count
     */
    public long negotiations() {
        return negotiations.sum();
    }

    /**
     * Establishments the market acknowledged, of new sessions and of sessions re-established.
     *
     * @return the count
     */
    public long establishments() {
        return establishments.sum();
    }

    /**
     * {@code Applied} messages taken in.
     *
     * @return the count
     */
    public long applied() {
        return applied.sum();
    }

    /**
     * {@code NotApplied} messages taken in: numbers the market says it never received.
     *
     * @return the count
     */
    public long notApplied() {
        return notApplied.sum();
    }

    /**
     * The market's numbers given up: never retransmitted, so never delivered.
     *
     * @return the count of numbers
     */
    public long unrecovered() {
        return unrecovered.sum();
    }

    /**
     * Next numbers below the highest known, outside a retransmission: each ended its connection.
     *
     * @return the count
     */
    public long sequenceErrors() {
        return sequenceErrors.sum();
    }

    /**
     * Frames that could not be read: each ended its connection.
     *
     * @return the count
     */
    public long frameErrors() {
        return frameErrors.sum();
    }

    /**
     * Application messages whose own {@code seqNum} was not their implicit number.
     *
     * @return the count
     */
    public long numberMismatches() {
        return numberMismatches.sum();
    }

    /**
     * Numbers a run's first establishment of a session skipped: what the market held for its name.
     *
     * @return the count of numbers
     */
    public long skippedAtStart() {
        return skippedAtStart.sum();
    }

    /**
     * Finishes the market started that could not end cleanly, a range through its last number lost.
     *
     * @return the count
     */
    public long finishFailed() {
        return finishFailed.sum();
    }

    void countNegotiation() {
        negotiations.increment();
    }

    void countEstablishment() {
        establishments.increment();
    }

    void countApplied() {
        applied.increment();
    }

    void countNotApplied() {
        notApplied.increment();
    }

    void countUnrecovered(final long numbers) {
        unrecovered.add(numbers);
    }

    void countSequenceError() {
        sequenceErrors.increment();
    }

    void countFrameError() {
        frameErrors.increment();
    }

    void countNumberMismatch() {
        numberMismatches.increment();
    }

    void countSkippedAtStart(final long numbers) {
        skippedAtStart.add(numbers);
    }

    void countFinishFailed() {
        finishFailed.increment();
    }

    void countDuplicate() {
        onDuplicate.run();
    }

    void countDecodeFailure() {
        onDecodeFailure.run();
    }

    PriceGrid.OffTickListener offTick() {
        return offTick;
    }
}
