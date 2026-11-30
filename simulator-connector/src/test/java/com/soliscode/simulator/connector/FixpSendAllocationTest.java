/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.soliscode.simulator.agent.api.ClOrdId;
import com.soliscode.simulator.agent.api.OrderType;
import com.soliscode.simulator.agent.api.Side;
import com.soliscode.simulator.agent.api.TimeInForce;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * F-003 R-33, AC-83: {@link FixpSessionSender#send}, given 10,000
 * messages built before it starts, after a warm-up, allocates nothing on
 * the sending thread. The claim is the session layer's: the connector
 * makes each message and its {@code ClOrdId}, as it does on FIX.
 */
final class FixpSendAllocationTest {

    private static final int MESSAGES = 10_000;
    private static final int WARM_UP_ROUNDS = 5;

    private final RecordingChannel channel = new RecordingChannel();
    private FixpIoLoop loop;
    private FixpSessionSender sender;

    @BeforeEach
    void setUp() throws IOException {
        loop = new FixpIoLoop(0);
        final PriceGrid prices = PriceGrid.of(Map.of("AAPL", new BigDecimal("0.01"), "BOND",
                new BigDecimal("0.00390625")));
        final ArtioConnectorBootstrap.BootstrapConfig config = ArtioConnectorBootstrap.BootstrapConfig.defaults()
                .withPrices(prices);
        final FixpSession session = new FixpSession("AGENT.OE",
                ArtioConnectorBootstrap.SessionEndpoint.fixp("127.0.0.1", 1, new FixpSettings("oe-sbe-v1")), loop,
                new FixpCounters(() -> { }, () -> { }, PriceGrid.OffTickListener.IGNORE), config, prices);
        final FixpConnection connection = new FixpConnection(session, 1, channel, new OeSbeV1Codec(prices),
                FixpConnection.MIN_SEND_BUFFER_BYTES, () -> { });
        connection.state(FixpState.ESTABLISHED);
        session.adoptForTest(connection);
        sender = new FixpSessionSender(session);
    }

    @AfterEach
    void tearDown() {
        loop.close();
    }

    @Test
    void sendingAllocatesNothingOnTheSendingThread() {
        final List<FixOutboundMessage> messages = messages();
        for (int round = 0; round < WARM_UP_ROUNDS; round++) {
            sendAll(messages);
        }
        final com.sun.management.ThreadMXBean threads =
                (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        final long before = threads.getCurrentThreadAllocatedBytes();

        final int sent = sendAll(messages);

        final long allocated = threads.getCurrentThreadAllocatedBytes() - before;
        assertThat(sent).isEqualTo(MESSAGES);
        assertThat(allocated).isZero();
    }

    private int sendAll(final List<FixOutboundMessage> messages) {
        int sent = 0;
        for (int i = 0; i < messages.size(); i++) {
            if (sender.send(messages.get(i))) {
                sent++;
            }
        }
        return sent;
    }

    private static List<FixOutboundMessage> messages() {
        final List<FixOutboundMessage> messages = new ArrayList<>(MESSAGES);
        for (int i = 0; i < MESSAGES; i++) {
            final ClOrdId id = new ClOrdId(Long.toString(100_000_000_000_000_000L + i));
            final ClOrdId orig = new ClOrdId(Long.toString(100_000_000_000_000_000L + i + MESSAGES));
            messages.add(switch (i % 3) {
                case 0 -> new FixOutboundMessage.NewOrder(id, "AAPL", Side.BUY, OrderType.LIMIT, TimeInForce.DAY,
                        100L, 26_501L + i, null);
                case 1 -> new FixOutboundMessage.OrderCancelReplaceRequest(id, orig, "BOND", Side.SELL,
                        OrderType.LIMIT, 200L, 25_476L);
                default -> new FixOutboundMessage.OrderCancel(id, orig, "AAPL", Side.BUY, 100L);
            });
        }
        return messages;
    }
}
