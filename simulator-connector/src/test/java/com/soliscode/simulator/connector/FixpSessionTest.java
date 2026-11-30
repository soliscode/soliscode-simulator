/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.ServerSocket;
import java.nio.ByteOrder;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.soliscode.simulator.agent.api.ClOrdId;
import com.soliscode.simulator.agent.api.OrderType;
import com.soliscode.simulator.agent.api.Side;
import com.soliscode.simulator.agent.api.TimeInForce;
import com.soliscode.simulator.connector.ScriptedFixpAcceptor.Establishment;
import com.soliscode.simulator.connector.ScriptedFixpAcceptor.Frame;
import com.soliscode.simulator.connector.ScriptedFixpAcceptor.Negotiation;
import com.soliscode.simulator.connector.fixp.sbe.oe.generated.ExecutionReportEncoder;
import com.soliscode.simulator.connector.fixp.sbe.oe.generated.PriceNULLDecoder;
import com.soliscode.simulator.connector.fixp.sbe.session.generated.RetransmitRejectCode;
import com.soliscode.simulator.connector.fixp.sbe.session.generated.TerminationCode;

import static com.soliscode.simulator.connector.FixpSessionMessages.ESTABLISH;
import static com.soliscode.simulator.connector.FixpSessionMessages.FINISHED_RECEIVING;
import static com.soliscode.simulator.connector.FixpSessionMessages.NEGOTIATE;
import static com.soliscode.simulator.connector.FixpSessionMessages.RETRANSMIT_REQUEST;
import static com.soliscode.simulator.connector.FixpSessionMessages.SEQUENCE;
import static com.soliscode.simulator.connector.FixpSessionMessages.TERMINATE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * F-003 R-33, AC-79, AC-81, AC-82: a FIXP session against a scripted
 * acceptor of the test's own, over loopback: negotiation and
 * establishment and their refusals, framing, keepalives in each
 * direction, the market's silence, {@code Terminate} both ways, the
 * market's finish, the {@code Sequence} that starts each sequenced run,
 * retransmission, and re-establishment of the same session or a new one.
 */
final class FixpSessionTest {

    private static final long LOGON_TIMEOUT_NANOS = TimeUnit.MILLISECONDS.toNanos(800L);
    private static final ClOrdId ID = new ClOrdId("100000000000000001");

    private final AtomicLong duplicates = new AtomicLong();
    private final AtomicLong decodeFailures = new AtomicLong();
    private final FixpCounters counters = new FixpCounters(duplicates::incrementAndGet,
            decodeFailures::incrementAndGet, PriceGrid.OffTickListener.IGNORE);
    private final RecordingOrderEntryEvents events = new RecordingOrderEntryEvents();
    private ScriptedFixpAcceptor market;
    private FixpRuntime runtime;

    @BeforeEach
    void setUp() throws IOException {
        market = new ScriptedFixpAcceptor();
    }

    @AfterEach
    void tearDown() throws IOException {
        if (runtime != null) {
            runtime.close();
        }
        market.close();
    }

    @Test
    void aFirstConnectionNegotiatesThenEstablishesFramedAndStampedOnTheVenueClock() {
        final FixpSession session = open(config().withVenueClockOffset(Duration.ofDays(1)), settings());

        final List<Frame> frames = market.frames();
        final Frame negotiate = frames.get(0);
        assertThat(negotiate.templateId).isEqualTo(NEGOTIATE);
        assertThat(new UnsafeBuffer(negotiate.bytes).getInt(0, ByteOrder.BIG_ENDIAN)).isEqualTo(negotiate.bytes.length);
        assertThat(negotiate.bytes[4]).isEqualTo((byte) 0xEB);
        assertThat(negotiate.bytes[5]).isEqualTo((byte) 0x50);
        assertThat(negotiate.negotiateFlow()).as("Idempotent").isEqualTo(1);
        assertThat(negotiate.negotiateCredentials()).isEqualTo("AGENT.OE");
        final long venueNow = FixpFraming.venueNanos(VenueClock.offset(Duration.ofDays(1)));
        assertThat(Math.abs(negotiate.negotiateTimestamp() - venueNow)).isLessThan(TimeUnit.SECONDS.toNanos(5L));
        final Frame establish = frames.get(1);
        assertThat(establish.templateId).isEqualTo(ESTABLISH);
        assertThat(establish.uuidMsb()).isEqualTo(negotiate.uuidMsb());
        assertThat(establish.uuidLsb()).isEqualTo(negotiate.uuidLsb());
        assertThat(establish.establishKeepalive()).isEqualTo(10_000L);
        assertThat(establish.establishNext()).isEqualTo(1L);
        assertThat(establish.establishTimestamp()).isGreaterThan(negotiate.negotiateTimestamp());
        assertThat(session.isLoggedOn()).isTrue();
        assertThat(session.isConnected()).isTrue();
        assertThat(counters.negotiations()).isEqualTo(1L);
        assertThat(counters.establishments()).isEqualTo(1L);
    }

    @Test
    void aNegotiationRejectFailsTheCreationNamingTheStepCodeAndReasonAndLeavesNoConnection() {
        market.negotiation(Negotiation.REJECT);

        assertFailure("Negotiate refused: code 0, Authentication failed");
    }

    @Test
    void aServerFlowOtherThanRecoverableFailsTheCreation() {
        market.negotiation(Negotiation.WRONG_FLOW);

        assertFailure("ServerFlow of 2, not Recoverable");
    }

    @Test
    void anEstablishmentRejectFailsTheCreation() {
        market.establishment(Establishment.REJECT);

        assertFailure("Establish refused: code 3, Keepalive interval out of bounds");
    }

    @Test
    void anAcknowledgementWithoutANextNumberFailsTheCreation() {
        market.establishment(Establishment.ACK_NULL_NEXT);

        assertFailure("gives no NextSeqNo");
    }

    @Test
    void silencePastTheLogonTimeoutFailsTheCreation() {
        market.negotiation(Negotiation.SILENT);

        assertFailure("no answer to Negotiate within");
        market.negotiation(Negotiation.ACCEPT);
        market.establishment(Establishment.SILENT);
        assertThatThrownBy(() -> runtime.open("AGENT2.OE", endpoint(settings())))
                .isInstanceOf(ArtioInitiationException.class).hasMessageContaining("no answer to Establish within");
    }

    @Test
    void aRefusedConnectionFailsTheCreation() throws IOException {
        final int port;
        try (ServerSocket closed = new ServerSocket(0)) {
            port = closed.getLocalPort();
        }
        runtime = new FixpRuntime(config(), counters);

        assertThatThrownBy(() -> runtime.open("AGENT.OE", ArtioConnectorBootstrap.SessionEndpoint.fixp(
                "127.0.0.1", port, settings())))
                .isInstanceOf(ArtioInitiationException.class).hasMessageContaining("connect to 127.0.0.1:" + port);
        assertThat(runtime.sessions()).isEmpty();
    }

    @Test
    void framesSplitAcrossReadsAndSeveralInOneReadAreEachTaken() {
        open(config(), settings());
        final byte[] first = report(1L);
        final byte[] second = report(2L);
        final byte[] both = Arrays.copyOf(first, first.length + second.length);
        System.arraycopy(second, 0, both, first.length, second.length);
        market.nextOut(4L);

        market.send(both);
        final byte[] third = report(3L);
        market.send(Arrays.copyOfRange(third, 0, 3));
        LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(30L));
        market.send(Arrays.copyOfRange(third, 3, 40));
        LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(30L));
        market.send(Arrays.copyOfRange(third, 40, third.length));

        assertThat(ScriptedFixpAcceptor.await(() -> events.reports.size() == 3, 5L)).isTrue();
        assertThat(counters.numberMismatches()).isZero();
        assertThat(decodeFailures).hasValue(0L);
    }

    @Test
    void aBadEncodingTypeIsAFrameErrorThatEndsTheConnection() {
        final FixpSession session = open(config(), settings());
        final byte[] bad = report(1L);
        bad[4] = 0x12;
        bad[5] = 0x34;

        market.send(bad);

        assertFrameError(session, "Decoding error: bad encoding type 0x1234");
    }

    @Test
    void aLengthOutOfRangeIsAFrameError() {
        final FixpSession session = open(config(), settings());
        final byte[] bad = report(1L);
        new UnsafeBuffer(bad).putInt(0, 10, ByteOrder.BIG_ENDIAN);

        market.send(bad);

        assertFrameError(session, "Decoding error: bad frame length 10");
    }

    @Test
    void aSessionMessageWithAShortBlockIsAFrameError() {
        final FixpSession session = open(config(), settings());

        market.send(ScriptedFixpAcceptor.rawSession(TERMINATE, 5, 5));

        assertFrameError(session, "Decoding error: bad block length");
    }

    @Test
    void aSessionMessageOverrunningItsFrameIsAFrameError() {
        final FixpSession session = open(config(), settings());

        market.send(ScriptedFixpAcceptor.rawSession(SEQUENCE, 8, 4));

        assertFrameError(session, "Decoding error: truncated message");
    }

    @Test
    void aTemplateTheSchemaLacksIsAFrameErrorAndOneAClientIsNeverSentIsIgnored() {
        final FixpSession session = open(config(), settings());

        market.send(ScriptedFixpAcceptor.rawSession(NEGOTIATE, 25, 27));
        market.send(ScriptedFixpAcceptor.rawSession(FixpSessionMessages.CONTEXT, 24, 24));
        market.sendNumbered(FixpSessionTest::report);
        assertThat(ScriptedFixpAcceptor.await(() -> events.reports.size() == 1, 5L)).isTrue();

        market.send(ScriptedFixpAcceptor.rawSession(42, 0, 0));
        assertFrameError(session, "Decoding error: unknown template 42");
    }

    @Test
    void anApplicationMessageThatCannotBeReadTakesItsNumber() {
        open(config(), settings());

        market.sendNumbered(n -> ScriptedFixpAcceptor.raw(OeSbeV1Application.SCHEMA_ID, 10, 100, 100));
        market.sendNumbered(n -> ScriptedFixpAcceptor.raw(999, 1, 0, 0));
        market.sendNumbered(FixpSessionTest::report);

        assertThat(ScriptedFixpAcceptor.await(() -> events.reports.size() == 1, 5L)).isTrue();
        assertThat(decodeFailures).hasValue(2L);
        assertThat(counters.numberMismatches()).isZero();
    }

    @Test
    void appliedAndNotAppliedEachTakeANumberAndAreCounted() {
        open(config(), settings());

        market.sendNumbered(n -> ScriptedFixpAcceptor.applied(1L, 3L));
        market.sendNumbered(n -> ScriptedFixpAcceptor.notApplied(4L, 1L));
        market.sendNumbered(FixpSessionTest::report);

        assertThat(ScriptedFixpAcceptor.await(() -> events.reports.size() == 1, 5L)).isTrue();
        assertThat(counters.applied()).isEqualTo(1L);
        assertThat(counters.notApplied()).isEqualTo(1L);
        assertThat(counters.numberMismatches()).isZero();
    }

    @Test
    void aSequenceGoesBeforeTheFirstApplicationMessageAfterTheAcknowledgementAndEachRequest() {
        final FixpSession session = open(config(), settings());
        final FixpSessionSender sender = new FixpSessionSender(session);

        assertThat(sender.send(order())).isTrue();
        assertThat(sender.send(order())).isTrue();
        awaitApplication(2);
        market.send(ScriptedFixpAcceptor.sequence(3L));
        final Frame request = market.awaitSession(RETRANSMIT_REQUEST, 0);
        assertThat(request.requestFrom()).isEqualTo(1L);
        assertThat(request.requestCount()).isEqualTo(2L);
        assertThat(sender.send(order())).isTrue();
        awaitApplication(3);

        final List<Frame> frames = market.frames();
        assertThat(frames.get(2).templateId).isEqualTo(SEQUENCE);
        assertThat(frames.get(2).sequenceNext()).isEqualTo(1L);
        assertThat(frames.get(3).schemaId).isEqualTo(OeSbeV1Application.SCHEMA_ID);
        assertThat(frames.get(4).schemaId).as("no Sequence before the second").isEqualTo(OeSbeV1Application.SCHEMA_ID);
        final int at = frames.indexOf(request);
        assertThat(frames.get(at + 1).templateId).isEqualTo(SEQUENCE);
        assertThat(frames.get(at + 1).sequenceNext()).isEqualTo(3L);
        assertThat(sender.compId()).isEqualTo("AGENT.OE");
        assertThat(sender.checkSymbol()).isEqualTo("SIM-OE-CHECK");
    }

    @Test
    void aGapIsAskedForAndTheRetransmittedMessagesDeliveredBeforeTheLiveOnes() {
        open(config(), settings());

        market.nextOut(4L);
        market.send(ScriptedFixpAcceptor.sequence(4L));
        market.sendNumbered(FixpSessionTest::report);
        final Frame request = market.awaitSession(RETRANSMIT_REQUEST, 0);
        market.send(ScriptedFixpAcceptor.retransmission(market.sessionMsb(), market.sessionLsb(),
                request.requestTimestamp(), 1L, 3L));
        market.send(ScriptedFixpAcceptor.heartbeat());
        market.send(ScriptedFixpAcceptor.rawSession(NEGOTIATE, 25, 27));
        market.send(ScriptedFixpAcceptor.finishedReceiving(market.sessionMsb(), market.sessionLsb()));
        market.send(ScriptedFixpAcceptor.applied(1L, 1L));
        market.send(report(2L));
        market.send(report(3L));
        market.send(ScriptedFixpAcceptor.sequence(5L));

        assertThat(ScriptedFixpAcceptor.await(() -> events.reports.size() == 3, 5L)).isTrue();
        assertThat(counters.applied()).as("Applied counts toward the batch").isEqualTo(1L);
        assertThat(counters.numberMismatches()).isZero();
        assertThat(duplicates).hasValue(0L);
    }

    @Test
    void aStaleRetransmitRejectIsIgnoredAndAMatchingOneGivesTheRangeUp() {
        open(config(), settings());

        market.nextOut(3L);
        market.send(ScriptedFixpAcceptor.sequence(3L));
        final Frame request = market.awaitSession(RETRANSMIT_REQUEST, 0);
        market.send(ScriptedFixpAcceptor.retransmitReject(market.sessionMsb(), market.sessionLsb(),
                request.requestTimestamp() - 1L, RetransmitRejectCode.OutOfRange, "late"));
        market.send(ScriptedFixpAcceptor.retransmitReject(market.sessionMsb(), market.sessionLsb(),
                request.requestTimestamp(), RetransmitRejectCode.OutOfRange, "Not retained"));
        market.send(ScriptedFixpAcceptor.sequence(3L));
        market.sendNumbered(FixpSessionTest::report);

        assertThat(ScriptedFixpAcceptor.await(() -> events.reports.size() == 1, 5L)).isTrue();
        assertThat(counters.unrecovered()).isEqualTo(2L);
    }

    @Test
    void theKeepaliveGoesAtTheSmallerIntervalAndSilenceIsJudgedAtTwiceTheAcknowledgedOne() {
        market.ackedKeepaliveMillis(2_000L);
        final FixpSession session = open(config(), new FixpSettings("oe-sbe-v1", Duration.ofMillis(200L)));
        final long established = market.session(ESTABLISH).get(0).readAt;

        assertThat(ScriptedFixpAcceptor.await(() -> market.session(SEQUENCE).size() >= 3, 5L)).isTrue();
        assertThat(market.session(SEQUENCE).get(2).readAt - established).as("at the 200 ms asked, not 2 s")
                .isLessThan(TimeUnit.MILLISECONDS.toNanos(1_500L));
        final long quiet = established + TimeUnit.SECONDS.toNanos(3L);
        LockSupport.parkNanos(Math.max(0L, quiet - System.nanoTime()));
        assertThat(market.session(TERMINATE)).as("not silent until twice the acknowledged interval").isEmpty();

        final Frame terminate = market.awaitSession(TERMINATE, 0);
        assertThat(terminate.terminateReason()).isEqualTo("Keepalive lapsed");
        assertThat(terminate.readAt - established).isGreaterThanOrEqualTo(TimeUnit.MILLISECONDS.toNanos(3_500L));
        assertThat(ScriptedFixpAcceptor.await(() -> !session.isConnected(), 5L)).isTrue();
    }

    @Test
    void theKeepaliveFollowsASmallerAcknowledgedIntervalAndAHeartbeatCountsAsHeard() {
        market.ackedKeepaliveMillis(500L);
        open(config(), settings());

        final long until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1_600L);
        while (System.nanoTime() - until < 0L) {
            market.send(ScriptedFixpAcceptor.heartbeat());
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(100L));
        }
        assertThat(market.session(TERMINATE)).as("heartbeats every 100 ms keep a 1 s silence away").isEmpty();
        assertThat(market.session(SEQUENCE).size()).as("at the 500 ms given, not the 10 s asked")
                .isGreaterThanOrEqualTo(2);

        assertThat(market.awaitSession(TERMINATE, 0).terminateReason()).isEqualTo("Keepalive lapsed");
        assertThat(ScriptedFixpAcceptor.await(() -> events.states.contains(false), 5L)).isTrue();
    }

    @Test
    void reportsAfterALogoutAreDeliveredUntilTheMarketsTerminate() {
        market.answersTerminate(false);
        final FixpSession session = open(config(), settings());
        new FixpSessionSender(session).logout();
        market.awaitSession(TERMINATE, 0);

        market.sendNumbered(FixpSessionTest::report);
        market.send(ScriptedFixpAcceptor.sequence(market.nextOut()));
        market.sendNumbered(FixpSessionTest::report);

        assertThat(ScriptedFixpAcceptor.await(() -> events.reports.size() == 2, 5L)).isTrue();
        assertThat(decodeFailures).hasValue(0L);
        market.send(ScriptedFixpAcceptor.terminate(market.sessionMsb(), market.sessionLsb(),
                TerminationCode.Finished, "Finished"));
        assertThat(ScriptedFixpAcceptor.await(() -> !session.isConnected(), 5L)).isTrue();
    }

    @Test
    void aNewConnectionWhileTheMarketFinishesClosesTheOldOneFirst() {
        final FixpSession session = open(config(), settings());
        market.send(ScriptedFixpAcceptor.finishedSending(market.sessionMsb(), market.sessionLsb(), 3L));
        market.awaitSession(RETRANSMIT_REQUEST, 0);
        assertThat(ScriptedFixpAcceptor.await(() -> session.isConnected() && !session.isLoggedOn(), 5L)).isTrue();

        market.ackNext(4L);
        assertThat(session.connectAndWait()).as("established again to finish, carrying no orders").isFalse();

        assertThat(market.awaitClosed(0)).as("the finishing connection closed").isTrue();
        assertThat(session.isLoggedOn()).isFalse();
        assertThat(market.connections()).isEqualTo(2);
        assertThat(market.session(ESTABLISH)).hasSize(2);
        assertThat(market.session(NEGOTIATE)).as("the same session, its finish not answered").hasSize(1);
        assertThat(market.select(f -> f.peer == 1 && f.templateId == RETRANSMIT_REQUEST
                && f.schemaId == FixpFraming.SESSION_SCHEMA_ID)).as("what is missing asked for again").isNotEmpty();
    }

    @Test
    void aTerminateFromTheMarketIsAnsweredAndTheSessionReportedDown() {
        market.answersTerminate(false);
        final FixpSession session = open(config(), settings());
        session.attach(events);

        market.send(ScriptedFixpAcceptor.terminate(market.sessionMsb(), market.sessionLsb(),
                TerminationCode.UnspecifiedError, "Rate limit exceeded"));

        final Frame answer = market.awaitSession(TERMINATE, 0);
        assertThat(answer.terminateCode()).isZero();
        assertThat(answer.terminateReason()).isEqualTo("Finished");
        assertThat(ScriptedFixpAcceptor.await(() -> events.states.contains(false), 5L)).isTrue();
        assertThat(session.isConnected()).isFalse();
    }

    @Test
    void aLogoutSendsTerminateAndClosesOnTheAnswer() {
        final FixpSession session = open(config(), settings());
        session.attach(events);
        final FixpSessionSender sender = new FixpSessionSender(session);

        sender.logout();

        final Frame terminate = market.awaitSession(TERMINATE, 0);
        assertThat(terminate.terminateCode()).isZero();
        assertThat(terminate.terminateReason()).isEqualTo("Finished");
        assertThat(ScriptedFixpAcceptor.await(() -> !sender.isConnected(), 5L)).isTrue();
        assertThat(events.states).containsExactly(false);
        assertThat(sender.isLoggedOn()).isFalse();
        sender.logout();
        assertThat(sender.send(order())).isFalse();
    }

    @Test
    void aDropOnPurposeClosesWithNoTerminate() {
        final FixpSession session = open(config(), settings());
        session.attach(events);

        new FixpSessionSender(session).requestDisconnect();

        assertThat(market.awaitClosed(0)).isTrue();
        assertThat(market.session(TERMINATE)).isEmpty();
        assertThat(ScriptedFixpAcceptor.await(() -> events.states.contains(false), 5L)).isTrue();
    }

    @Test
    void theMarketsFinishIsAnsweredARepeatAnsweredAgainAndTheNextConnectionNegotiates() {
        market.answersTerminate(false);
        final FixpSession session = open(config(), settings());
        session.attach(events);
        market.sendNumbered(FixpSessionTest::report);

        market.send(ScriptedFixpAcceptor.finishedSending(market.sessionMsb(), market.sessionLsb(), 1L));
        market.awaitSession(FINISHED_RECEIVING, 0);
        market.send(ScriptedFixpAcceptor.finishedSending(market.sessionMsb(), market.sessionLsb(), 1L));
        assertThat(ScriptedFixpAcceptor.await(() -> market.session(FINISHED_RECEIVING).size() == 2, 5L)).isTrue();
        market.send(ScriptedFixpAcceptor.terminate(market.sessionMsb(), market.sessionLsb(),
                TerminationCode.Finished, "Finished"));
        assertThat(ScriptedFixpAcceptor.await(() -> !session.isConnected(), 5L)).isTrue();

        session.connectAndWait();
        assertThat(market.session(NEGOTIATE)).as("a new session after the finish").hasSize(2);
        assertThat(counters.negotiations()).isEqualTo(2L);
    }

    @Test
    void aFinishBegunWhileAReconnectRecoversEndsTheAttemptWithOrderEntryNotUp() throws Exception {
        final FixpSession session = open(config(), settings());
        market.dropLatest();
        assertThat(ScriptedFixpAcceptor.await(() -> !session.isConnected(), 5L)).isTrue();
        market.ackNext(4L);
        final java.util.concurrent.CompletableFuture<Boolean> attempt =
                java.util.concurrent.CompletableFuture.supplyAsync(session::connectAndWait);
        assertThat(ScriptedFixpAcceptor.await(() -> !market.select(f -> f.peer == 1
                && f.schemaId == FixpFraming.SESSION_SCHEMA_ID && f.templateId == RETRANSMIT_REQUEST).isEmpty(),
                5L)).isTrue();
        final long start = System.nanoTime();

        market.send(ScriptedFixpAcceptor.finishedSending(market.sessionMsb(), market.sessionLsb(), 3L));

        assertThat(attempt.get(5L, TimeUnit.SECONDS)).as("ended, not a failed logon").isFalse();
        assertThat(System.nanoTime() - start).as("before the logon timeout").isLessThan(LOGON_TIMEOUT_NANOS);
        assertThat(session.isLoggedOn()).isFalse();
        assertThat(session.isConnected()).isTrue();
    }

    @Test
    void aRepeatedFinishedSendingDoesNotPutTheEndOfTheFinishOff() {
        market.answersTerminate(false);
        final FixpSession session = open(config(), settings());
        market.sendNumbered(FixpSessionTest::report);
        market.send(ScriptedFixpAcceptor.finishedSending(market.sessionMsb(), market.sessionLsb(), 1L));
        final long answered = market.awaitSession(FINISHED_RECEIVING, 0).readAt;

        final long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(3L);
        while (session.isConnected() && System.nanoTime() - until < 0L) {
            market.send(ScriptedFixpAcceptor.finishedSending(market.sessionMsb(), market.sessionLsb(), 1L));
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(100L));
        }

        assertThat(session.isConnected()).as("closed at the logout timeout, heartbeats or not").isFalse();
        assertThat(System.nanoTime() - answered).isLessThan(TimeUnit.MILLISECONDS.toNanos(1_500L));
        assertThat(market.session(FINISHED_RECEIVING).size()).as("each repeat answered").isGreaterThan(1);
    }

    @Test
    void aFinishCutByADropGoesOnWhenTheSameSessionIsEstablishedAgain() {
        final FixpSession session = open(config(), settings());
        session.attach(events);
        market.send(ScriptedFixpAcceptor.finishedSending(market.sessionMsb(), market.sessionLsb(), 3L));
        market.awaitSession(RETRANSMIT_REQUEST, 0);
        market.dropLatest();
        assertThat(ScriptedFixpAcceptor.await(() -> !session.isConnected(), 5L)).isTrue();
        market.ackNext(4L);

        assertThat(session.connectAndWait()).as("the attempt ends, order entry not up").isFalse();

        assertThat(session.isLoggedOn()).isFalse();
        assertThat(session.isConnected()).isTrue();
        assertThat(new FixpSessionSender(session).send(order())).isFalse();
        final Frame request = market.awaitSession(RETRANSMIT_REQUEST, market.frames().size() - 1 < 0 ? 0
                : market.frames().indexOf(market.session(ESTABLISH).get(1)));
        market.send(ScriptedFixpAcceptor.retransmission(market.sessionMsb(), market.sessionLsb(),
                request.requestTimestamp(), request.requestFrom(), request.requestCount()));
        for (long n = request.requestFrom(); n < request.requestFrom() + request.requestCount(); n++) {
            market.send(report(n));
        }
        market.awaitSession(FINISHED_RECEIVING, 0);
        assertThat(events.reports).hasSize(3);
    }

    @Test
    void afterADropTheSameSessionIsEstablishedAgainWithTheNextNumberOut() {
        final FixpSession session = open(config(), settings());
        session.attach(events);
        final FixpSessionSender sender = new FixpSessionSender(session);
        assertThat(sender.send(order())).isTrue();
        assertThat(sender.send(order())).isTrue();
        awaitApplication(2);

        market.dropLatest();
        assertThat(ScriptedFixpAcceptor.await(() -> events.states.contains(false), 5L)).isTrue();
        session.connectAndWait();

        final List<Frame> establishes = market.session(ESTABLISH);
        assertThat(establishes).hasSize(2);
        assertThat(establishes.get(1).establishNext()).isEqualTo(3L);
        assertThat(establishes.get(1).uuidMsb()).isEqualTo(establishes.get(0).uuidMsb());
        assertThat(market.session(NEGOTIATE)).hasSize(1);
        assertThat(counters.establishments()).isEqualTo(2L);
    }

    @Test
    void aSessionTheMarketNoLongerKnowsIsNegotiatedAgainInTheSameAttemptAndAsksForItsGap() {
        final FixpSession session = open(config(), settings());
        session.attach(events);
        market.dropLatest();
        assertThat(ScriptedFixpAcceptor.await(() -> events.states.contains(false), 5L)).isTrue();
        market.establishment(Establishment.UNNEGOTIATED_ONCE);
        market.ackNext(3L);

        session.connectAndWait();

        assertThat(counters.negotiations()).isEqualTo(2L);
        final Frame request = market.awaitSession(RETRANSMIT_REQUEST, 0);
        assertThat(request.requestFrom()).isEqualTo(1L);
        assertThat(request.requestCount()).isEqualTo(2L);
        final List<Frame> establishes = market.session(ESTABLISH);
        assertThat(establishes.get(establishes.size() - 1).establishNext()).as("both directions start again")
                .isEqualTo(1L);
    }

    @Test
    void aLowerNextNumberOnTheAcknowledgementIsASequenceErrorThatEndsTheConnection() {
        final FixpSession session = open(config(), settings());
        session.attach(events);
        market.sendNumbered(FixpSessionTest::report);
        market.sendNumbered(FixpSessionTest::report);
        assertThat(ScriptedFixpAcceptor.await(() -> events.reports.size() == 2, 5L)).isTrue();
        market.dropLatest();
        assertThat(ScriptedFixpAcceptor.await(() -> events.states.contains(false), 5L)).isTrue();
        market.ackNext(2L);

        assertThatThrownBy(session::connectAndWait).isInstanceOf(ArtioInitiationException.class)
                .hasMessageContaining("Sequence error: next 2 below 3");

        assertThat(counters.sequenceErrors()).isEqualTo(1L);
        assertThat(market.awaitSession(TERMINATE, 0).terminateReason()).isEqualTo("Sequence error: next 2 below 3");
        assertThat(session.recovery().delivered()).isEqualTo(2L);
    }

    @Test
    void requestTimestampsNeverRepeatWhenTheClockDoesNotMove() {
        final VenueClock frozen = new VenueClock(Instant.now(), Instant.parse("2030-01-01T00:00:00Z"), 1e-15);
        open(config().withVenueClock(frozen), settings());

        market.send(ScriptedFixpAcceptor.sequence(3L));
        final Frame request = market.awaitSession(RETRANSMIT_REQUEST, 0);

        final long negotiate = market.session(NEGOTIATE).get(0).negotiateTimestamp();
        final long establish = market.session(ESTABLISH).get(0).establishTimestamp();
        assertThat(establish).isEqualTo(negotiate + 1L);
        assertThat(request.requestTimestamp()).isEqualTo(negotiate + 2L);
    }

    @Test
    void aSessionStillRecoveringIsReportedUpAtTheLogonTimeout() {
        market.ackNext(5L);
        market.nextOut(1L);
        final FixpSession first = open(config(), settings());
        assertThat(first.isLoggedOn()).isTrue();
        market.dropLatest();
        assertThat(ScriptedFixpAcceptor.await(() -> !first.isConnected(), 5L)).isTrue();

        market.ackNext(9L);
        final long start = System.nanoTime();
        first.connectAndWait();

        assertThat(System.nanoTime() - start).isGreaterThanOrEqualTo(LOGON_TIMEOUT_NANOS / 2L);
        assertThat(market.session(RETRANSMIT_REQUEST)).isNotEmpty();
        assertThat(first.recovery().isRecovered()).isFalse();
    }

    // ---- Helpers --------------------------------------------------------------------------

    private static ArtioConnectorBootstrap.BootstrapConfig config() {
        return ArtioConnectorBootstrap.BootstrapConfig.defaults().withLogonTimeoutNanos(LOGON_TIMEOUT_NANOS)
                .withLogoutTimeoutNanos(TimeUnit.MILLISECONDS.toNanos(500L)).withFixpIoThreads(1)
                .withPrices(PriceGrid.of(Map.of("AAPL", new BigDecimal("0.01"))));
    }

    private static FixpSettings settings() {
        return new FixpSettings("oe-sbe-v1");
    }

    private ArtioConnectorBootstrap.SessionEndpoint endpoint(final FixpSettings settings) {
        return ArtioConnectorBootstrap.SessionEndpoint.fixp("127.0.0.1", market.port(), settings);
    }

    private FixpSession open(final ArtioConnectorBootstrap.BootstrapConfig config, final FixpSettings settings) {
        runtime = new FixpRuntime(config, counters);
        final FixpSession session = runtime.open("AGENT.OE", endpoint(settings));
        session.attach(events);
        return session;
    }

    private void assertFailure(final String detail) {
        runtime = new FixpRuntime(config(), counters);
        assertThatThrownBy(() -> runtime.open("AGENT.OE", endpoint(settings())))
                .isInstanceOf(ArtioInitiationException.class)
                .hasMessageContaining("FIXP session AGENT.OE")
                .hasMessageContaining(detail);
        assertThat(market.awaitClosed(0)).as("no connection left open").isTrue();
    }

    private void assertFrameError(final FixpSession session, final String reason) {
        final Frame terminate = market.awaitSession(TERMINATE, 0);
        assertThat(terminate.terminateCode()).isEqualTo(1);
        assertThat(terminate.terminateReason()).isEqualTo(reason);
        assertThat(ScriptedFixpAcceptor.await(() -> !session.isConnected(), 5L)).isTrue();
        assertThat(counters.frameErrors()).isEqualTo(1L);
        assertThat(events.states).contains(false);
    }

    private void awaitApplication(final int count) {
        assertThat(ScriptedFixpAcceptor.await(() -> market.application(OeSbeV1Codec.NEW_ORDER_SINGLE).size()
                >= count, 5L)).isTrue();
    }

    private static FixOutboundMessage order() {
        return new FixOutboundMessage.NewOrder(ID, "AAPL", Side.BUY, OrderType.LIMIT, TimeInForce.DAY, 1L, 100L,
                null);
    }

    /** An execution report the acceptor numbers {@code number}. */
    static byte[] report(final long number) {
        return ScriptedFixpAcceptor.executionReport(number, "10000000000000000" + (number % 10), "", "AAPL", '1',
                '0', 1L, 0L, ExecutionReportEncoder.lastQtyNullValue(), PriceNULLDecoder.mantissaNullValue(), '2',
                "");
    }
}
