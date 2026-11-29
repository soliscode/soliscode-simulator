/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.ClOrdId;
import com.soliscode.simulator.agent.api.ExecType;
import com.soliscode.simulator.agent.api.ExecutionReportEvent;
import com.soliscode.simulator.agent.api.MarketConnectorState;
import com.soliscode.simulator.agent.api.MarketDataEvent;
import com.soliscode.simulator.agent.api.MarketDataSubscriptionRequest;
import com.soliscode.simulator.agent.api.Side;
import com.soliscode.simulator.agent.api.TradingStatusEvent;
import com.soliscode.simulator.connector.artiogen.decoder.SecurityStatusDecoder;

import io.aeron.logbuffer.ControlledFragmentHandler.Action;
import uk.co.real_logic.artio.library.OnMessageInfo;
import uk.co.real_logic.artio.session.Session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

/**
 * The market's trading status reaches the agent (T-0088, F-003): a FIX
 * SecurityStatus (35=f) is decoded into a {@link TradingStatusEvent} for
 * an instrument the agent subscribes to, taken from one of its sessions,
 * and told once a change.
 */
final class TradingStatusTest {

    private static final AgentId AGENT = new AgentId("AGENT01");
    private static final long OE_SESSION_ID = 5L;
    private static final long MD_SESSION_ID = 7L;
    private static final String TRAILER = "10=000|";

    private CapturingMailboxSink mailbox;
    private FakeKernelHandle kernel;
    private ArtioMarketConnector connector;
    private StubSessionSender oe;
    private StubSessionSender md;
    private ArtioInboundSessionHandler handler;
    private Session mdSession;
    private final AtomicInteger decodeFailures = new AtomicInteger();
    private int msgSeqNum = 1;

    @BeforeEach
    void setUp() {
        mailbox = new CapturingMailboxSink();
        kernel = new FakeKernelHandle(1_000L);
        oe = new StubSessionSender("AGENT01.OE");
        md = new StubSessionSender("AGENT01.MD");
        connector = new ArtioMarketConnector(AGENT, kernel, mailbox, oe, md);
        connector.connect();
        oe.setLoggedOn(true);
        connector.onSessionStateChange(SessionRole.ORDER_ENTRY, true);
        md.setLoggedOn(true);
        connector.onSessionStateChange(SessionRole.MARKET_DATA, true);
        connector.subscribe(new MarketDataSubscriptionRequest(List.of("AAPL"), 1, true, false));
        handler = new ArtioInboundSessionHandler(
                id -> id == MD_SESSION_ID || id == OE_SESSION_ID ? connector : null,
                id -> { },
                decodeFailures::incrementAndGet,
                new InboundSequence(),
                () -> { },
                TestPrices.UNIT,
                PriceGrid.OffTickListener.IGNORE);
        mdSession = Mockito.mock(Session.class);
        Mockito.when(mdSession.id()).thenReturn(MD_SESSION_ID);
    }

    // ---- decoding ----------------------------------------------------------

    @Test
    void aSecurityStatusIsDecodedIntoATradingStatusForTheAgent() {
        kernel.setCurrentTime(2_500L);

        final Action action = deliver("55=AAPL|326=21|625=2|", false);

        assertThat(action).isEqualTo(Action.CONTINUE);
        assertThat(statuses()).containsExactly(new TradingStatusEvent(2_500L, "AAPL", 21, "2"));
        assertThat(mailbox.entries().get(mailbox.entries().size() - 1).target()).isEqualTo(AGENT);
    }

    @Test
    void aStatusWithoutTag326OrTag625IsToldAsSuch() {
        deliver("55=AAPL|", false);

        assertThat(statuses()).containsExactly(new TradingStatusEvent(1_000L, "AAPL", 0, null));
    }

    @Test
    void aResentStatusTheSessionMissedIsToldAndOneItTookInIsNot() {
        deliver("55=AAPL|326=21|", false);
        deliver("55=AAPL|326=17|", false);
        // Resent, number 1: taken in already, and, were it told, 21 after 17 would show.
        msgSeqNum = 1;
        deliver("55=AAPL|326=21|", true);
        // The market resends one the session never had, numbered after the last taken in.
        msgSeqNum = 5;
        deliver("55=AAPL|326=2|", true);

        assertThat(statuses()).extracting(TradingStatusEvent::securityTradingStatus).containsExactly(21, 17, 2);
        assertThat(decodeFailures.get()).isZero();
    }

    @Test
    void aStatusWithoutASymbolIsCountedAsUndecodableAndLaterOnesStillArrive() {
        final Action action = deliver("326=17|", false);

        assertThat(action).isEqualTo(Action.CONTINUE);
        assertThat(decodeFailures.get()).isEqualTo(1);
        deliver("55=AAPL|326=17|", false);
        assertThat(statuses()).hasSize(1);
    }

    // ---- which statuses the agent is told -----------------------------------

    @Test
    void aStatusForAnInstrumentTheAgentDoesNotSubscribeToIsNotTold() {
        connector.onTradingStatus(status("MSFT", 18, null), MD_SESSION_ID, false);

        assertThat(statuses()).isEmpty();
    }

    @Test
    void aStatusSentBeforeTheAgentSubscribedIsToldWhenItSubscribesOnce() {
        connector.onTradingStatus(status("MSFT", 2, null), OE_SESSION_ID, false);
        connector.onTradingStatus(status("MSFT", 21, null), OE_SESSION_ID, false);
        assertThat(statuses()).isEmpty();

        connector.subscribe(new MarketDataSubscriptionRequest(List.of("MSFT"), 1, true, false));
        connector.onTradingStatus(status("MSFT", 21, null), OE_SESSION_ID, false);

        assertThat(statuses()).extracting(TradingStatusEvent::instrument, TradingStatusEvent::securityTradingStatus)
                .containsExactly(tuple("MSFT", 21));
    }

    @Test
    void subscribingSubscribesToEachInstrumentsStatusOnTheOrderEntrySession() {
        final int before = oe.sent().size();

        connector.subscribe(new MarketDataSubscriptionRequest(List.of("MSFT", "IBM"), 1, true, false));

        final List<FixOutboundMessage> asked = oe.sent().subList(before, oe.sent().size());
        assertThat(asked).extracting(m -> ((FixOutboundMessage.SecurityStatusRequest) m).instrument())
                .containsExactly("MSFT", "IBM");
        assertThat(asked).extracting(m -> ((FixOutboundMessage.SecurityStatusRequest) m).securityStatusReqId())
                .doesNotHaveDuplicates();
        assertThat(asked).extracting(m -> ((FixOutboundMessage.SecurityStatusRequest) m).subscriptionType())
                .as("where each stands and every change after: 263=1")
                .containsOnly(FixOutboundMessage.SubscriptionType.SUBSCRIBE);
        assertThat(md.sent()).noneMatch(FixOutboundMessage.SecurityStatusRequest.class::isInstance);
    }

    @Test
    void aDeploymentMayPutTheStatusRequestsOnTheMarketDataSession() {
        final ArtioMarketConnector onMarketData = readyConnector(TradingStatusRequests.MARKET_DATA, null);
        final int before = oe.sent().size();

        onMarketData.subscribe(new MarketDataSubscriptionRequest(List.of("MSFT", "IBM"), 1, true, false));

        assertThat(statusRequests(md)).extracting(FixOutboundMessage.SecurityStatusRequest::instrument)
                .containsExactly("MSFT", "IBM");
        assertThat(oe.sent().subList(before, oe.sent().size())).isEmpty();

        // Order entry coming back leaves the subscriptions on market data in place: where each stands is asked.
        oe.setLoggedOn(false);
        onMarketData.onSessionStateChange(SessionRole.ORDER_ENTRY, false);
        oe.setLoggedOn(true);
        onMarketData.onSessionStateChange(SessionRole.ORDER_ENTRY, true);

        assertThat(statusRequests(md)).extracting(FixOutboundMessage.SecurityStatusRequest::subscriptionType)
                .containsExactly(FixOutboundMessage.SubscriptionType.SUBSCRIBE,
                        FixOutboundMessage.SubscriptionType.SUBSCRIBE,
                        FixOutboundMessage.SubscriptionType.SNAPSHOT, FixOutboundMessage.SubscriptionType.SNAPSHOT);
        assertThat(oe.sent()).noneMatch(FixOutboundMessage.SecurityStatusRequest.class::isInstance);
    }

    @Test
    void aDeploymentMayAskForSnapshotsOnlyAtSubscribeAndAfterEitherSessionComesBack() {
        final ArtioMarketConnector snapshots = readyConnector(TradingStatusRequests.ORDER_ENTRY, null);
        snapshots.setTradingStatusRequestType(TradingStatusRequestType.SNAPSHOT);

        snapshots.subscribe(new MarketDataSubscriptionRequest(List.of("MSFT"), 1, true, false));
        // The session carrying the requests comes back: a venue that refuses 263=1 is not sent one.
        oe.setLoggedOn(false);
        snapshots.onSessionStateChange(SessionRole.ORDER_ENTRY, false);
        oe.setLoggedOn(true);
        snapshots.onSessionStateChange(SessionRole.ORDER_ENTRY, true);
        // And the other one.
        md.setLoggedOn(false);
        snapshots.onSessionStateChange(SessionRole.MARKET_DATA, false);
        md.setLoggedOn(true);
        snapshots.onSessionStateChange(SessionRole.MARKET_DATA, true);
        snapshots.onMarketData(new MarketDataEvent(2_000L, "MSFT", List.of(), List.of(), 0L, 0L));

        assertThat(snapshots.state()).isEqualTo(MarketConnectorState.READY);
        assertThat(statusRequests(oe))
                .extracting(FixOutboundMessage.SecurityStatusRequest::instrument,
                        FixOutboundMessage.SecurityStatusRequest::subscriptionType)
                .as("at subscribe, after order entry came back, after market data came back: each 263=0")
                .containsExactly(tuple("MSFT", FixOutboundMessage.SubscriptionType.SNAPSHOT),
                        tuple("MSFT", FixOutboundMessage.SubscriptionType.SNAPSHOT),
                        tuple("MSFT", FixOutboundMessage.SubscriptionType.SNAPSHOT));
    }

    @Test
    void aDeploymentMaySendNoStatusRequestsAndStatusesSentUnaskedAreStillTold() {
        final ArtioMarketConnector asksNothing = readyConnector(TradingStatusRequests.NONE, null);

        asksNothing.subscribe(new MarketDataSubscriptionRequest(List.of("MSFT"), 1, true, false));
        oe.setLoggedOn(false);
        asksNothing.onSessionStateChange(SessionRole.ORDER_ENTRY, false);
        oe.setLoggedOn(true);
        asksNothing.onSessionStateChange(SessionRole.ORDER_ENTRY, true);
        asksNothing.onTradingStatus(status("MSFT", 17, null), MD_SESSION_ID, false);

        assertThat(asksNothing.state()).isEqualTo(MarketConnectorState.READY);
        assertThat(statusRequests(oe)).as("none on order entry").isEmpty();
        assertThat(statusRequests(md)).as("none on market data").isEmpty();
        assertThat(statuses()).extracting(TradingStatusEvent::instrument, TradingStatusEvent::securityTradingStatus)
                .containsExactly(tuple("MSFT", 17));
    }

    @Test
    void afterAnOrderEntryLogonNoStatusRequestGoesOutUntilTheCheckOfOrderEntryIsAnswered() {
        final DeterministicScheduler timer = new DeterministicScheduler();
        final ArtioMarketConnector checked = readyConnector(TradingStatusRequests.ORDER_ENTRY, timer);
        checked.onExecutionReport(rejectOf(lastCheck()));
        assertThat(checked.state()).isEqualTo(MarketConnectorState.READY);
        checked.subscribe(new MarketDataSubscriptionRequest(List.of("MSFT", "IBM"), 1, true, false));
        final int before = statusRequests(oe).size();

        oe.setLoggedOn(false);
        checked.onSessionStateChange(SessionRole.ORDER_ENTRY, false);
        oe.setLoggedOn(true);
        checked.onSessionStateChange(SessionRole.ORDER_ENTRY, true);

        assertThat(checked.state()).as("the check is not answered yet").isEqualTo(MarketConnectorState.DEGRADED);
        assertThat(statusRequests(oe)).as("none in the window after the logon").hasSize(before);

        checked.onExecutionReport(rejectOf(lastCheck()));

        assertThat(checked.state()).isEqualTo(MarketConnectorState.READY);
        assertThat(statusRequests(oe).subList(before, statusRequests(oe).size()))
                .extracting(FixOutboundMessage.SecurityStatusRequest::instrument,
                        FixOutboundMessage.SecurityStatusRequest::subscriptionType)
                .as("one for each instrument, once")
                .containsExactlyInAnyOrder(tuple("MSFT", FixOutboundMessage.SubscriptionType.SUBSCRIBE),
                        tuple("IBM", FixOutboundMessage.SubscriptionType.SUBSCRIBE));
    }

    @Test
    void aReconnectAsksAgainForEverySubscribedInstrumentsStatusOnceTheConnectorIsReady() {
        final int before = oe.sent().size();

        oe.setLoggedOn(false);
        connector.onSessionStateChange(SessionRole.ORDER_ENTRY, false);
        assertThat(connector.state()).isEqualTo(MarketConnectorState.DEGRADED);
        oe.setLoggedOn(true);
        connector.onSessionStateChange(SessionRole.ORDER_ENTRY, true);

        assertThat(connector.state()).isEqualTo(MarketConnectorState.READY);
        assertThat(oe.sent().subList(before, oe.sent().size()))
                .filteredOn(FixOutboundMessage.SecurityStatusRequest.class::isInstance)
                .extracting(m -> ((FixOutboundMessage.SecurityStatusRequest) m).instrument(),
                        m -> ((FixOutboundMessage.SecurityStatusRequest) m).subscriptionType())
                .as("the market's subscriptions went down with the session: subscribed anew")
                .containsExactly(tuple("AAPL", FixOutboundMessage.SubscriptionType.SUBSCRIBE));
    }

    @Test
    void aReconnectOfTheOtherSessionAsksWhereEachInstrumentStandsWithoutSubscribingAgain() {
        final int before = oe.sent().size();

        md.setLoggedOn(false);
        connector.onSessionStateChange(SessionRole.MARKET_DATA, false);
        md.setLoggedOn(true);
        connector.onSessionStateChange(SessionRole.MARKET_DATA, true);
        assertThat(oe.sent().subList(before, oe.sent().size())).as("not before READY again").isEmpty();
        connector.onMarketData(new MarketDataEvent(2_000L, "AAPL", List.of(), List.of(), 0L, 0L));

        assertThat(connector.state()).isEqualTo(MarketConnectorState.READY);
        assertThat(oe.sent().subList(before, oe.sent().size()))
                .extracting(m -> ((FixOutboundMessage.SecurityStatusRequest) m).instrument(),
                        m -> ((FixOutboundMessage.SecurityStatusRequest) m).subscriptionType())
                .as("its subscription on order entry is in place: a snapshot, 263=0")
                .containsExactly(tuple("AAPL", FixOutboundMessage.SubscriptionType.SNAPSHOT));
    }

    @Test
    void newsAfterACallDoesNotHideTheCallFromAnAgentThatSubscribesLater() {
        connector.onTradingStatus(status("MSFT", 21, null), OE_SESSION_ID, false);
        connector.onTradingStatus(status("MSFT", 7, null), OE_SESSION_ID, false);

        connector.subscribe(new MarketDataSubscriptionRequest(List.of("MSFT"), 1, true, false));

        assertThat(statuses()).extracting(TradingStatusEvent::securityTradingStatus).containsExactly(21);
    }

    @Test
    void anAnswerToTheConnectorsRequestDoesNotChooseTheSessionChangesAreTakenFrom() {
        // A market that answers on order entry and sends its changes on market data.
        connector.onTradingStatus(status("AAPL", 21, null), OE_SESSION_ID, true);
        connector.onTradingStatus(status("AAPL", 17, null), MD_SESSION_ID, false);
        connector.onTradingStatus(status("AAPL", 21, "4"), MD_SESSION_ID, false);

        assertThat(statuses()).extracting(TradingStatusEvent::securityTradingStatus).containsExactly(21, 17, 21);
    }

    @Test
    void anAnswerThatComesAfterAnUnaskedChangeIsNotTold() {
        connector.subscribe(new MarketDataSubscriptionRequest(List.of("MSFT"), 1, true, false));
        // The open's change, sent unasked, overtakes the answer to the request made at subscription.
        connector.onTradingStatus(status("MSFT", 17, null), MD_SESSION_ID, false);
        connector.onTradingStatus(status("MSFT", 21, null), OE_SESSION_ID, true);

        assertThat(statuses()).extracting(TradingStatusEvent::securityTradingStatus).containsExactly(17);
    }

    @Test
    void newsBetweenARequestAndItsAnswerDoesNotMakeTheAnswerStale() {
        connector.subscribe(new MarketDataSubscriptionRequest(List.of("MSFT"), 1, true, false));
        // An imbalance indication, sent unasked, says nothing of where the instrument stands.
        connector.onTradingStatus(status("MSFT", 7, null), MD_SESSION_ID, false);
        connector.onTradingStatus(status("MSFT", 21, null), OE_SESSION_ID, true);

        assertThat(statuses()).extracting(TradingStatusEvent::securityTradingStatus).containsExactly(7, 21);
    }

    @Test
    void newsOrAnUnknownStatusDoesNotChooseTheSessionPhasesAreTakenFrom() {
        connector.onTradingStatus(status("AAPL", 7, null), MD_SESSION_ID, false);
        connector.onTradingStatus(status("AAPL", 20, null), MD_SESSION_ID, false);
        // The first status that says a phase chooses: order entry.
        connector.onTradingStatus(status("AAPL", 17, null), OE_SESSION_ID, false);
        connector.onTradingStatus(status("AAPL", 21, null), MD_SESSION_ID, false);
        // And news from the other session, once one is chosen, is a copy of what the chosen one sends.
        connector.onTradingStatus(status("AAPL", 8, null), MD_SESSION_ID, false);

        assertThat(statuses()).extracting(TradingStatusEvent::securityTradingStatus).containsExactly(7, 20, 17);
    }

    @Test
    void aLaterStatusNamingAnAnsweredRequestIsAChangeOnTheSubscription() {
        // AGENT01-ST-1 is the request made when setUp subscribed to AAPL.
        deliver("55=AAPL|324=AGENT01-ST-1|326=21|", false);
        deliver("55=AAPL|324=AGENT01-ST-1|326=17|", false);
        // The change chose the market-data session it came on; order entry's copy, lagging, is not told.
        connector.onTradingStatus(status("AAPL", 21, null), OE_SESSION_ID, false);
        // And the change makes a late answer to a request made before it stale.
        deliver("55=AAPL|325=N|326=2|", false);

        assertThat(statuses()).extracting(TradingStatusEvent::securityTradingStatus).containsExactly(21, 17);
    }

    @Test
    void anAnswerIsReadFromItsRequestIdOrItsUnsolicitedIndicator() {
        deliver("55=AAPL|324=AGENT01-ST-1|326=21|", false);
        deliver("55=AAPL|325=N|326=18|", false);
        // Had either answer chosen the market-data session, this from order entry would be dropped.
        connector.onTradingStatus(status("AAPL", 17, null), OE_SESSION_ID, false);

        assertThat(statuses()).extracting(TradingStatusEvent::securityTradingStatus).containsExactly(21, 18, 17);
    }

    @Test
    void anInstrumentWhoseSubscriptionFailedIsStillToldItsStatus() {
        connector.subscribe(new MarketDataSubscriptionRequest(List.of("MSFT"), 1, true, false));
        final FixOutboundMessage.MarketDataRequest sent = md.sent().stream()
                .filter(FixOutboundMessage.MarketDataRequest.class::isInstance)
                .map(FixOutboundMessage.MarketDataRequest.class::cast)
                .filter(m -> m.instruments().contains("MSFT")).findFirst().orElseThrow();

        connector.onMarketDataRequestReject(sent.mdReqId(), "Unknown symbol: MSFT");
        connector.onTradingStatus(status("MSFT", 17, null), OE_SESSION_ID, false);

        assertThat(statuses()).extracting(TradingStatusEvent::instrument).containsExactly("MSFT");

        // And asked for again after a reconnect, once, with the subscription that did not fail.
        final int before = oe.sent().size();
        oe.setLoggedOn(false);
        connector.onSessionStateChange(SessionRole.ORDER_ENTRY, false);
        oe.setLoggedOn(true);
        connector.onSessionStateChange(SessionRole.ORDER_ENTRY, true);
        assertThat(oe.sent().subList(before, oe.sent().size()))
                .filteredOn(FixOutboundMessage.SecurityStatusRequest.class::isInstance)
                .extracting(m -> ((FixOutboundMessage.SecurityStatusRequest) m).instrument())
                .containsExactlyInAnyOrder("AAPL", "MSFT");
    }

    @Test
    void theSameStatusAgainIsNotToldButAChangeOfEitherTagIs() {
        connector.onTradingStatus(status("AAPL", 17, "1"), MD_SESSION_ID, false);
        connector.onTradingStatus(status("AAPL", 17, "1"), MD_SESSION_ID, false);
        connector.onTradingStatus(status("AAPL", 17, "3"), MD_SESSION_ID, false);
        connector.onTradingStatus(status("AAPL", 21, "3"), MD_SESSION_ID, false);

        assertThat(statuses())
                .extracting(TradingStatusEvent::securityTradingStatus, TradingStatusEvent::tradingSessionSubId)
                .containsExactly(tuple(17, "1"), tuple(17, "3"), tuple(21, "3"));
    }

    @Test
    void statusesSentOnBothSessionsAreTakenFromTheFirstToSendOneSoALaggingCopyIsNotTold() {
        connector.onTradingStatus(status("AAPL", 21, null), OE_SESSION_ID, false);
        connector.onTradingStatus(status("AAPL", 17, null), OE_SESSION_ID, false);
        // The market-data session lags: its copies of both come after.
        connector.onTradingStatus(status("AAPL", 21, null), MD_SESSION_ID, false);
        connector.onTradingStatus(status("AAPL", 17, null), MD_SESSION_ID, false);

        assertThat(statuses()).extracting(TradingStatusEvent::securityTradingStatus).containsExactly(21, 17);
    }

    @Test
    void afterASessionDropsTheNextSessionToSendIsTakenAndTheSameStatusIsStillNotToldAgain() {
        connector.onTradingStatus(status("AAPL", 17, null), OE_SESSION_ID, false);

        connector.onSessionStateChange(SessionRole.ORDER_ENTRY, false);
        connector.onTradingStatus(status("AAPL", 17, null), MD_SESSION_ID, false);
        connector.onTradingStatus(status("AAPL", 2, null), MD_SESSION_ID, false);
        connector.onTradingStatus(status("AAPL", 18, null), OE_SESSION_ID, false);

        assertThat(statuses()).extracting(TradingStatusEvent::securityTradingStatus).containsExactly(17, 2);
    }

    // ---- helpers -----------------------------------------------------------

    /**
     * A connector, READY, sending its status requests as {@code requests}
     * says, with order entry checked on {@code timer} if one is given. The
     * stub sessions and mailbox are setUp's, emptied.
     */
    private ArtioMarketConnector readyConnector(final TradingStatusRequests requests,
                                                final @Nullable DeterministicScheduler timer) {
        mailbox = new CapturingMailboxSink();
        oe = new StubSessionSender("AGENT01.OE");
        md = new StubSessionSender("AGENT01.MD");
        final ArtioMarketConnector made = new ArtioMarketConnector(AGENT, kernel, mailbox, oe, md);
        made.setTradingStatusRequests(requests);
        if (timer != null) {
            made.setOrderEntryConfirmation(timer, new OrderEntryConfirmPolicy(1_000_000L, 3));
        }
        made.connect();
        oe.setLoggedOn(true);
        made.onSessionStateChange(SessionRole.ORDER_ENTRY, true);
        md.setLoggedOn(true);
        made.onSessionStateChange(SessionRole.MARKET_DATA, true);
        return made;
    }

    private ClOrdId lastCheck() {
        final List<FixOutboundMessage.NewOrder> checks = oe.sent().stream()
                .filter(FixOutboundMessage.NewOrder.class::isInstance)
                .map(FixOutboundMessage.NewOrder.class::cast)
                .filter(order -> order.instrument().equals(ArtioMarketConnector.CHECK_SYMBOL))
                .toList();
        assertThat(checks).isNotEmpty();
        return checks.get(checks.size() - 1).clOrdId();
    }

    private static ExecutionReportEvent rejectOf(final ClOrdId id) {
        return new ExecutionReportEvent(1L, id, null, ArtioMarketConnector.CHECK_SYMBOL, Side.BUY,
                ExecType.REJECTED, 0L, 0L, 0L, 0L, "Unknown symbol");
    }

    private static List<FixOutboundMessage.SecurityStatusRequest> statusRequests(final StubSessionSender session) {
        return session.sent().stream()
                .filter(FixOutboundMessage.SecurityStatusRequest.class::isInstance)
                .map(FixOutboundMessage.SecurityStatusRequest.class::cast)
                .toList();
    }

    private static TradingStatusEvent status(final String symbol, final int status, final @Nullable String subId) {
        return new TradingStatusEvent(1L, symbol, status, subId);
    }

    private Action deliver(final String body, final boolean possDup) {
        final String resent = possDup ? "43=Y|122=20261007-11:59:00.000|" : "";
        final String message = "8=FIX.4.4|9=000|35=f|49=MARKET|56=AGENT01.MD|34=" + msgSeqNum++ + "|" + resent
                + "52=20261007-12:00:00.000|" + body + TRAILER;
        final byte[] bytes = message.replace('|', '\u0001').getBytes(StandardCharsets.US_ASCII);
        return handler.onMessage(new UnsafeBuffer(bytes), 0, bytes.length,
                1, mdSession, 0, SecurityStatusDecoder.MESSAGE_TYPE, 0L, 0L, new OnMessageInfo().isValid(true));
    }

    private List<TradingStatusEvent> statuses() {
        return mailbox.entries().stream()
                .map(CapturingMailboxSink.Enqueued::event)
                .filter(TradingStatusEvent.class::isInstance)
                .map(TradingStatusEvent.class::cast)
                .toList();
    }
}
