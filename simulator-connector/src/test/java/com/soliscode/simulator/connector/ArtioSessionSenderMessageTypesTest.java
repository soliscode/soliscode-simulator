/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Stream;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;

import com.soliscode.simulator.agent.api.ClOrdId;
import com.soliscode.simulator.agent.api.OrderType;
import com.soliscode.simulator.agent.api.QuoteId;
import com.soliscode.simulator.agent.api.QuoteReqId;
import com.soliscode.simulator.agent.api.QuoteStatusReqId;
import com.soliscode.simulator.agent.api.Side;
import com.soliscode.simulator.agent.api.TimeInForce;
import com.soliscode.simulator.connector.artiogen.builder.MarketDataRequestEncoder;
import com.soliscode.simulator.connector.artiogen.builder.NewOrderSingleEncoder;
import com.soliscode.simulator.connector.artiogen.builder.OrderCancelReplaceRequestEncoder;
import com.soliscode.simulator.connector.artiogen.builder.OrderCancelRequestEncoder;
import com.soliscode.simulator.connector.artiogen.builder.QuoteCancelEncoder;
import com.soliscode.simulator.connector.artiogen.builder.QuoteEncoder;
import com.soliscode.simulator.connector.artiogen.builder.QuoteRequestEncoder;
import com.soliscode.simulator.connector.artiogen.builder.QuoteRequestRejectEncoder;
import com.soliscode.simulator.connector.artiogen.builder.QuoteResponseEncoder;
import com.soliscode.simulator.connector.artiogen.builder.QuoteStatusRequestEncoder;
import com.soliscode.simulator.connector.artiogen.builder.SecurityStatusRequestEncoder;

import uk.co.real_logic.artio.builder.Encoder;
import uk.co.real_logic.artio.session.Session;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Every message a FIX 4.4 session sends goes out through the encoder of
 * its own message type, filled from the message: the sender's choice of
 * encoder, made once per message kind, on the path {@link
 * ArtioSessionSender#send} takes.
 */
final class ArtioSessionSenderMessageTypesTest {

    private static final String INSTRUMENT = "AAPL";

    static Stream<Arguments> messages() {
        final ClOrdId id = new ClOrdId("AGENT01-2");
        final ClOrdId orig = new ClOrdId("AGENT01-1");
        final QuoteReqId request = new QuoteReqId("R1");
        final QuoteId quote = new QuoteId("Q1");
        return Stream.of(
                Arguments.of(new FixOutboundMessage.NewOrder(id, INSTRUMENT, Side.BUY, OrderType.LIMIT,
                        TimeInForce.DAY, 100, 19_000, null), NewOrderSingleEncoder.class),
                Arguments.of(new FixOutboundMessage.OrderCancel(id, orig, INSTRUMENT, Side.SELL, 100),
                        OrderCancelRequestEncoder.class),
                Arguments.of(new FixOutboundMessage.OrderCancelReplaceRequest(id, orig, INSTRUMENT, Side.BUY,
                        OrderType.LIMIT, 50, 19_001), OrderCancelReplaceRequestEncoder.class),
                Arguments.of(new FixOutboundMessage.MarketDataRequest("AGENT01-MD-1", List.of(INSTRUMENT),
                        1, true, true, FixOutboundMessage.SubscriptionType.SUBSCRIBE), MarketDataRequestEncoder.class),
                Arguments.of(new FixOutboundMessage.SecurityStatusRequest("ST-1", INSTRUMENT,
                        FixOutboundMessage.SubscriptionType.SNAPSHOT), SecurityStatusRequestEncoder.class),
                Arguments.of(new FixOutboundMessage.QuoteRequest(request, INSTRUMENT, Side.BUY, 5_000),
                        QuoteRequestEncoder.class),
                Arguments.of(new FixOutboundMessage.QuoteResponse("QR-1", quote,
                        FixOutboundMessage.QuoteResponse.PASS, INSTRUMENT, Side.BUY, 5_000),
                        QuoteResponseEncoder.class),
                Arguments.of(new FixOutboundMessage.Quote(request, quote, INSTRUMENT, Side.BUY, 101, 5_000),
                        QuoteEncoder.class),
                Arguments.of(new FixOutboundMessage.QuoteCancel(request, quote, INSTRUMENT),
                        QuoteCancelEncoder.class),
                Arguments.of(new FixOutboundMessage.QuoteRequestReject(request, INSTRUMENT),
                        QuoteRequestRejectEncoder.class),
                Arguments.of(new FixOutboundMessage.QuoteStatusRequest(new QuoteStatusReqId("QS-1"), INSTRUMENT),
                        QuoteStatusRequestEncoder.class));
    }

    @ParameterizedTest
    @MethodSource("messages")
    void eachMessageIsSentThroughTheEncoderOfItsTypeFilledFromIt(final FixOutboundMessage message,
                                                                 final Class<? extends Encoder> expected) {
        final Session session = Mockito.mock(Session.class);
        final AtomicReference<Encoder> handed = new AtomicReference<>();
        final AtomicReference<String> written = new AtomicReference<>();
        Mockito.when(session.trySend(ArgumentMatchers.any(Encoder.class))).thenAnswer(invocation -> {
            final Encoder encoder = invocation.getArgument(0);
            handed.set(encoder);
            written.set(encoder.toString());
            return 1L;
        });
        final ArtioSessionSender sender = new ArtioSessionSender(session, "AGENT01.OE", new ReentrantLock(true),
                new LibraryLockTimes(), VenueClock.MACHINE, TestPrices.UNIT);

        final boolean accepted = sender.send(message);

        assertThat(accepted).isTrue();
        assertThat(handed.get()).isInstanceOf(expected);
        assertThat(written.get()).as("the encoder is filled from the message").contains(INSTRUMENT);
    }
}
