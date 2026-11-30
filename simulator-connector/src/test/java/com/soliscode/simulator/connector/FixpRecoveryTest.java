/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.LongStream;

import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * F-003 R-33, AC-82: the numbering of the market's Recoverable flow,
 * gaps, one request at a time and its timeout, answers matched by their
 * timestamps, holding, giving up, and the market's finish, on {@link
 * FixpRecovery} alone with a sink that records what it is asked to do.
 * Each message carries the number the market gave it, so that what is
 * delivered can be checked against the number it was delivered as.
 */
final class FixpRecoveryTest {

    private static final long TIMEOUT = 1_000L;
    private static final int RETRANSMIT_REJECT_OUT_OF_RANGE = 0;

    private final AtomicLong duplicates = new AtomicLong();
    private final AtomicLong decodeFailures = new AtomicLong();
    private final FixpCounters counters = new FixpCounters(duplicates::incrementAndGet,
            decodeFailures::incrementAndGet, PriceGrid.OffTickListener.IGNORE);
    private Sink sink;
    private FixpRecovery recovery;

    @BeforeEach
    void setUp() {
        sink = new Sink();
        recovery = new FixpRecovery("AGENT.OE", counters, TIMEOUT, 1_000L, sink);
    }

    @Test
    void aRunsFirstEstablishmentStartsAtTheMarketsNextNumberAndAsksForNothing() {
        assertThat(recovery.onEstablished(2006L, true)).isTrue();
        recovery.allowRequests();

        live(2006L);

        assertThat(sink.requests).isEmpty();
        assertThat(counters.skippedAtStart()).isEqualTo(2005L);
        assertThat(sink.delivered).containsExactly(2006L);
        assertThat(recovery.isRecovered()).isTrue();
    }

    @Test
    void aGapOfMoreThanOneBatchWithLiveMessagesHeldDeliversEachOnceInOrder() {
        establishFirst(1L);
        live(1L, 5L);
        recovery.onConnectionClosed();

        assertThat(recovery.onEstablished(2006L, false)).isTrue();
        recovery.allowRequests();
        assertThat(sink.requests).containsExactly(new long[] {6L, 1_000L});
        live(2006L, 2010L);
        assertThat(recovery.heldCount()).isEqualTo(5L);

        recovery.onRetransmission(sink.lastTimestamp(), 6L, 1_000L, 0L);
        numbered(6L, 1005L);
        assertThat(sink.requests).hasSize(2);
        assertThat(sink.requests.get(1)).containsExactly(1006L, 1_000L);
        recovery.onRetransmission(sink.lastTimestamp(), 1006L, 1_000L, 0L);
        numbered(1006L, 2005L);
        recovery.onSequence(2011L);

        assertThat(sink.delivered).containsExactlyElementsOf(range(1L, 2010L));
        assertThat(sink.payloads).containsExactlyElementsOf(range(1L, 2010L));
        assertThat(sink.requests).hasSize(2);
        assertThat(recovery.isRecovered()).isTrue();
        assertThat(duplicates).hasValue(0L);
    }

    @Test
    void onlyOneRequestIsOutstandingAndTheNextGoesWhenItsBatchIsComplete() {
        establishFirst(1L);
        recovery.onSequence(11L);
        assertThat(sink.requests).hasSize(1);

        recovery.onSequence(21L);
        assertThat(sink.requests).as("no second request while one is outstanding").hasSize(1);

        recovery.onRetransmission(sink.lastTimestamp(), 1L, 10L, 0L);
        numbered(1L, 9L);
        assertThat(sink.requests).hasSize(1);
        numbered(10L, 10L);
        assertThat(sink.requests).hasSize(2);
        assertThat(sink.requests.get(1)).containsExactly(11L, 10L);
    }

    @Test
    void aStaleRetransmissionIsConsumedWithoutAdvancingTheRequest() {
        establishFirst(1L);
        recovery.onSequence(11L);
        final long asked = sink.lastTimestamp();

        recovery.onRetransmission(asked - 1L, 1L, 3L, 0L);
        numbered(1L, 3L);
        assertThat(sink.delivered).containsExactly(1L, 2L, 3L);
        assertThat(sink.requests).as("the stale batch completes no request").hasSize(1);

        recovery.onRetransmission(asked, 1L, 10L, 0L);
        numbered(1L, 10L);

        assertThat(sink.delivered).containsExactlyElementsOf(range(1L, 10L));
        assertThat(duplicates).hasValue(3L);
        assertThat(recovery.isRecovered()).isTrue();
    }

    @Test
    void aRetransmissionOutsideTheRangeAskedForIsTakenAsAStaleOne() {
        establishFirst(1L);
        recovery.onSequence(11L);
        final long asked = sink.lastTimestamp();

        recovery.onRetransmission(asked, 5L, 20L, 0L);
        numbered(5L, 7L);

        assertThat(sink.delivered).isEmpty();
        assertThat(recovery.heldCount()).isEqualTo(3L);
        recovery.onRetransmission(asked, 1L, 10L, 0L);
        numbered(1L, 10L);
        assertThat(sink.delivered).containsExactlyElementsOf(range(1L, 10L));
    }

    @Test
    void aStaleRetransmissionOutsideEveryGapIsTakenAsDuplicates() {
        establishFirst(1L);
        live(1L, 3L);

        recovery.onRetransmission(99L, 1L, 2L, 0L);
        numbered(1L, 2L);

        assertThat(duplicates).hasValue(2L);
        live(4L);
        assertThat(sink.delivered).containsExactly(1L, 2L, 3L, 4L);
    }

    @Test
    void aBatchShorterThanAskedCompletesOnItsCountDuringTheMarketsFinish() {
        establishFirst(1L);
        live(1L, 2L);

        recovery.onFinishedSending(12L);
        assertThat(sink.requests).containsExactly(new long[] {3L, 10L});
        recovery.onRetransmission(sink.lastTimestamp(), 3L, 4L, 0L);
        numbered(3L, 6L);

        assertThat(sink.requests).as("the short batch completed on its count, with nothing after it").hasSize(2);
        assertThat(sink.requests.get(1)).containsExactly(7L, 6L);
        assertThat(sink.finishedReceiving).isZero();
        recovery.onRetransmission(sink.lastTimestamp(), 7L, 6L, 0L);
        numbered(7L, 12L);
        assertThat(sink.finishedReceiving).isEqualTo(1);
        assertThat(sink.delivered).containsExactlyElementsOf(range(1L, 12L));
    }

    @Test
    void aDropHalfwayThroughAReplayIsAskedForAgainAfterTheReEstablishment() {
        establishFirst(1L);
        recovery.onSequence(101L);
        recovery.onRetransmission(sink.lastTimestamp(), 1L, 100L, 0L);
        numbered(1L, 50L);

        recovery.onConnectionClosed();
        assertThat(recovery.onEstablished(101L, false)).isTrue();
        recovery.allowRequests();

        assertThat(sink.requests.get(1)).containsExactly(51L, 50L);
        live(101L);
        recovery.onRetransmission(sink.lastTimestamp(), 51L, 50L, 0L);
        numbered(51L, 100L);
        assertThat(sink.delivered).containsExactlyElementsOf(range(1L, 101L));
        assertThat(duplicates).hasValue(0L);
    }

    @Test
    void aStaleBatchStartingAfterTheFirstMissingNumberIsHeldUntilItIsResolved() {
        establishFirst(1L);
        recovery.onSequence(21L);
        final long asked = sink.lastTimestamp();

        recovery.onRetransmission(asked + 50L, 10L, 5L, 0L);
        numbered(10L, 14L);
        assertThat(sink.delivered).isEmpty();
        assertThat(recovery.heldCount()).isEqualTo(5L);

        recovery.onRetransmission(asked, 1L, 20L, 0L);
        numbered(1L, 20L);

        assertThat(sink.delivered).containsExactlyElementsOf(range(1L, 20L));
        assertThat(sink.payloads).containsExactlyElementsOf(range(1L, 20L));
        assertThat(duplicates).hasValue(5L);
    }

    @Test
    void aBatchThatStallsEndsTheConnectionAndTheRestIsAskedForAgain() {
        establishFirst(1L);
        recovery.onSequence(11L);
        recovery.onRetransmission(sink.lastTimestamp(), 1L, 10L, 0L);
        numbered(1L, 3L);

        recovery.onTick(TIMEOUT - 1L, true);
        assertThat(sink.terminations).isEmpty();
        recovery.onTick(TIMEOUT, true);

        assertThat(sink.terminations).containsExactly("Retransmission incomplete");
        recovery.onConnectionClosed();
        assertThat(recovery.onEstablished(11L, false)).isTrue();
        recovery.allowRequests();
        assertThat(sink.requests.get(1)).containsExactly(4L, 7L);
    }

    @Test
    void aStreamOfStaleBatchesDoesNotKeepTheRequestOutstandingPastItsDeadline() {
        establishFirst(1L);
        recovery.onSequence(11L);
        recovery.onTick(0L, true);
        for (long t = 100L; t < TIMEOUT; t += 100L) {
            recovery.onRetransmission(sink.lastTimestamp() - 100L, 5L, 3L, t);
            recovery.onTick(t, true);
        }

        recovery.onRetransmission(sink.lastTimestamp() - 100L, 5L, 3L, TIMEOUT - 1L);
        recovery.onTick(TIMEOUT, true);

        assertThat(sink.terminations).as("the request's own deadline").containsExactly("Retransmission incomplete");
    }

    @Test
    void aStaleBatchThatStallsEndsTheConnectionButChargesNoAttempt() {
        establishFirst(1L);
        recovery.onSequence(11L);
        for (int attempt = 0; attempt < 3; attempt++) {
            recovery.onRetransmission(sink.lastTimestamp() - 100L, 5L, 3L, 0L);
            numbered(5L, 5L);
            recovery.onTick(TIMEOUT, false);
            recovery.onConnectionClosed();
            assertThat(recovery.onEstablished(11L, false)).isTrue();
            recovery.allowRequests();
        }

        assertThat(sink.terminations).hasSize(3).containsOnly("Retransmission incomplete");
        assertThat(counters.unrecovered()).as("nothing given up for batches nobody asked for").isZero();
        assertThat(recovery.gapCount()).isPositive();
    }

    @Test
    void aRequestUnansweredByItsDeadlineEndsTheConnectionWithNoSecondRequestOnIt() {
        establishFirst(1L);
        recovery.onSequence(11L);
        assertThat(recovery.awaitingRequestFlush()).isTrue();

        recovery.onTick(100L, false);
        recovery.onTick(5_000L, false);
        assertThat(sink.terminations).as("no deadline before the request reaches the socket").isEmpty();
        recovery.onTick(6_000L, true);
        assertThat(recovery.awaitingRequestFlush()).isFalse();
        recovery.onTick(6_000L + TIMEOUT, true);

        assertThat(sink.terminations).containsExactly("Retransmission incomplete");
        assertThat(sink.requests).hasSize(1);
    }

    @Test
    void aRangeIsGivenUpAfterItsSecondAttemptAndWhatIsHeldAfterItReleased() {
        establishFirst(1L);
        recovery.onSequence(11L);
        live(11L, 12L);

        stallOnce(0L);
        recovery.onConnectionClosed();
        assertThat(recovery.onEstablished(13L, false)).isTrue();
        recovery.allowRequests();
        stallOnce(10_000L);

        assertThat(counters.unrecovered()).isEqualTo(10L);
        assertThat(sink.delivered).containsExactly(11L, 12L);
        assertThat(recovery.isRecovered()).isTrue();
    }

    @Test
    void anUnsuccessfulFinishSendsNoFinishedReceivingAndIsCounted() {
        establishFirst(1L);
        live(1L, 2L);

        recovery.onFinishedSending(10L);
        recovery.onRetransmitReject(sink.lastTimestamp(), RETRANSMIT_REJECT_OUT_OF_RANGE, "Not retained");

        assertThat(sink.finishFailed).isEqualTo(1);
        assertThat(sink.finishedReceiving).isZero();
        assertThat(counters.finishFailed()).isEqualTo(1L);
        assertThat(counters.unrecovered()).isEqualTo(8L);
        recovery.onFinishedSending(10L);
        assertThat(sink.finishedReceiving).as("a repeat after a failed finish is not answered").isZero();
    }

    @Test
    void aFinishCoveringARangeGivenUpEarlierIsUnsuccessful() {
        establishFirst(1L);
        recovery.onSequence(6L);
        recovery.onRetransmitReject(sink.lastTimestamp(), 1, "Unknown session id");
        assertThat(counters.unrecovered()).isEqualTo(5L);
        recovery.onSequence(6L);
        live(6L);

        recovery.onFinishedSending(6L);

        assertThat(sink.finishFailed).isEqualTo(1);
        assertThat(sink.finishedReceiving).isZero();
    }

    @Test
    void aRequestOverTheLimitAtACountOfOneTwiceGivesItsNumberUp() {
        recovery = new FixpRecovery("AGENT.OE", counters, TIMEOUT, 1L, sink);
        establishFirst(1L);
        recovery.onSequence(3L);
        live(3L);

        recovery.onRetransmitReject(sink.lastTimestamp(), FixpRecovery.REQUEST_LIMIT_EXCEEDED, "Count over");
        assertThat(sink.requests).as("asked again with the same count").hasSize(2);
        assertThat(sink.requests.get(1)).containsExactly(1L, 1L);
        recovery.onRetransmitReject(sink.lastTimestamp(), FixpRecovery.REQUEST_LIMIT_EXCEEDED, "Count over");

        assertThat(counters.unrecovered()).isEqualTo(1L);
        assertThat(sink.requests.get(2)).containsExactly(2L, 1L);
        recovery.onRetransmission(sink.lastTimestamp(), 2L, 1L, 0L);
        numbered(2L, 2L);
        assertThat(sink.delivered).containsExactly(2L, 3L);
    }

    @Test
    void aCountRefusedTwiceAsOverTheLimitIsAskedForInHalves() {
        establishFirst(1L);
        recovery.onSequence(2001L);

        recovery.onRetransmitReject(sink.lastTimestamp(), FixpRecovery.REQUEST_LIMIT_EXCEEDED, "Count over");
        recovery.onRetransmitReject(sink.lastTimestamp(), FixpRecovery.REQUEST_LIMIT_EXCEEDED, "Count over");

        assertThat(sink.requests).hasSize(3);
        assertThat(sink.requests.get(2)).containsExactly(1L, 500L);
        assertThat(recovery.batchLimit()).isEqualTo(500L);
    }

    @Test
    void aStaleRejectDuringAnotherRequestsReplayIsIgnored() {
        establishFirst(1L);
        recovery.onSequence(11L);
        final long asked = sink.lastTimestamp();
        recovery.onRetransmission(asked, 1L, 10L, 0L);
        numbered(1L, 4L);

        recovery.onRetransmitReject(asked - 7L, RETRANSMIT_REJECT_OUT_OF_RANGE, "late");

        assertThat(sink.requests).hasSize(1);
        assertThat(counters.unrecovered()).isZero();
        numbered(5L, 10L);
        assertThat(sink.delivered).containsExactlyElementsOf(range(1L, 10L));
    }

    @Test
    void theMarketsFinishIsAnsweredOnceResolvedAndARepeatIsAnsweredAgainWithoutStartingOver() {
        establishFirst(1L);
        live(1L, 2L);

        recovery.onFinishedSending(5L);
        assertThat(sink.finishedReceiving).isZero();
        recovery.onFinishedSending(5L);
        assertThat(sink.requests).as("the repeat does not start the finish over").hasSize(1);
        recovery.onRetransmission(sink.lastTimestamp(), 3L, 3L, 0L);
        numbered(3L, 5L);
        assertThat(sink.finishedReceiving).isEqualTo(1);
        assertThat(recovery.finishAnswered()).isTrue();

        recovery.onFinishedSending(5L);
        assertThat(sink.finishedReceiving).isEqualTo(2);
    }

    @Test
    void aFinishWithNothingMissingIsAnsweredAtOnce() {
        establishFirst(1L);
        live(1L, 3L);

        recovery.onFinishedSending(-1L);

        assertThat(sink.finishedReceiving).isEqualTo(1);
        assertThat(recovery.isFinishing()).isTrue();
    }

    @Test
    void aMatchingRejectWithNoBatchBegunLeavesSequencedModeAndAStaleOneDoesNot() {
        establishFirst(1L);
        recovery.onSequence(3L);
        final long asked = sink.lastTimestamp();

        recovery.onRetransmitReject(asked - 1L, RETRANSMIT_REJECT_OUT_OF_RANGE, "late");
        live(3L);
        assertThat(decodeFailures).as("a stale reject leaves the live numbering").hasValue(0L);
        recovery.onRetransmitReject(asked, RETRANSMIT_REJECT_OUT_OF_RANGE, "Not retained");
        numbered(4L, 4L);

        assertThat(decodeFailures).as("dropped as unsequenced until the next Sequence").hasValue(1L);
        recovery.onSequence(4L);
        live(4L);
        assertThat(sink.delivered).containsExactly(3L, 4L);
    }

    @Test
    void aSequenceEndsABatchEarlyAndNumberingFollowsIt() {
        establishFirst(1L);
        recovery.onSequence(11L);
        recovery.onRetransmission(sink.lastTimestamp(), 1L, 10L, 0L);
        numbered(1L, 4L);

        recovery.onSequence(11L);
        live(11L);

        assertThat(sink.requests).as("what the batch did not bring is asked for again").hasSize(2);
        assertThat(sink.requests.get(1)).containsExactly(5L, 6L);
        assertThat(recovery.heldCount()).isEqualTo(1L);
    }

    @Test
    void aRetransmitRejectEndsABatchAndNumberingWaitsForTheNextSequence() {
        establishFirst(1L);
        recovery.onSequence(11L);
        final long asked = sink.lastTimestamp();
        recovery.onRetransmission(asked, 1L, 10L, 0L);
        numbered(1L, 2L);

        recovery.onRetransmitReject(asked, RETRANSMIT_REJECT_OUT_OF_RANGE, "Not retained");
        numbered(99L, 99L);

        assertThat(decodeFailures).as("a numbered message outside any sequence").hasValue(1L);
        assertThat(counters.unrecovered()).isEqualTo(8L);
        recovery.onSequence(11L);
        live(11L);
        assertThat(sink.delivered).containsExactly(1L, 2L, 11L);
    }

    @Test
    void aRetransmissionEndsABatchEarlyAndNumberingFollowsTheNewOne() {
        establishFirst(1L);
        recovery.onSequence(11L);
        final long asked = sink.lastTimestamp();
        recovery.onRetransmission(asked, 1L, 10L, 0L);
        numbered(1L, 2L);

        recovery.onRetransmission(asked, 3L, 8L, 0L);
        numbered(3L, 10L);

        assertThat(sink.delivered).containsExactlyElementsOf(range(1L, 10L));
    }

    @Test
    void aBatchOfNoMessagesIsAFailedAttemptAndTheSecondGivesTheRangeUp() {
        establishFirst(1L);
        recovery.onSequence(3L);
        live(3L);

        recovery.onRetransmission(sink.lastTimestamp(), 1L, 0L, 0L);
        assertThat(sink.requests).as("asked again after the first empty answer").hasSize(2);
        assertThat(counters.unrecovered()).isZero();
        recovery.onRetransmission(sink.lastTimestamp(), 1L, 0L, 0L);

        assertThat(counters.unrecovered()).as("given up on the second").isEqualTo(2L);
        assertThat(sink.requests).hasSize(2);
        assertThat(sink.terminations).as("the connection answered, and goes on").isEmpty();
        assertThat(sink.delivered).containsExactly(3L);
    }

    @Test
    void aStaleBatchOfNoMessagesCountsNoAttempt() {
        establishFirst(1L);
        recovery.onSequence(3L);

        recovery.onRetransmission(sink.lastTimestamp() - 1L, 1L, 0L, 0L);

        assertThat(sink.requests).hasSize(1);
        assertThat(recovery.awaitingRequestFlush()).isTrue();
    }

    @Test
    void aLowerNextNumberOnAnEstablishmentOrASequenceIsASequenceError() {
        establishFirst(1L);
        live(1L, 10L);
        recovery.onSequence(5L);

        assertThat(sink.terminations).containsExactly("Sequence error: next 5 below 11");
        assertThat(counters.sequenceErrors()).isEqualTo(1L);
        recovery.onConnectionClosed();
        assertThat(recovery.onEstablished(8L, false)).isFalse();
        assertThat(sink.terminations).hasSize(2);
        assertThat(recovery.delivered()).as("the watermark is kept").isEqualTo(10L);
        assertThat(recovery.onEstablished(11L, false)).isTrue();
        live(11L);
        assertThat(sink.delivered).containsExactlyElementsOf(range(1L, 11L));
    }

    @Test
    void aNumberTakenInAlreadyIsDroppedAndCounted() {
        establishFirst(1L);
        live(1L, 3L);

        recovery.onRetransmission(77L, 2L, 1L, 0L);
        numbered(2L, 2L);

        assertThat(duplicates).hasValue(1L);
        assertThat(sink.delivered).containsExactly(1L, 2L, 3L);
    }

    @Test
    void moreThanSixteenGapsGiveTheOldestUp() {
        establishFirst(1L);
        long next = 1L;
        for (int i = 0; i <= FixpRecovery.MAX_GAPS; i++) {
            next += 2L;
            recovery.onSequence(next);
            live(next);
            next++;
        }

        assertThat(recovery.gapCount()).isEqualTo(FixpRecovery.MAX_GAPS);
        assertThat(counters.unrecovered()).isEqualTo(2L);
        assertThat(sink.delivered).containsExactly(3L);
    }

    @Test
    void aFullHoldBufferGivesTheOldestGapUp() {
        establishFirst(1L);
        recovery.onSequence(2L);
        final UnsafeBuffer big = new UnsafeBuffer(new byte[600 * 1_024]);
        big.putLong(0, 2L);
        recovery.onNumbered(big, 0, big.capacity());
        big.putLong(0, 3L);
        recovery.onNumbered(big, 0, big.capacity());

        assertThat(counters.unrecovered()).isEqualTo(1L);
        assertThat(sink.delivered).containsExactly(2L, 3L);
        assertThat(recovery.heldCount()).isZero();
    }

    @Test
    void aNewSessionGivesTheOldGapsUpDeliversWhatWasHeldAndStartsFromNothing() {
        establishFirst(1L);
        recovery.onSequence(4L);
        live(4L, 5L);

        recovery.reset();

        assertThat(counters.unrecovered()).isEqualTo(3L);
        assertThat(sink.delivered).containsExactly(4L, 5L);
        assertThat(recovery.delivered()).isZero();
        assertThat(recovery.highestKnown()).isZero();
        assertThat(recovery.onEstablished(3L, false)).isTrue();
        recovery.allowRequests();
        assertThat(sink.requests.get(sink.requests.size() - 1)).as("a renegotiation asks for its gap")
                .containsExactly(1L, 2L);
    }

    @Test
    void aRequestThatCannotBeSentLeavesNoneOutstanding() {
        sink.refuse = true;
        establishFirst(1L);

        recovery.onSequence(3L);

        assertThat(recovery.awaitingRequestFlush()).isFalse();
        sink.refuse = false;
        recovery.onSequence(3L);
        assertThat(sink.requests).hasSize(1);
    }

    @Test
    void aMessageNumberedPastEverythingKnownOpensTheGapBeforeIt() {
        establishFirst(1L);
        recovery.onRetransmission(55L, 5L, 1L, 0L);
        numbered(5L, 5L);

        assertThat(recovery.gapCount()).isEqualTo(1);
        assertThat(recovery.highestKnown()).isEqualTo(5L);
        assertThat(sink.requests.get(0)).containsExactly(1L, 4L);
    }

    // ---- Helpers ----------------------------------------------------------------------

    private void establishFirst(final long next) {
        assertThat(recovery.onEstablished(next, true)).isTrue();
        recovery.allowRequests();
    }

    private void stallOnce(final long start) {
        recovery.onTick(start, true);
        recovery.onTick(start + TIMEOUT, true);
    }

    private void live(final long number) {
        live(number, number);
    }

    /** Live messages: each carries its number, and takes the next live one. */
    private void live(final long from, final long to) {
        numbered(from, to);
    }

    /** Numbered messages, each carrying the number the market gave it. */
    private void numbered(final long from, final long to) {
        for (long n = from; n <= to; n++) {
            final UnsafeBuffer message = new UnsafeBuffer(new byte[Long.BYTES]);
            message.putLong(0, n);
            recovery.onNumbered(message, 0, Long.BYTES);
        }
    }

    private static List<Long> range(final long from, final long to) {
        return LongStream.rangeClosed(from, to).boxed().toList();
    }

    /** Records what the recovery asks of its session. */
    private static final class Sink implements FixpRecovery.Sink {
        private final List<Long> delivered = new ArrayList<>();
        private final List<Long> payloads = new ArrayList<>();
        private final List<long[]> requests = new ArrayList<>();
        private final List<String> terminations = new ArrayList<>();
        private int finishedReceiving;
        private int finishFailed;
        private long timestamp = 1_000_000L;
        private boolean refuse;

        long lastTimestamp() {
            return timestamp;
        }

        @Override
        public void deliver(final long number, final DirectBuffer buffer, final int offset, final int length) {
            delivered.add(number);
            payloads.add(buffer.getLong(offset));
        }

        @Override
        public long request(final long fromSeqNo, final long count) {
            if (refuse) {
                return -1L;
            }
            requests.add(new long[] {fromSeqNo, count});
            return ++timestamp;
        }

        @Override
        public void terminate(final String reason) {
            terminations.add(reason);
        }

        @Override
        public void finishedReceiving() {
            finishedReceiving++;
        }

        @Override
        public void finishFailed() {
            finishFailed++;
        }
    }
}
