/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.agrona.DirectBuffer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.simulator.agent.api.MarketDataEvent;
import com.soliscode.simulator.agent.api.MarketDataEvent.DepthLevel;
import com.soliscode.simulator.connector.artiogen.decoder.MarketDataIncrementalRefreshDecoder;
import com.soliscode.simulator.connector.artiogen.decoder.MarketDataSnapshotFullRefreshDecoder;

import uk.co.real_logic.artio.fields.DecimalFloat;
import uk.co.real_logic.artio.util.MutableAsciiBuffer;

/**
 * Decodes inbound FIX market-data messages — {@code
 * MarketDataSnapshotFullRefresh} (35=W) and {@code
 * MarketDataIncrementalRefresh} (35=X) — into {@link MarketDataEvent}s,
 * using the generated Artio FIX 4.4 decoders.
 *
 * <p>Holds one book per instrument. A 35=W replaces the book; a 35=X
 * is applied to it as a delta. Every decoded message yields one event
 * carrying the full post-update book plus the most recent trade seen
 * for that instrument ({@code 0 / 0} until one arrives), per the
 * {@link MarketDataEvent} v1 schema. Entry types other than bid, offer,
 * and trade are ignored.
 *
 * <p>A message is read out of the Artio decoder and validated in full
 * before the book is touched, so a malformed message is rejected with
 * a {@link RuntimeException} and leaves the book unchanged.
 *
 * <p>Prices arrive as venues send them, decimals in the instrument's
 * price unit, and are turned into whole ticks on the instrument's tick
 * from the {@link PriceGrid} (T-0086). A price off the tick is taken at
 * the nearest and reported to the {@link PriceGrid.OffTickListener}. A
 * priced message for an instrument the grid does not list is malformed.
 *
 * <p>For an instrument whose prices are positive ({@link
 * PriceGrid#positive}), a bid or offer below one tick is not held
 * (T-0088): no order can meet it. It is how a venue may show a market
 * order resting for a cross, which has no price; held, it would be the
 * best offer, at nothing. Each is counted ({@link #unpricedLevels()}),
 * and the first on the session logged at INFO, each instrument's first
 * at DEBUG. An instrument whose prices may
 * be zero or negative, such as a spread, keeps every level.
 *
 * <p>Not thread-safe. One instance per Artio session, owned by the
 * library poll thread. Steady-state decoding allocates only the
 * returned event and its level lists.
 */
final class InboundMarketDataDecoder {

    private static final Logger LOG = LoggerFactory.getLogger(InboundMarketDataDecoder.class);

    private static final byte ENTRY_TYPE_BID = '0';
    private static final byte ENTRY_TYPE_OFFER = '1';
    private static final byte ENTRY_TYPE_TRADE = '2';

    private static final byte ACTION_NEW = '0';
    private static final byte ACTION_CHANGE = '1';
    private static final byte ACTION_DELETE = '2';

    /** Artio's value for a char field that was not on the wire. */
    private static final char ARTIO_MISSING_CHAR = '\u0001';

    private static final byte UNSET = 0;
    private static final int INITIAL_ENTRIES = 16;
    private static final int INITIAL_SYMBOL_CHARS = 16;

    private final MarketDataSnapshotFullRefreshDecoder snapshotDecoder =
            new MarketDataSnapshotFullRefreshDecoder();
    private final MarketDataIncrementalRefreshDecoder incrementalDecoder =
            new MarketDataIncrementalRefreshDecoder();
    // FIX 5.0 SP2's, for a market-data session over FIXT.1.1 (F-003 R-32).
    private final com.soliscode.simulator.connector.artiogen.fix50sp2.decoder.MarketDataSnapshotFullRefreshDecoder
            snapshotDecoder50 =
            new com.soliscode.simulator.connector.artiogen.fix50sp2.decoder.MarketDataSnapshotFullRefreshDecoder();
    private final com.soliscode.simulator.connector.artiogen.fix50sp2.decoder.MarketDataIncrementalRefreshDecoder
            incrementalDecoder50 =
            new com.soliscode.simulator.connector.artiogen.fix50sp2.decoder.MarketDataIncrementalRefreshDecoder();
    private final MutableAsciiBuffer asciiBuffer = new MutableAsciiBuffer();
    private final DecimalFloat priceScratch = new DecimalFloat();
    private final List<InstrumentBook> books = new ArrayList<>();
    private final PriceGrid prices;
    private final PriceGrid.OffTickListener offTick;
    private long unpricedLevels;

    // Scratch state for the message being decoded.
    private byte[] entryAction = new byte[INITIAL_ENTRIES];
    private byte[] entryType = new byte[INITIAL_ENTRIES];
    private long[] entryPrice = new long[INITIAL_ENTRIES];
    private long[] entryPriceDigits = new long[INITIAL_ENTRIES];
    private int[] entryPriceScale = new int[INITIAL_ENTRIES];
    private long[] entrySize = new long[INITIAL_ENTRIES];
    private boolean[] entryHasPrice = new boolean[INITIAL_ENTRIES];
    private boolean[] entryHasSize = new boolean[INITIAL_ENTRIES];
    private int entryCount;
    private char[] symbol = new char[INITIAL_SYMBOL_CHARS];
    private int symbolLength;

    /**
     * @param pricesArg  each instrument's tick
     * @param offTickArg told of a price that is not a whole number of ticks
     */
    InboundMarketDataDecoder(final PriceGrid pricesArg, final PriceGrid.OffTickListener offTickArg) {
        this.prices = pricesArg;
        this.offTick = offTickArg;
    }

    /**
     * Decode one inbound market-data message and apply it to the book
     * of the instrument it names.
     *
     * @param buffer      buffer holding the complete FIX message
     * @param offset      offset of the first byte of the message
     * @param length      length of the message in bytes
     * @param snapshot    {@code true} for 35=W (replace the book),
     *                    {@code false} for 35=X (apply as a delta)
     * @param deliveredAt simulated time to stamp on the event
     * @return the post-update book as an event
     * @throws RuntimeException if the message is malformed, in which
     *         case no book is modified
     */
    MarketDataEvent decode(final DirectBuffer buffer,
                           final int offset,
                           final int length,
                           final boolean snapshot,
                           final long deliveredAt) {
        return decode(buffer, offset, length, snapshot, deliveredAt, WireProtocol.FIX_4_4);
    }

    /**
     * As the five-argument form, for a message in the given protocol: pass
     * 1 reads that protocol's decoder, and passes 2 and 3 are the same
     * whichever it is (F-003 R-32).
     */
    MarketDataEvent decode(final DirectBuffer buffer,
                           final int offset,
                           final int length,
                           final boolean snapshot,
                           final long deliveredAt,
                           final WireProtocol protocol) {
        entryCount = 0;
        symbolLength = 0;
        asciiBuffer.wrap(buffer);
        final boolean fix50Sp2 = protocol == WireProtocol.FIX_5_0_SP2;
        if (snapshot) {
            if (fix50Sp2) {
                readSnapshot50(offset, length);
            } else {
                readSnapshot(offset, length);
            }
        } else if (fix50Sp2) {
            readIncremental50(offset, length);
        } else {
            readIncremental(offset, length);
        }
        validate(snapshot);

        final InstrumentBook found = findBook();
        final PriceGrid.@Nullable Tick tick = found != null ? found.tick : prices.tick(symbolString());
        toTicks(tick);
        final InstrumentBook book = found != null ? found : createBook(tick);
        if (snapshot) {
            book.bids.clear();
            book.asks.clear();
        }
        for (int i = 0; i < entryCount; i++) {
            apply(book, i, snapshot);
        }
        return new MarketDataEvent(
                deliveredAt,
                book.symbol,
                book.bids.toLevels(),
                book.asks.toLevels(),
                book.lastTradePriceTicks,
                book.lastTradeQty);
    }

    // ---- pass 1: read the Artio decoder into scratch -----------------------

    private void readSnapshot(final int offset, final int length) {
        final MarketDataSnapshotFullRefreshDecoder d = snapshotDecoder;
        // Artio decoders keep optional-field flags across decode calls unless reset.
        d.reset();
        d.decode(asciiBuffer, offset, length);
        onSymbol(d.symbol(), d.symbolLength());

        final int declared = declaredEntries(d.hasNoMDEntriesGroupCounter()
                ? d.noMDEntriesGroupCounter() : -1);
        MarketDataSnapshotFullRefreshDecoder.MDEntriesGroupDecoder entry = d.mDEntriesGroup();
        for (int i = 0; i < declared; i++) {
            if (entry == null) {
                throw new IllegalArgumentException("fewer MD entries than NoMDEntries (268) declares");
            }
            final int slot = startEntry();
            entryType[slot] = charField(entry.mDEntryType());
            if (entry.hasMDEntryPx()) {
                readPrice(slot, entry.mDEntryPx());
            }
            if (entry.hasMDEntrySize()) {
                entrySize[slot] = FixDecimals.wholeNumber(entry.mDEntrySize(), "MDEntrySize (271)");
                entryHasSize[slot] = true;
            }
            entry = entry.next();
        }
    }

    private void readIncremental(final int offset, final int length) {
        final MarketDataIncrementalRefreshDecoder d = incrementalDecoder;
        d.reset();
        d.decode(asciiBuffer, offset, length);

        final int declared = declaredEntries(d.hasNoMDEntriesGroupCounter()
                ? d.noMDEntriesGroupCounter() : -1);
        MarketDataIncrementalRefreshDecoder.MDEntriesGroupDecoder entry = d.mDEntriesGroup();
        for (int i = 0; i < declared; i++) {
            if (entry == null) {
                throw new IllegalArgumentException("fewer MD entries than NoMDEntries (268) declares");
            }
            final int slot = startEntry();
            entryAction[slot] = charField(entry.mDUpdateAction());
            if (entry.hasMDEntryType()) {
                entryType[slot] = charField(entry.mDEntryType());
            }
            // FIX 4.4 names the instrument inside each 35=X entry.
            onSymbol(entry.symbol(), entry.symbolLength());
            if (entry.hasMDEntryPx()) {
                readPrice(slot, entry.mDEntryPx());
            }
            if (entry.hasMDEntrySize()) {
                entrySize[slot] = FixDecimals.wholeNumber(entry.mDEntrySize(), "MDEntrySize (271)");
                entryHasSize[slot] = true;
            }
            entry = entry.next();
        }
    }

    /** {@link #readSnapshot} for FIX 5.0 SP2: the same fields, the entries in its {@code MDFullGrp}. */
    private void readSnapshot50(final int offset, final int length) {
        final var d = snapshotDecoder50;
        d.reset();
        d.decode(asciiBuffer, offset, length);
        // Optional in FIX 5.0 SP2's codecs, whose accessor throws when it is absent; validate refuses no instrument.
        if (d.hasSymbol()) {
            onSymbol(d.symbol(), d.symbolLength());
        }

        final int declared = declaredEntries(d.hasNoMDEntriesGroupCounter()
                ? d.noMDEntriesGroupCounter() : -1);
        var entry = d.mDEntriesGroup();
        for (int i = 0; i < declared; i++) {
            if (entry == null) {
                throw new IllegalArgumentException("fewer MD entries than NoMDEntries (268) declares");
            }
            final int slot = startEntry();
            entryType[slot] = charField(entry.mDEntryType());
            if (entry.hasMDEntryPx()) {
                readPrice(slot, entry.mDEntryPx());
            }
            if (entry.hasMDEntrySize()) {
                entrySize[slot] = FixDecimals.wholeNumber(entry.mDEntrySize(), "MDEntrySize (271)");
                entryHasSize[slot] = true;
            }
            entry = entry.next();
        }
    }

    /** {@link #readIncremental} for FIX 5.0 SP2: the same fields, the entries in its {@code MDIncGrp}. */
    private void readIncremental50(final int offset, final int length) {
        final var d = incrementalDecoder50;
        d.reset();
        d.decode(asciiBuffer, offset, length);

        final int declared = declaredEntries(d.hasNoMDEntriesGroupCounter()
                ? d.noMDEntriesGroupCounter() : -1);
        var entry = d.mDEntriesGroup();
        for (int i = 0; i < declared; i++) {
            if (entry == null) {
                throw new IllegalArgumentException("fewer MD entries than NoMDEntries (268) declares");
            }
            final int slot = startEntry();
            entryAction[slot] = charField(entry.mDUpdateAction());
            if (entry.hasMDEntryType()) {
                entryType[slot] = charField(entry.mDEntryType());
            }
            // FIX 5.0 SP2 names the instrument inside a 35=X entry, in its Instrument component; an entry
            // without it takes the message's, as on FIX 4.4, and validate refuses a message that names none.
            if (entry.hasSymbol()) {
                onSymbol(entry.symbol(), entry.symbolLength());
            }
            if (entry.hasMDEntryPx()) {
                readPrice(slot, entry.mDEntryPx());
            }
            if (entry.hasMDEntrySize()) {
                entrySize[slot] = FixDecimals.wholeNumber(entry.mDEntrySize(), "MDEntrySize (271)");
                entryHasSize[slot] = true;
            }
            entry = entry.next();
        }
    }

    /** Keep a price's digits and scale; it is turned into ticks once the message's instrument is known. */
    private void readPrice(final int slot, final DecimalFloat price) {
        if (price.isNaNValue()) {
            throw new IllegalArgumentException("MDEntryPx (270) is not numeric");
        }
        entryPriceDigits[slot] = price.value();
        entryPriceScale[slot] = price.scale();
        entryHasPrice[slot] = true;
    }

    /** Turn each price read into whole ticks of the instrument's tick. */
    private void toTicks(final PriceGrid.@Nullable Tick tick) {
        for (int i = 0; i < entryCount; i++) {
            if (!entryHasPrice[i]) {
                continue;
            }
            if (tick == null) {
                throw new IllegalArgumentException("no tick is known for " + symbolString()
                        + ", so its prices cannot be read");
            }
            priceScratch.set(entryPriceDigits[i], entryPriceScale[i]);
            entryPrice[i] = tick.ticks(priceScratch, "MDEntryPx (270)", offTick);
        }
    }

    private String symbolString() {
        return new String(symbol, 0, symbolLength);
    }

    private static int declaredEntries(final int counter) {
        if (counter < 0) {
            throw new IllegalArgumentException("missing NoMDEntries (268)");
        }
        return counter;
    }

    /** Record the message's instrument; every mention must name the same one. */
    private void onSymbol(final char[] chars, final int length) {
        if (length == 0) {
            return;
        }
        if (symbolLength == 0) {
            if (symbol.length < length) {
                symbol = new char[length];
            }
            System.arraycopy(chars, 0, symbol, 0, length);
            symbolLength = length;
            return;
        }
        if (length != symbolLength || !Arrays.equals(chars, 0, length, symbol, 0, length)) {
            throw new IllegalArgumentException("more than one instrument in a single message");
        }
    }

    private int startEntry() {
        if (entryCount == entryType.length) {
            final int grown = entryCount * 2;
            entryAction = Arrays.copyOf(entryAction, grown);
            entryType = Arrays.copyOf(entryType, grown);
            entryPrice = Arrays.copyOf(entryPrice, grown);
            entryPriceDigits = Arrays.copyOf(entryPriceDigits, grown);
            entryPriceScale = Arrays.copyOf(entryPriceScale, grown);
            entrySize = Arrays.copyOf(entrySize, grown);
            entryHasPrice = Arrays.copyOf(entryHasPrice, grown);
            entryHasSize = Arrays.copyOf(entryHasSize, grown);
        }
        entryAction[entryCount] = UNSET;
        entryType[entryCount] = UNSET;
        entryHasPrice[entryCount] = false;
        entryHasSize[entryCount] = false;
        return entryCount++;
    }

    private static byte charField(final char value) {
        return value == ARTIO_MISSING_CHAR ? UNSET : (byte) value;
    }

    // ---- pass 2: validate --------------------------------------------------

    private void validate(final boolean snapshot) {
        if (symbolLength == 0) {
            throw new IllegalArgumentException("missing Symbol (55)");
        }
        for (int i = 0; i < entryCount; i++) {
            validateEntry(i, snapshot);
        }
    }

    private void validateEntry(final int i, final boolean snapshot) {
        final byte type = entryType[i];
        if (type == UNSET) {
            throw new IllegalArgumentException("MD entry " + i + " has no MDEntryType (269)");
        }
        if (entryHasSize[i] && entrySize[i] < 0L) {
            throw new IllegalArgumentException("MD entry " + i + " has negative MDEntrySize (271)");
        }
        if (type == ENTRY_TYPE_TRADE) {
            requirePriceAndSize(i);
            return;
        }
        if (type != ENTRY_TYPE_BID && type != ENTRY_TYPE_OFFER) {
            // Status rows and other entry types are not modelled.
            return;
        }
        if (snapshot) {
            requirePriceAndSize(i);
            return;
        }
        final byte action = entryAction[i];
        if (action == ACTION_DELETE) {
            if (!entryHasPrice[i]) {
                throw new IllegalArgumentException("MD entry " + i + " deletes a level without MDEntryPx (270)");
            }
        } else if (action == ACTION_NEW || action == ACTION_CHANGE) {
            requirePriceAndSize(i);
        } else {
            throw new IllegalArgumentException(
                    "MD entry " + i + " has missing or unknown MDUpdateAction (279)");
        }
    }

    private void requirePriceAndSize(final int i) {
        if (!entryHasPrice[i] || !entryHasSize[i]) {
            throw new IllegalArgumentException(
                    "MD entry " + i + " is missing MDEntryPx (270) or MDEntrySize (271)");
        }
    }

    // ---- pass 3: apply -----------------------------------------------------

    private void apply(final InstrumentBook book, final int i, final boolean snapshot) {
        final byte type = entryType[i];
        if (type == ENTRY_TYPE_TRADE) {
            book.lastTradePriceTicks = entryPrice[i];
            book.lastTradeQty = entrySize[i];
            return;
        }
        final BookSide side;
        if (type == ENTRY_TYPE_BID) {
            side = book.bids;
        } else if (type == ENTRY_TYPE_OFFER) {
            side = book.asks;
        } else {
            return;
        }
        if (book.tick != null && book.tick.positive() && entryPrice[i] < 1L) {
            // Not a level an order can meet: a market order resting for a cross, as some venues show one.
            unpricedLevels++;
            if (!book.unpricedLogged) {
                book.unpricedLogged = true;
                // The first on the session at INFO, each instrument's first after it at DEBUG: a session
                // subscribing to thousands would otherwise log thousands of lines.
                if (unpricedLevels == 1L) {
                    LOG.info("Market data for {} shows a {} at a price of {} ticks; such levels are not held, "
                            + "as no order can meet them (later instruments are logged at DEBUG)", book.symbol,
                            type == ENTRY_TYPE_BID ? "bid" : "offer", entryPrice[i]);
                } else {
                    LOG.debug("Market data for {} shows a {} at a price of {} ticks; not held", book.symbol,
                            type == ENTRY_TYPE_BID ? "bid" : "offer", entryPrice[i]);
                }
            }
            return;
        }
        if (!snapshot && entryAction[i] == ACTION_DELETE) {
            side.remove(entryPrice[i]);
        } else {
            side.upsert(entryPrice[i], entrySize[i]);
        }
    }

    /** How many bids and offers below one tick, of instruments with positive prices, have been left out. */
    long unpricedLevels() {
        return unpricedLevels;
    }

    private @Nullable InstrumentBook findBook() {
        for (int i = 0; i < books.size(); i++) {
            final InstrumentBook candidate = books.get(i);
            if (candidate.matches(symbol, symbolLength)) {
                return candidate;
            }
        }
        return null;
    }

    private InstrumentBook createBook(final PriceGrid.@Nullable Tick tick) {
        final InstrumentBook created = new InstrumentBook(symbolString(), tick);
        books.add(created);
        return created;
    }

    // ---- book state --------------------------------------------------------

    /** Book and last trade for one instrument on this session. */
    private static final class InstrumentBook {

        private final String symbol;
        private final PriceGrid.@Nullable Tick tick;
        private final BookSide bids = new BookSide(true);
        private final BookSide asks = new BookSide(false);
        private long lastTradePriceTicks;
        private long lastTradeQty;
        private boolean unpricedLogged;

        InstrumentBook(final String symbolArg, final PriceGrid.@Nullable Tick tickArg) {
            this.symbol = symbolArg;
            this.tick = tickArg;
        }

        boolean matches(final char[] chars, final int length) {
            if (length != symbol.length()) {
                return false;
            }
            for (int i = 0; i < length; i++) {
                if (chars[i] != symbol.charAt(i)) {
                    return false;
                }
            }
            return true;
        }
    }

    /** One side of a book, held best-first in parallel primitive arrays. */
    private static final class BookSide {

        private static final int INITIAL_LEVELS = 8;

        private final boolean descending;
        private long[] prices = new long[INITIAL_LEVELS];
        private long[] quantities = new long[INITIAL_LEVELS];
        private int count;

        BookSide(final boolean descendingArg) {
            this.descending = descendingArg;
        }

        void clear() {
            count = 0;
        }

        /** Set the quantity at a price level; a zero quantity removes it. */
        void upsert(final long price, final long quantity) {
            if (quantity == 0L) {
                remove(price);
                return;
            }
            int i = 0;
            while (i < count && isBetter(prices[i], price)) {
                i++;
            }
            if (i < count && prices[i] == price) {
                quantities[i] = quantity;
                return;
            }
            if (count == prices.length) {
                prices = Arrays.copyOf(prices, count * 2);
                quantities = Arrays.copyOf(quantities, count * 2);
            }
            System.arraycopy(prices, i, prices, i + 1, count - i);
            System.arraycopy(quantities, i, quantities, i + 1, count - i);
            prices[i] = price;
            quantities[i] = quantity;
            count++;
        }

        /** Remove a price level; a no-op if the level is not held. */
        void remove(final long price) {
            for (int i = 0; i < count; i++) {
                if (prices[i] == price) {
                    System.arraycopy(prices, i + 1, prices, i, count - i - 1);
                    System.arraycopy(quantities, i + 1, quantities, i, count - i - 1);
                    count--;
                    return;
                }
            }
        }

        List<DepthLevel> toLevels() {
            if (count == 0) {
                return List.of();
            }
            final DepthLevel[] levels = new DepthLevel[count];
            for (int i = 0; i < count; i++) {
                levels[i] = new DepthLevel(prices[i], quantities[i]);
            }
            return List.of(levels);
        }

        private boolean isBetter(final long held, final long candidate) {
            return descending ? held > candidate : held < candidate;
        }
    }
}
