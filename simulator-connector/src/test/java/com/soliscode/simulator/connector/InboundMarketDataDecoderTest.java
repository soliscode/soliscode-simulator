package com.soliscode.simulator.connector;

import java.nio.charset.StandardCharsets;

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
 * {@code fix.4.4.standard} dialect emits them: {@code MDReqID} (262)
 * and {@code RptSeq} (83) ahead of a message-level {@code Symbol} (55).
 */
final class InboundMarketDataDecoderTest {

    private static final String HEADER = "8=FIX.4.4|9=000|35=%s|49=MARKET|56=AGENT01.MD|34=7|52=20261007-12:00:00.000|";
    private static final String TRAILER = "10=000|";

    private final InboundMarketDataDecoder decoder = new InboundMarketDataDecoder();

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
    void shouldIgnoreTradingStatusRowInSnapshot() {
        // The market appends a 269=f row carrying 326 when the instrument is not in continuous trading.
        final MarketDataEvent event = snapshot(
                "55=AAPL|268=2|269=0|270=100|271=300|269=f|326=2|", 1L);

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
    void shouldAcceptWholeNumberPriceWrittenWithZeroFraction() {
        final MarketDataEvent event = snapshot("55=AAPL|268=1|269=0|270=100.00|271=300|", 1L);

        assertThat(event.bids()).containsExactly(new DepthLevel(100, 300));
    }

    @Test
    void shouldKeepBooksSeparatePerInstrument() {
        snapshot("55=AAPL|268=1|269=0|270=100|271=300|", 1L);
        final MarketDataEvent msft = snapshot("55=MSFT|268=1|269=1|270=400|271=20|", 2L);
        final MarketDataEvent aapl = incremental("55=AAPL|268=1|279=0|269=1|270=101|271=5|", 3L);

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
                "262=R1|83=5|55=AAPL|268=2|279=0|269=0|270=99|271=150|279=0|269=1|270=103|271=40|", 2L);
        assertThat(added.bids()).containsExactly(new DepthLevel(100, 300), new DepthLevel(99, 150));
        assertThat(added.asks()).containsExactly(new DepthLevel(101, 200), new DepthLevel(103, 40));

        final MarketDataEvent changed = incremental("55=AAPL|268=1|279=1|269=0|270=100|271=250|", 3L);
        assertThat(changed.bids()).containsExactly(new DepthLevel(100, 250), new DepthLevel(99, 150));

        final MarketDataEvent deleted = incremental("55=AAPL|268=1|279=2|269=1|270=101|271=0|", 4L);
        assertThat(deleted.asks()).containsExactly(new DepthLevel(103, 40));
        assertThat(deleted.bids()).containsExactly(new DepthLevel(100, 250), new DepthLevel(99, 150));
        assertThat(deleted.deliveredAt()).isEqualTo(4L);
    }

    @Test
    void shouldBuildBookFromIncrementalsWithoutPriorSnapshot() {
        final MarketDataEvent event = incremental("55=AAPL|268=1|279=0|269=0|270=100|271=300|", 1L);

        assertThat(event.instrument()).isEqualTo("AAPL");
        assertThat(event.bids()).containsExactly(new DepthLevel(100, 300));
        assertThat(event.asks()).isEmpty();
    }

    @Test
    void shouldDeleteLastLevelLeavingEmptySide() {
        snapshot("55=AAPL|268=1|269=0|270=100|271=300|", 1L);
        final MarketDataEvent event = incremental("55=AAPL|268=1|279=2|269=0|270=100|271=0|", 2L);

        assertThat(event.bids()).isEmpty();
        assertThat(event.asks()).isEmpty();
    }

    @Test
    void shouldTreatDeleteOfUnknownLevelAsNoOp() {
        snapshot("55=AAPL|268=1|269=0|270=100|271=300|", 1L);
        final MarketDataEvent event = incremental("55=AAPL|268=1|279=2|269=0|270=42|271=0|", 2L);

        assertThat(event.bids()).containsExactly(new DepthLevel(100, 300));
    }

    @Test
    void shouldRecordTradePrintAndCarryItOnLaterEvents() {
        snapshot("55=AAPL|268=1|269=0|270=100|271=300|", 1L);

        // Trade prints arrive as 35=X with a single 269=2 entry and no MDUpdateAction.
        final MarketDataEvent trade = incremental("262=R1|83=6|55=AAPL|268=1|269=2|270=100|271=75|", 2L);
        assertThat(trade.lastTradePriceTicks()).isEqualTo(100L);
        assertThat(trade.lastTradeQty()).isEqualTo(75L);
        assertThat(trade.bids()).containsExactly(new DepthLevel(100, 300));

        final MarketDataEvent later = incremental("55=AAPL|268=1|279=1|269=0|270=100|271=225|", 3L);
        assertThat(later.lastTradePriceTicks()).isEqualTo(100L);
        assertThat(later.lastTradeQty()).isEqualTo(75L);
        assertThat(later.bids()).containsExactly(new DepthLevel(100, 225));
    }

    @Test
    void shouldAcceptSymbolInsideEntriesAsStandardFix44PlacesIt() {
        final MarketDataEvent event = incremental(
                "268=2|279=0|269=0|55=AAPL|270=100|271=300|279=0|269=1|55=AAPL|270=101|271=200|", 1L);

        assertThat(event.instrument()).isEqualTo("AAPL");
        assertThat(event.bids()).containsExactly(new DepthLevel(100, 300));
        assertThat(event.asks()).containsExactly(new DepthLevel(101, 200));
    }

    @Test
    void shouldDecodeMoreEntriesThanInitialScratchCapacity() {
        final StringBuilder body = new StringBuilder("55=AAPL|268=40|");
        for (int i = 0; i < 40; i++) {
            body.append("279=0|269=0|270=").append(1000 - i).append("|271=").append(i + 1).append('|');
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
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Symbol");
    }

    @Test
    void shouldRejectEntryCountMismatch() {
        assertThatThrownBy(() -> snapshot("55=AAPL|268=3|269=0|270=100|271=300|", 1L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("268");
    }

    @Test
    void shouldRejectFractionalPrice() {
        assertThatThrownBy(() -> snapshot("55=AAPL|268=1|269=0|270=100.25|271=300|", 1L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("fractional");
    }

    @Test
    void shouldRejectNonNumericPrice() {
        assertThatThrownBy(() -> snapshot("55=AAPL|268=1|269=0|270=abc|271=300|", 1L))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void shouldRejectBookEntryWithoutSize() {
        assertThatThrownBy(() -> snapshot("55=AAPL|268=1|269=0|270=100|", 1L))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void shouldRejectNegativeSize() {
        assertThatThrownBy(() -> snapshot("55=AAPL|268=1|269=0|270=100|271=-5|", 1L))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void shouldRejectIncrementalBookEntryWithoutUpdateAction() {
        assertThatThrownBy(() -> incremental("55=AAPL|268=1|269=0|270=100|271=300|", 1L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("279");
    }

    @Test
    void shouldRejectMessageNamingTwoInstruments() {
        assertThatThrownBy(() -> incremental(
                "268=2|279=0|269=0|55=AAPL|270=100|271=300|279=0|269=0|55=MSFT|270=400|271=1|", 1L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("instrument");
    }

    @Test
    void shouldRejectTruncatedMessage() {
        final DirectBuffer buffer = buffer(String.format(HEADER, "W") + "55=AAPL|268=1|269=0|270=10");
        assertThatThrownBy(() -> decoder.decode(buffer, 0, buffer.capacity(), true, 1L))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void shouldLeaveBookUntouchedWhenMessageIsMalformed() {
        snapshot("55=AAPL|268=1|269=0|270=100|271=300|", 1L);

        // First entry is valid, second is not: nothing may be applied.
        assertThatThrownBy(() -> incremental(
                "55=AAPL|268=2|279=0|269=0|270=99|271=10|279=0|269=1|270=bad|271=5|", 2L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> snapshot("55=AAPL|268=2|269=0|270=50|271=1|", 3L))
                .isInstanceOf(IllegalArgumentException.class);

        final MarketDataEvent event = incremental("55=AAPL|268=1|279=0|269=1|270=101|271=200|", 4L);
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

    private static DirectBuffer buffer(final String pipeDelimited) {
        return new UnsafeBuffer(bytes(pipeDelimited));
    }

    private static byte[] bytes(final String pipeDelimited) {
        return pipeDelimited.replace('|', '\u0001').getBytes(StandardCharsets.US_ASCII);
    }
}
