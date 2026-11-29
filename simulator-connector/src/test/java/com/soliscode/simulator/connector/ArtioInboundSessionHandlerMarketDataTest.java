/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.MarketDataEvent;
import com.soliscode.simulator.agent.api.MarketDataEvent.DepthLevel;
import com.soliscode.simulator.connector.artiogen.decoder.MarketDataIncrementalRefreshDecoder;
import com.soliscode.simulator.connector.artiogen.decoder.MarketDataRequestRejectDecoder;
import com.soliscode.simulator.connector.artiogen.decoder.MarketDataSnapshotFullRefreshDecoder;

import io.aeron.logbuffer.ControlledFragmentHandler.Action;
import uk.co.real_logic.artio.library.OnMessageInfo;
import uk.co.real_logic.artio.session.Session;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Tests the market-data path of {@link ArtioInboundSessionHandler}:
 * 35=W / 35=X arriving on a session are decoded and enqueued into the
 * owning agent's mailbox (F-003 R-08, AC-06), and undecodable messages
 * are dropped without disturbing the poll thread.
 */
final class ArtioInboundSessionHandlerMarketDataTest {

    private static final AgentId AGENT = new AgentId("AGENT01");
    private static final long MD_SESSION_ID = 7L;
    private static final long UNKNOWN_SESSION_ID = 99L;
    private static final String HEADER = "8=FIX.4.4|9=000|35=%s|49=MARKET|56=AGENT01.MD|34=7|52=20261007-12:00:00.000|";
    private static final String TRAILER = "10=000|";

    private CapturingMailboxSink mailbox;
    private FakeKernelHandle kernel;
    private final AtomicInteger decodeFailures = new AtomicInteger();
    private ArtioInboundSessionHandler handler;
    private Session mdSession;

    @BeforeEach
    void setUp() {
        mailbox = new CapturingMailboxSink();
        kernel = new FakeKernelHandle(1_000L);
        final ArtioMarketConnector connector = new ArtioMarketConnector(
                AGENT, kernel, mailbox,
                new StubSessionSender("AGENT01.OE"), new StubSessionSender("AGENT01.MD"));
        handler = new ArtioInboundSessionHandler(
                id -> id == MD_SESSION_ID ? connector : null,
                id -> { },
                decodeFailures::incrementAndGet,
                new InboundSequence(),
                () -> { },
                TestPrices.UNIT,
                PriceGrid.OffTickListener.IGNORE);
        mdSession = sessionWithId(MD_SESSION_ID);
    }

    @Test
    void shouldEnqueueMarketDataEventForSnapshot() {
        kernel.setCurrentTime(2_500L);
        final Action action = deliver(mdSession, "W", MarketDataSnapshotFullRefreshDecoder.MESSAGE_TYPE,
                "262=AGENT01-MD-1|83=1|55=AAPL|268=2|269=0|270=100|271=300|269=1|270=101|271=200|");

        assertThat(action).isEqualTo(Action.CONTINUE);
        final List<MarketDataEvent> events = marketDataEvents();
        assertThat(events).hasSize(1);
        final MarketDataEvent event = events.get(0);
        assertThat(mailbox.entries().get(0).target()).isEqualTo(AGENT);
        assertThat(event.deliveredAt()).isEqualTo(2_500L);
        assertThat(event.instrument()).isEqualTo("AAPL");
        assertThat(event.bids()).containsExactly(new DepthLevel(100, 300));
        assertThat(event.asks()).containsExactly(new DepthLevel(101, 200));
        assertThat(event.isMustDeliver()).isFalse();
    }

    @Test
    void shouldEnqueueMarketDataEventForIncrementalAppliedToSnapshot() {
        deliver(mdSession, "W", MarketDataSnapshotFullRefreshDecoder.MESSAGE_TYPE,
                "55=AAPL|268=1|269=0|270=100|271=300|");
        deliver(mdSession, "X", MarketDataIncrementalRefreshDecoder.MESSAGE_TYPE,
                "262=AGENT01-MD-1|83=2|268=1|279=0|269=1|55=AAPL|270=101|271=200|");

        final List<MarketDataEvent> events = marketDataEvents();
        assertThat(events).hasSize(2);
        assertThat(events.get(1).instrument()).isEqualTo("AAPL");
        assertThat(events.get(1).bids()).containsExactly(new DepthLevel(100, 300));
        assertThat(events.get(1).asks()).containsExactly(new DepthLevel(101, 200));
    }

    @Test
    void shouldDropMalformedMarketDataAndKeepDecodingLaterMessages() {
        final Action malformed = deliver(mdSession, "W", MarketDataSnapshotFullRefreshDecoder.MESSAGE_TYPE,
                "55=AAPL|268=1|269=0|270=not-a-price|271=300|");

        assertThat(malformed).isEqualTo(Action.CONTINUE);
        assertThat(marketDataEvents()).isEmpty();
        assertThat(decodeFailures.get()).isEqualTo(1);

        deliver(mdSession, "W", MarketDataSnapshotFullRefreshDecoder.MESSAGE_TYPE,
                "55=AAPL|268=1|269=0|270=100|271=300|");
        assertThat(marketDataEvents()).hasSize(1);
    }

    @Test
    void shouldDropMarketDataForUnknownSession() {
        final Action action = deliver(sessionWithId(UNKNOWN_SESSION_ID), "W",
                MarketDataSnapshotFullRefreshDecoder.MESSAGE_TYPE,
                "55=AAPL|268=1|269=0|270=100|271=300|");

        assertThat(action).isEqualTo(Action.CONTINUE);
        assertThat(mailbox.entries()).isEmpty();
    }

    @Test
    void shouldLogAndIgnoreMarketDataRequestReject() {
        final Action action = deliver(mdSession, "Y", MarketDataRequestRejectDecoder.MESSAGE_TYPE,
                "262=AGENT01-MD-1|281=0|58=Unknown symbol: ZZZZ|");

        assertThat(action).isEqualTo(Action.CONTINUE);
        assertThat(mailbox.entries()).isEmpty();
    }

    // ---- helpers -----------------------------------------------------------

    private Action deliver(final Session session, final String msgType,
                           final long packedMsgType, final String body) {
        final byte[] bytes = (String.format(HEADER, msgType) + body + TRAILER)
                .replace('|', '\u0001').getBytes(StandardCharsets.US_ASCII);
        return handler.onMessage(new UnsafeBuffer(bytes), 0, bytes.length,
                1, session, 0, packedMsgType, 0L, 0L, new OnMessageInfo().isValid(true));
    }

    private List<MarketDataEvent> marketDataEvents() {
        return mailbox.entries().stream()
                .map(CapturingMailboxSink.Enqueued::event)
                .filter(MarketDataEvent.class::isInstance)
                .map(MarketDataEvent.class::cast)
                .toList();
    }

    private static Session sessionWithId(final long id) {
        final Session session = Mockito.mock(Session.class);
        Mockito.when(session.id()).thenReturn(id);
        return session;
    }
}
