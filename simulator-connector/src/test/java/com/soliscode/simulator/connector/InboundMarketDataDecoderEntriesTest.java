/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.soliscode.simulator.agent.api.MarketDataEvent;
import com.soliscode.simulator.agent.api.MarketDataEvent.DepthLevel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link InboundMarketDataDecoder} on the entries of a message, on FIX
 * 4.4 and on FIX 5.0 SP2 alike: a message without {@code NoMDEntries}
 * (268), with fewer entries than it declares, or with an entry without
 * {@code MDEntryType} (269) is refused; an entry without price or size
 * where none is needed is read; and a level at no price, left out of
 * the book, is left out on each instrument it is shown for.
 */
final class InboundMarketDataDecoderEntriesTest {

    private static final String HEADER_44 =
            "8=FIX.4.4|9=000|35=%s|49=MARKET|56=AGENT01.MD|34=7|52=20261007-12:00:00.000|";
    private static final String HEADER_50 =
            "8=FIXT.1.1|9=000|35=%s|1128=9|49=MARKET|56=AGENT01.MD|34=7|52=20261119-12:00:00.000|";
    private static final String TRAILER = "10=000|";

    private final InboundMarketDataDecoder decoder =
            new InboundMarketDataDecoder(TestPrices.UNIT, PriceGrid.OffTickListener.IGNORE);

    // ---- what is refused, on each protocol ----------------------------------

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aMessageWithoutNoMdEntriesIsRefused(final boolean fix50Sp2) {
        assertThatThrownBy(() -> decode(fix50Sp2, false, "55=AAPL|"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("NoMDEntries (268)");
        assertThatThrownBy(() -> decode(fix50Sp2, true, "55=AAPL|"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("NoMDEntries (268)");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aMessageWithFewerEntriesThanItDeclaresIsRefused(final boolean fix50Sp2) {
        assertThatThrownBy(() -> decode(fix50Sp2, false, "268=2|279=0|269=0|55=AAPL|270=100|271=1|"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("fewer MD entries");
        assertThatThrownBy(() -> decode(fix50Sp2, true, "55=AAPL|268=2|269=0|270=100|271=1|"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("fewer MD entries");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void anIncrementalEntryWithoutAnEntryTypeIsRefused(final boolean fix50Sp2) {
        assertThatThrownBy(() -> decode(fix50Sp2, false, "268=1|279=0|55=AAPL|270=100|271=1|"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("no MDEntryType (269)");
    }

    @Test
    void aFix50Sp2SnapshotWithoutASymbolIsRefused() {
        assertThatThrownBy(() -> decode(true, true, "268=1|269=0|270=100|271=1|"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Symbol (55)");
    }

    // ---- what is read without a price or size ------------------------------

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aDeleteWithoutASizeRemovesTheLevel(final boolean fix50Sp2) {
        decode(fix50Sp2, true, "55=AAPL|268=2|269=0|270=100|271=5|269=0|270=99|271=7|");

        final MarketDataEvent event = decode(fix50Sp2, false, "268=1|279=2|269=0|55=AAPL|270=100|");

        assertThat(event.bids()).containsExactly(new DepthLevel(99, 7));
    }

    /** An entry type the connector does not model, here {@code B} (trade volume), needs neither price nor size. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void anEntryOfATypeNotModelledIsReadWithoutPriceOrSize(final boolean fix50Sp2) {
        final MarketDataEvent snapshot = decode(fix50Sp2, true, "55=AAPL|268=2|269=B|269=0|270=100|271=5|");
        final MarketDataEvent incremental = decode(fix50Sp2, false,
                "268=2|279=0|269=B|55=AAPL|279=0|269=1|55=AAPL|270=101|271=3|");

        assertThat(snapshot.bids()).containsExactly(new DepthLevel(100, 5));
        assertThat(incremental.bids()).containsExactly(new DepthLevel(100, 5));
        assertThat(incremental.asks()).containsExactly(new DepthLevel(101, 3));
    }

    // ---- levels at no price, across instruments ----------------------------

    @Test
    void aLevelAtNoPriceIsLeftOutOnEachInstrumentItIsShownFor() {
        final InboundMarketDataDecoder positive = new InboundMarketDataDecoder(PriceGrid.positive(Map.of(
                "AAPL", BigDecimal.ONE, "MSFT", BigDecimal.ONE, "IBM", BigDecimal.ONE)),
                PriceGrid.OffTickListener.IGNORE);

        final MarketDataEvent first = decodeWith(positive, "55=AAPL|268=1|269=0|270=0|271=5|");
        final MarketDataEvent bid = decodeWith(positive, "55=MSFT|268=2|269=0|270=0|271=5|269=1|270=3|271=2|");
        final MarketDataEvent offer = decodeWith(positive, "55=IBM|268=2|269=1|270=0|271=5|269=0|270=2|271=4|");

        assertThat(first.bids()).isEmpty();
        assertThat(bid.bids()).isEmpty();
        assertThat(bid.asks()).containsExactly(new DepthLevel(3, 2));
        assertThat(offer.asks()).isEmpty();
        assertThat(offer.bids()).containsExactly(new DepthLevel(2, 4));
        assertThat(positive.unpricedLevels()).isEqualTo(3L);
    }

    @Test
    void anOfferAtNoPriceIsLeftOutWhenItIsTheFirstLevelAtNoPriceTheSessionSees() {
        final InboundMarketDataDecoder positive = new InboundMarketDataDecoder(
                PriceGrid.positive(Map.of("AAPL", BigDecimal.ONE)), PriceGrid.OffTickListener.IGNORE);

        final MarketDataEvent event = decodeWith(positive, "55=AAPL|268=2|269=1|270=0|271=5|269=1|270=4|271=1|");

        assertThat(event.asks()).containsExactly(new DepthLevel(4, 1));
        assertThat(positive.unpricedLevels()).isEqualTo(1L);
    }

    // ---- helpers -----------------------------------------------------------

    private MarketDataEvent decode(final boolean fix50Sp2, final boolean snapshot, final String body) {
        final String header = fix50Sp2 ? HEADER_50 : HEADER_44;
        final DirectBuffer buffer = buffer(String.format(header, snapshot ? "W" : "X") + body + TRAILER);
        return decoder.decode(buffer, 0, buffer.capacity(), snapshot, 1L,
                fix50Sp2 ? WireProtocol.FIX_5_0_SP2 : WireProtocol.FIX_4_4);
    }

    private static MarketDataEvent decodeWith(final InboundMarketDataDecoder with, final String body) {
        final DirectBuffer buffer = buffer(String.format(HEADER_44, "W") + body + TRAILER);
        return with.decode(buffer, 0, buffer.capacity(), true, 1L);
    }

    private static DirectBuffer buffer(final String pipeDelimited) {
        return new UnsafeBuffer(pipeDelimited.replace('|', '\u0001').getBytes(StandardCharsets.US_ASCII));
    }
}
