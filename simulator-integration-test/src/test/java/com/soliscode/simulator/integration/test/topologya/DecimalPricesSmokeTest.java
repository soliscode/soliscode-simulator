/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.integration.test.topologya;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;

import org.awaitility.Awaitility;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.soliscode.simulator.agent.api.Event;
import com.soliscode.simulator.agent.api.ExecType;
import com.soliscode.simulator.agent.api.ExecutionReportEvent;
import com.soliscode.simulator.agent.api.MarketDataEvent;
import com.soliscode.simulator.agent.api.MarketDataEvent.DepthLevel;
import com.soliscode.simulator.agent.api.MarketDataSubscriptionRequest;
import com.soliscode.simulator.agent.api.Order;
import com.soliscode.simulator.agent.api.OrderType;
import com.soliscode.simulator.agent.api.Side;
import com.soliscode.simulator.agent.api.TimeInForce;
import com.soliscode.simulator.connector.ArtioConnectorBootstrap.BootstrapConfig;
import com.soliscode.simulator.connector.ArtioMarketConnector;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Prices go to the market as decimals and come back as the same ticks
 * (T-0086), on ticks that are not a power of ten: 0.05 and 1/256 of a
 * point, against the embedded market, which holds them exactly (release
 * 0.1.24). The market's highest prices for them are 100 and 1,000
 * (application-topology-a.yml), so ticks sent as numbers, 401 nickels as
 * 401 and 25,476 256ths as 25476, would be refused and never trade: the
 * round trip alone, on one grid both ways, would not show it.
 */
final class DecimalPricesSmokeTest {

    private static final String NICKEL = TopologyAFixture.NICKEL_INSTRUMENT;
    private static final String BOND = TopologyAFixture.BOND_INSTRUMENT;
    /** 20.05 at a tick of 0.05. */
    private static final long NICKEL_PRICE = 401L;
    /** 99.515625, 99-16½ in 32nds, at a tick of 1/256. */
    private static final long BOND_BID = 25_476L;
    /** 99.51953125, an eighth of a 32nd above. */
    private static final long BOND_OFFER = 25_477L;
    private static final long WAIT_SECONDS = 15L;

    private final Queue<Event> delivered = new ConcurrentLinkedQueue<>();
    @Nullable private TopologyAFixture fixture;

    @BeforeEach
    void start() {
        // Without connectors: they deliver to what is in front of the ledger when they open.
        final TopologyAFixture f = TopologyAFixture.startWithoutConnectors(BootstrapConfig.defaults());
        fixture = f;
        f.tap(ledger -> (target, event) -> {
            delivered.add(event);
            ledger.enqueue(target, event);
        });
    }

    @Test
    void ordersOnANickelTickTradeAtTheirPriceAndComeBackInTheSameTicks() {
        final ArtioMarketConnector buyer = fixture().connector1();
        final ArtioMarketConnector seller = fixture().connector2();

        seller.submit(new Order(NICKEL, Side.SELL, OrderType.LIMIT, TimeInForce.DAY, 10, NICKEL_PRICE, null));
        buyer.submit(new Order(NICKEL, Side.BUY, OrderType.LIMIT, TimeInForce.DAY, 10, NICKEL_PRICE, null));

        final List<ExecutionReportEvent> fills = awaitFills(NICKEL, 2);
        assertThat(fills).extracting(ExecutionReportEvent::lastPriceTicks).containsOnly(NICKEL_PRICE);
        assertThat(fills).extracting(ExecutionReportEvent::lastQty).containsOnly(10L);
    }

    @Test
    void aBookAndATradeIn256thsOfAPointComeBackInTheSameTicks() {
        final ArtioMarketConnector buyer = fixture().connector1();
        final ArtioMarketConnector seller = fixture().connector2();
        buyer.subscribe(new MarketDataSubscriptionRequest(List.of(BOND), 5, true, false));

        seller.submit(new Order(BOND, Side.SELL, OrderType.LIMIT, TimeInForce.DAY, 3, BOND_OFFER, null));
        buyer.submit(new Order(BOND, Side.BUY, OrderType.LIMIT, TimeInForce.DAY, 2, BOND_BID, null));

        Awaitility.await("the book of resting orders")
                .atMost(WAIT_SECONDS, TimeUnit.SECONDS)
                .until(() -> lastBook(BOND).filter(b -> !b.bids().isEmpty() && !b.asks().isEmpty()).isPresent());
        final MarketDataEvent book = lastBook(BOND).orElseThrow();
        assertThat(book.bids()).containsExactly(new DepthLevel(BOND_BID, 2));
        assertThat(book.asks()).containsExactly(new DepthLevel(BOND_OFFER, 3));

        buyer.submit(new Order(BOND, Side.BUY, OrderType.LIMIT, TimeInForce.DAY, 1, BOND_OFFER, null));

        assertThat(awaitFills(BOND, 2)).extracting(ExecutionReportEvent::lastPriceTicks).containsOnly(BOND_OFFER);
        Awaitility.await("the trade in market data")
                .atMost(WAIT_SECONDS, TimeUnit.SECONDS)
                .until(() -> lastBook(BOND).filter(b -> b.lastTradePriceTicks() == BOND_OFFER).isPresent());
    }

    @AfterEach
    void stop() {
        final TopologyAFixture f = fixture;
        if (f == null) {
            return;
        }
        try {
            assertThat(f.inboundOffTickPrices()).as("prices that came back off the tick").isZero();
            assertThat(f.inboundDecodeFailures()).as("inbound messages that failed to decode").isZero();
        } finally {
            f.close();
        }
    }

    private TopologyAFixture fixture() {
        return Objects.requireNonNull(fixture, "fixture not started");
    }

    private List<ExecutionReportEvent> awaitFills(final String instrument, final int count) {
        Awaitility.await(count + " fills of " + instrument)
                .atMost(WAIT_SECONDS, TimeUnit.SECONDS)
                .until(() -> fills(instrument).size() >= count);
        return fills(instrument);
    }

    private List<ExecutionReportEvent> fills(final String instrument) {
        return delivered.stream()
                .filter(ExecutionReportEvent.class::isInstance)
                .map(ExecutionReportEvent.class::cast)
                .filter(r -> r.instrument().equals(instrument))
                .filter(r -> r.execType() == ExecType.TRADE || r.execType() == ExecType.FILL
                        || r.execType() == ExecType.PARTIAL_FILL)
                .toList();
    }

    private Optional<MarketDataEvent> lastBook(final String instrument) {
        @Nullable MarketDataEvent last = null;
        for (final Event event : delivered) {
            if (event instanceof MarketDataEvent md && md.instrument().equals(instrument)) {
                last = md;
            }
        }
        return Optional.ofNullable(last);
    }
}
