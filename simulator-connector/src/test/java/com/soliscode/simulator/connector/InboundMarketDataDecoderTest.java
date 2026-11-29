/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.Test;

import com.soliscode.simulator.agent.api.MarketDataEvent;
import com.soliscode.simulator.agent.api.MarketDataEvent.DepthLevel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Unit tests for {@link InboundMarketDataDecoder}. Messages are written
 * with {@code |} standing in for SOH and are shaped as the market's
 * {@code fix.4.4.standard} dialect emits them, which is the stock FIX
 * 4.4 layout plus a message-level {@code RptSeq} (83): 35=W names the
 * instrument once at message level, 35=X names it inside every entry
 * and leads every entry with {@code MDUpdateAction} (279).
 */
final class InboundMarketDataDecoderTest {

    private static final String HEADER = "8=FIX.4.4|9=000|35=%s|49=MARKET|56=AGENT01.MD|34=7|52=20261007-12:00:00.000|";
    private static final String TRAILER = "10=000|";

    private final InboundMarketDataDecoder decoder =
            new InboundMarketDataDecoder(TestPrices.UNIT, PriceGrid.OffTickListener.IGNORE);

    // ---- 35=W --------------------------------------------------------------

    @Test
    void shouldDecodeSnapshotWithMultiLevelDepth() {
        final MarketDataEvent event = snapshot(
                "262=AGENT01-MD-1|83=4|55=AAPL|268=4|"
                + "269=0|270=100|271=300|269=0|270=99|271=150|"
                + "269=1|270=101|271=200|269=1|270=102|271=50|", 5_000L);

        assertThat(event.deliveredAt()).isEqualTo(5_000L);
        assertThat(event.instrument()).isEqualTo("AAPL");
        assertThat(event.bids()).containsExactly(new DepthLevel(100, 300), new DepthLevel(99, 150));
        assertThat(event.asks()).containsExactly(new DepthLevel(101, 200), new DepthLevel(102, 50));
        assertThat(event.lastTradePriceTicks()).isZero();
        assertThat(event.lastTradeQty()).isZero();
        assertThat(event.isMustDeliver()).isFalse();
    }

    @Test
    void shouldLeaveOutBidsAndOffersBelowOneTickForAnInstrumentWithPositivePrices() {
        // T-0088: a venue may show a market-on-open order at 0; held, it would be the best offer, at nothing.
        final InboundMarketDataDecoder positive = new InboundMarketDataDecoder(
                PriceGrid.positive(Map.of("AAPL", BigDecimal.ONE)), PriceGrid.OffTickListener.IGNORE);

        final MarketDataEvent event = decodeWith(positive,
                "55=AAPL|268=4|269=0|270=100|271=300|269=0|270=0|271=50|"
                + "269=1|270=0|271=70|269=1|270=101|271=200|", true);

        assertThat(event.bids()).containsExactly(new DepthLevel(100, 300));
        assertThat(event.asks()).containsExactly(new DepthLevel(101, 200));
        assertThat(positive.unpricedLevels()).isEqualTo(2L);

        final MarketDataEvent added = decodeWith(positive, "268=2|279=0|269=1|55=AAPL|270=0|271=80|"
                + "279=0|269=1|55=AAPL|270=-1|271=10|", false);
        final MarketDataEvent deleted = decodeWith(positive, "268=1|279=2|269=1|55=AAPL|270=0|", false);

        assertThat(added.asks()).containsExactly(new DepthLevel(101, 200));
        assertThat(deleted.asks()).containsExactly(new DepthLevel(101, 200));
        assertThat(positive.unpricedLevels()).isEqualTo(5L);
    }

    @Test
    void shouldKeepLevelsAtZeroAndBelowForAnInstrumentWhosePricesMayBeNegative() {
        final MarketDataEvent event = snapshot(
                "55=AAPL|268=3|269=0|270=-5|271=300|269=1|270=0|271=70|269=1|270=3|271=200|", 1L);

        assertThat(event.bids()).containsExactly(new DepthLevel(-5, 300));
        assertThat(event.asks()).containsExactly(new DepthLevel(0, 70), new DepthLevel(3, 200));
        assertThat(decoder.unpricedLevels()).isZero();
    }

    @Test
    void shouldDecodeSnapshotOfEmptyBook() {
        final MarketDataEvent event = snapshot("262=R1|55=AAPL|268=0|", 1L);

        assertThat(event.instrument()).isEqualTo("AAPL");
        assertThat(event.bids()).isEmpty();
        assertThat(event.asks()).isEmpty();
    }

    @Test
    void shouldDecodeSnapshotWithOneEmptySide() {
        final MarketDataEvent event = snapshot("55=AAPL|268=1|269=1|270=101|271=200|", 1L);

        assertThat(event.bids()).isEmpty();
        assertThat(event.asks()).containsExactly(new DepthLevel(101, 200));
    }

    @Test
    void shouldOrderSnapshotLevelsBestFirstRegardlessOfWireOrder() {
        final MarketDataEvent event = snapshot(
                "55=AAPL|268=4|269=0|270=98|271=1|269=0|270=100|271=2|"
                + "269=1|270=105|271=3|269=1|270=101|271=4|", 1L);

        assertThat(event.bids()).containsExactly(new DepthLevel(100, 2), new DepthLevel(98, 1));
        assertThat(event.asks()).containsExactly(new DepthLevel(101, 4), new DepthLevel(105, 3));
    }

    @Test
    void shouldIgnoreEntryTypesTheConnectorDoesNotModel() {
        // 269=4 is an opening price: a valid FIX 4.4 entry type, but not part of the book.
        final MarketDataEvent event = snapshot(
                "55=AAPL|268=2|269=0|270=100|271=300|269=4|270=95|", 1L);

        assertThat(event.bids()).containsExactly(new DepthLevel(100, 300));
        assertThat(event.asks()).isEmpty();
    }

    @Test
    void shouldReplaceBookOnSecondSnapshot() {
        snapshot("55=AAPL|268=2|269=0|270=100|271=300|269=1|270=101|271=200|", 1L);
        final MarketDataEvent event = snapshot("55=AAPL|268=1|269=0|270=97|271=10|", 2L);

        assertThat(event.bids()).containsExactly(new DepthLevel(97, 10));
        assertThat(event.asks()).isEmpty();
    }

    @Test
    void shouldTakeLastTradeFromSnapshotTradeEntry() {
        // A full-refresh subscriber that listed Trade gets it as the last entry of each 35=W.
        final MarketDataEvent event = snapshot(
                "262=R1|83=9|55=AAPL|268=2|269=0|270=100|271=300|269=2|270=101|271=40|", 1L);

        assertThat(event.bids()).containsExactly(new DepthLevel(100, 300));
        assertThat(event.asks()).isEmpty();
        assertThat(event.lastTradePriceTicks()).isEqualTo(101L);
        assertThat(event.lastTradeQty()).isEqualTo(40L);
    }

    @Test
    void shouldAcceptWholeNumberPriceWrittenWithZeroFraction() {
        final MarketDataEvent event = snapshot("55=AAPL|268=1|269=0|270=100.00|271=300|", 1L);

        assertThat(event.bids()).containsExactly(new DepthLevel(100, 300));
    }

    @Test
    void shouldKeepBooksSeparatePerInstrument() {
        snapshot("55=AAPL|268=1|269=0|270=100|271=300|", 1L);
        final MarketDataEvent msft = snapshot("55=MSFT|268=1|269=1|270=400|271=20|", 2L);
        final MarketDataEvent aapl = incremental("268=1|279=0|269=1|55=AAPL|270=101|271=5|", 3L);

        assertThat(msft.instrument()).isEqualTo("MSFT");
        assertThat(msft.bids()).isEmpty();
        assertThat(msft.asks()).containsExactly(new DepthLevel(400, 20));
        assertThat(aapl.instrument()).isEqualTo("AAPL");
        assertThat(aapl.bids()).containsExactly(new DepthLevel(100, 300));
        assertThat(aapl.asks()).containsExactly(new DepthLevel(101, 5));
    }

    // ---- 35=X --------------------------------------------------------------

    @Test
    void shouldApplyIncrementalAddChangeAndDeleteToBook() {
        snapshot("55=AAPL|268=2|269=0|270=100|271=300|269=1|270=101|271=200|", 1L);

        final MarketDataEvent added = incremental(
                "262=R1|83=5|268=2|279=0|269=0|55=AAPL|270=99|271=150|279=0|269=1|55=AAPL|270=103|271=40|", 2L);
        assertThat(added.bids()).containsExactly(new DepthLevel(100, 300), new DepthLevel(99, 150));
        assertThat(added.asks()).containsExactly(new DepthLevel(101, 200), new DepthLevel(103, 40));

        final MarketDataEvent changed = incremental("268=1|279=1|269=0|55=AAPL|270=100|271=250|", 3L);
        assertThat(changed.bids()).containsExactly(new DepthLevel(100, 250), new DepthLevel(99, 150));

        final MarketDataEvent deleted = incremental("268=1|279=2|269=1|55=AAPL|270=101|271=0|", 4L);
        assertThat(deleted.asks()).containsExactly(new DepthLevel(103, 40));
        assertThat(deleted.bids()).containsExactly(new DepthLevel(100, 250), new DepthLevel(99, 150));
        assertThat(deleted.deliveredAt()).isEqualTo(4L);
    }

    @Test
    void shouldBuildBookFromIncrementalsWithoutPriorSnapshot() {
        final MarketDataEvent event = incremental("268=1|279=0|269=0|55=AAPL|270=100|271=300|", 1L);

        assertThat(event.instrument()).isEqualTo("AAPL");
        assertThat(event.bids()).containsExactly(new DepthLevel(100, 300));
        assertThat(event.asks()).isEmpty();
    }

    @Test
    void shouldDeleteLastLevelLeavingEmptySide() {
        snapshot("55=AAPL|268=1|269=0|270=100|271=300|", 1L);
        final MarketDataEvent event = incremental("268=1|279=2|269=0|55=AAPL|270=100|271=0|", 2L);

        assertThat(event.bids()).isEmpty();
        assertThat(event.asks()).isEmpty();
    }

    @Test
    void shouldTreatDeleteOfUnknownLevelAsNoOp() {
        snapshot("55=AAPL|268=1|269=0|270=100|271=300|", 1L);
        final MarketDataEvent event = incremental("268=1|279=2|269=0|55=AAPL|270=42|271=0|", 2L);

        assertThat(event.bids()).containsExactly(new DepthLevel(100, 300));
    }

    @Test
    void shouldRecordTradePrintAndCarryItOnLaterEvents() {
        snapshot("55=AAPL|268=1|269=0|270=100|271=300|", 1L);

        // A trade print is a 35=X with one 279=0 / 269=2 entry carrying the trade id in 278.
        final MarketDataEvent trade = incremental("262=R1|268=1|279=0|269=2|278=T77|55=AAPL|270=100|271=75|", 2L);
        assertThat(trade.lastTradePriceTicks()).isEqualTo(100L);
        assertThat(trade.lastTradeQty()).isEqualTo(75L);
        assertThat(trade.bids()).containsExactly(new DepthLevel(100, 300));

        final MarketDataEvent later = incremental("268=1|279=1|269=0|55=AAPL|270=100|271=225|", 3L);
        assertThat(later.lastTradePriceTicks()).isEqualTo(100L);
        assertThat(later.lastTradeQty()).isEqualTo(75L);
        assertThat(later.bids()).containsExactly(new DepthLevel(100, 225));
    }

    @Test
    void shouldReadInstrumentNamedOnlyOnFirstEntry() {
        final MarketDataEvent event = incremental(
                "83=4|268=2|279=0|269=0|55=AAPL|270=100|271=300|279=0|269=1|270=101|271=200|", 1L);

        assertThat(event.instrument()).isEqualTo("AAPL");
        assertThat(event.bids()).containsExactly(new DepthLevel(100, 300));
        assertThat(event.asks()).containsExactly(new DepthLevel(101, 200));
    }

    @Test
    void shouldDecodeMoreEntriesThanInitialScratchCapacity() {
        final StringBuilder body = new StringBuilder("268=40|");
        for (int i = 0; i < 40; i++) {
            body.append("279=0|269=0|55=AAPL|270=").append(1000 - i).append("|271=").append(i + 1).append('|');
        }
        final MarketDataEvent event = incremental(body.toString(), 1L);

        assertThat(event.bids()).hasSize(40);
        assertThat(event.bids().get(0)).isEqualTo(new DepthLevel(1000, 1));
        assertThat(event.bids().get(39)).isEqualTo(new DepthLevel(961, 40));
    }

    // ---- malformed input ---------------------------------------------------

    @Test
    void shouldRejectMessageWithoutSymbol() {
        assertThatThrownBy(() -> snapshot("268=1|269=0|270=100|271=300|", 1L))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("Symbol");
    }

    @Test
    void shouldRejectFewerEntriesThanDeclared() {
        assertThatThrownBy(() -> snapshot("55=AAPL|268=3|269=0|270=100|271=300|", 1L))
                .isInstanceOf(RuntimeException.class);
    }

    @Test
    void shouldRejectMessageWithoutEntryCount() {
        assertThatThrownBy(() -> snapshot("55=AAPL|", 1L))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("268");
    }

    @Test
    void shouldRejectIncrementalWithoutInstrument() {
        assertThatThrownBy(() -> incremental("268=1|279=0|269=0|270=100|271=300|", 1L))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("Symbol");
    }

    @Test
    void shouldReadDecimalPricesInTicksOfTheInstrumentsTick() {
        final InboundMarketDataDecoder bonds = new InboundMarketDataDecoder(
                PriceGrid.of(Map.of("UST10Y", new BigDecimal("0.00390625"))), PriceGrid.OffTickListener.IGNORE);

        final MarketDataEvent event = decodeWith(bonds,
                "55=UST10Y|268=3|269=0|270=99.515625|271=1000000|269=1|270=99.51953125|271=2000000|"
                        + "269=2|270=99.5|271=1000000|", true);

        assertThat(event.bids()).containsExactly(new DepthLevel(25476, 1_000_000));
        assertThat(event.asks()).containsExactly(new DepthLevel(25477, 2_000_000));
        assertThat(event.lastTradePriceTicks()).isEqualTo(25472);
    }

    @Test
    void shouldTakeAPriceOffTheTickAtTheNearestTickAndReportIt() {
        final List<String> offTicks = new ArrayList<>();
        final InboundMarketDataDecoder nickels = new InboundMarketDataDecoder(
                PriceGrid.of(Map.of("AAPL", new BigDecimal("0.05"))),
                (symbol, field, price, ticks) -> offTicks.add(symbol + " " + field + " " + price + " " + ticks));

        final MarketDataEvent event = decodeWith(nickels, "55=AAPL|268=1|269=0|270=100.26|271=300|", true);

        assertThat(event.bids()).containsExactly(new DepthLevel(2005, 300));
        assertThat(offTicks).containsExactly("AAPL MDEntryPx (270) 100.26 2005");
    }

    @Test
    void shouldRejectPricesForAnInstrumentWithoutATick() {
        final InboundMarketDataDecoder none =
                new InboundMarketDataDecoder(PriceGrid.NONE, PriceGrid.OffTickListener.IGNORE);

        assertThatThrownBy(() -> decodeWith(none, "55=AAPL|268=1|269=0|270=100|271=300|", true))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("no tick is known for AAPL");
    }

    @Test
    void shouldRejectNonNumericPrice() {
        assertThatThrownBy(() -> snapshot("55=AAPL|268=1|269=0|270=abc|271=300|", 1L))
                .isInstanceOf(RuntimeException.class);
    }

    @Test
    void shouldRejectBookEntryWithoutSize() {
        assertThatThrownBy(() -> snapshot("55=AAPL|268=1|269=0|270=100|", 1L))
                .isInstanceOf(RuntimeException.class);
    }

    @Test
    void shouldRejectNegativeSize() {
        assertThatThrownBy(() -> snapshot("55=AAPL|268=1|269=0|270=100|271=-5|", 1L))
                .isInstanceOf(RuntimeException.class);
    }

    @Test
    void shouldRejectIncrementalBookEntryWithoutUpdateAction() {
        assertThatThrownBy(() -> incremental("268=1|269=0|55=AAPL|270=100|271=300|", 1L))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("279");
    }

    @Test
    void shouldRejectMessageNamingTwoInstruments() {
        assertThatThrownBy(() -> incremental(
                "268=2|279=0|269=0|55=AAPL|270=100|271=300|279=0|269=0|55=MSFT|270=400|271=1|", 1L))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("instrument");
    }

    @Test
    void shouldRejectTruncatedMessage() {
        final DirectBuffer buffer = buffer(String.format(HEADER, "W") + "55=AAPL|268=1|269=0|270=10");
        assertThatThrownBy(() -> decoder.decode(buffer, 0, buffer.capacity(), true, 1L))
                .isInstanceOf(RuntimeException.class);
    }

    @Test
    void shouldLeaveBookUntouchedWhenMessageIsMalformed() {
        snapshot("55=AAPL|268=1|269=0|270=100|271=300|", 1L);

        // First entry is valid, second is not: nothing may be applied.
        assertThatThrownBy(() -> incremental(
                "268=2|279=0|269=0|55=AAPL|270=99|271=10|279=0|269=1|55=AAPL|270=bad|271=5|", 2L))
                .isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> snapshot("55=AAPL|268=2|269=0|270=50|271=1|", 3L))
                .isInstanceOf(RuntimeException.class);

        final MarketDataEvent event = incremental("268=1|279=0|269=1|55=AAPL|270=101|271=200|", 4L);
        assertThat(event.bids()).containsExactly(new DepthLevel(100, 300));
        assertThat(event.asks()).containsExactly(new DepthLevel(101, 200));
    }

    @Test
    void shouldDecodeMessageAtNonZeroBufferOffset() {
        final byte[] message = bytes(String.format(HEADER, "W") + "55=AAPL|268=1|269=0|270=100|271=300|" + TRAILER);
        final byte[] padded = new byte[message.length + 32];
        System.arraycopy(message, 0, padded, 17, message.length);

        final MarketDataEvent event = decoder.decode(new UnsafeBuffer(padded), 17, message.length, true, 1L);

        assertThat(event.bids()).containsExactly(new DepthLevel(100, 300));
    }

    // ---- helpers -----------------------------------------------------------

    private MarketDataEvent snapshot(final String body, final long deliveredAt) {
        final DirectBuffer buffer = buffer(String.format(HEADER, "W") + body + TRAILER);
        return decoder.decode(buffer, 0, buffer.capacity(), true, deliveredAt);
    }

    private MarketDataEvent incremental(final String body, final long deliveredAt) {
        final DirectBuffer buffer = buffer(String.format(HEADER, "X") + body + TRAILER);
        return decoder.decode(buffer, 0, buffer.capacity(), false, deliveredAt);
    }

    private static MarketDataEvent decodeWith(final InboundMarketDataDecoder with, final String body,
                                              final boolean snapshot) {
        final DirectBuffer buffer = buffer(String.format(HEADER, snapshot ? "W" : "X") + body + TRAILER);
        return with.decode(buffer, 0, buffer.capacity(), snapshot, 1L);
    }

    private static DirectBuffer buffer(final String pipeDelimited) {
        return new UnsafeBuffer(bytes(pipeDelimited));
    }

    private static byte[] bytes(final String pipeDelimited) {
        return pipeDelimited.replace('|', '\u0001').getBytes(StandardCharsets.US_ASCII);
    }
}
