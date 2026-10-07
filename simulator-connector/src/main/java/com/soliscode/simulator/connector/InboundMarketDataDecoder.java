package com.soliscode.simulator.connector;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.agrona.DirectBuffer;

import com.soliscode.simulator.agent.api.MarketDataEvent;
import com.soliscode.simulator.agent.api.MarketDataEvent.DepthLevel;

/**
 * Decodes inbound FIX market-data messages — {@code
 * MarketDataSnapshotFullRefresh} (35=W) and {@code
 * MarketDataIncrementalRefresh} (35=X) — into {@link MarketDataEvent}s.
 *
 * <p>Scans the raw tag=value bytes directly rather than using the
 * generated Artio decoders. The market's standard dialect carries
 * {@code Symbol} (55) at message level in 35=X, a non-standard {@code
 * RptSeq} (83) in both messages, and trade-print entries without
 * {@code MDUpdateAction} (279); the stock FIX 4.4 decoder skips the
 * message-level symbol as an unknown field, so it cannot recover the
 * instrument. The scanner accepts {@code Symbol} at either level.
 *
 * <p>Holds one book per instrument. A 35=W replaces the book; a 35=X
 * is applied to it as a delta. Every decoded message yields one event
 * carrying the full post-update book plus the most recent trade print
 * seen for that instrument ({@code 0 / 0} until one arrives), per the
 * {@link MarketDataEvent} v1 schema.
 *
 * <p>A message is validated in full before the book is touched, so a
 * malformed message is rejected with an {@link IllegalArgumentException}
 * and leaves the book unchanged.
 *
 * <p>Prices follow the connector's v1 convention (see {@link
 * ArtioSessionSender}): {@code priceTicks} is the wire-level integer
 * price. A wire price with a non-zero fractional part cannot be
 * represented and is rejected as malformed.
 *
 * <p>Not thread-safe. One instance per Artio session, owned by the
 * library poll thread. Steady-state decoding allocates only the
 * returned event and its level lists.
 */
final class InboundMarketDataDecoder {

    private static final int TAG_SYMBOL = 55;
    private static final int TAG_NO_MD_ENTRIES = 268;
    private static final int TAG_MD_ENTRY_TYPE = 269;
    private static final int TAG_MD_ENTRY_PX = 270;
    private static final int TAG_MD_ENTRY_SIZE = 271;
    private static final int TAG_MD_UPDATE_ACTION = 279;

    private static final byte SOH = 1;
    private static final byte EQUALS = '=';

    private static final byte ENTRY_TYPE_BID = '0';
    private static final byte ENTRY_TYPE_OFFER = '1';
    private static final byte ENTRY_TYPE_TRADE = '2';

    private static final byte ACTION_NEW = '0';
    private static final byte ACTION_CHANGE = '1';
    private static final byte ACTION_DELETE = '2';

    private static final byte UNSET = 0;
    private static final int NOT_SEEN = -1;
    private static final int INITIAL_ENTRIES = 16;

    private final List<InstrumentBook> books = new ArrayList<>();

    // Scratch state for the message being decoded.
    private byte[] entryAction = new byte[INITIAL_ENTRIES];
    private byte[] entryType = new byte[INITIAL_ENTRIES];
    private long[] entryPrice = new long[INITIAL_ENTRIES];
    private long[] entrySize = new long[INITIAL_ENTRIES];
    private boolean[] entryHasPrice = new boolean[INITIAL_ENTRIES];
    private boolean[] entryHasSize = new boolean[INITIAL_ENTRIES];
    private int entryCount;
    private int symbolOffset;
    private int symbolLength;
    private int declaredEntries;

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
     * @throws IllegalArgumentException if the message is malformed, in
     *         which case no book is modified
     */
    MarketDataEvent decode(final DirectBuffer buffer,
                           final int offset,
                           final int length,
                           final boolean snapshot,
                           final long deliveredAt) {
        scan(buffer, offset, length);
        validate(snapshot);

        final InstrumentBook book = bookFor(buffer);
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

    // ---- pass 1: scan ------------------------------------------------------

    private void scan(final DirectBuffer buffer, final int offset, final int length) {
        entryCount = 0;
        symbolOffset = NOT_SEEN;
        symbolLength = 0;
        declaredEntries = NOT_SEEN;

        final int end = offset + length;
        int position = offset;
        while (position < end) {
            final int equalsAt = indexOf(buffer, position, end, EQUALS);
            if (equalsAt < 0) {
                throw new IllegalArgumentException("field without '=' at offset " + (position - offset));
            }
            final int tag = parseTag(buffer, position, equalsAt);
            final int valueStart = equalsAt + 1;
            final int valueEnd = indexOf(buffer, valueStart, end, SOH);
            if (valueEnd < 0) {
                throw new IllegalArgumentException("unterminated field, tag " + tag);
            }
            onField(buffer, tag, valueStart, valueEnd);
            position = valueEnd + 1;
        }
    }

    private void onField(final DirectBuffer buffer, final int tag,
                         final int valueStart, final int valueEnd) {
        switch (tag) {
            case TAG_SYMBOL -> onSymbol(buffer, valueStart, valueEnd);
            case TAG_NO_MD_ENTRIES ->
                declaredEntries = Math.toIntExact(parseIntegral(buffer, valueStart, valueEnd, tag));
            case TAG_MD_UPDATE_ACTION -> {
                startEntry();
                entryAction[entryCount - 1] = singleByte(buffer, valueStart, valueEnd, tag);
            }
            case TAG_MD_ENTRY_TYPE -> {
                // 35=W entries and trade prints open with MDEntryType;
                // 35=X book entries open with MDUpdateAction.
                if (entryCount == 0 || entryType[entryCount - 1] != UNSET) {
                    startEntry();
                }
                entryType[entryCount - 1] = singleByte(buffer, valueStart, valueEnd, tag);
            }
            case TAG_MD_ENTRY_PX -> {
                final int entry = currentEntry(tag);
                entryPrice[entry] = parseIntegral(buffer, valueStart, valueEnd, tag);
                entryHasPrice[entry] = true;
            }
            case TAG_MD_ENTRY_SIZE -> {
                final int entry = currentEntry(tag);
                entrySize[entry] = parseIntegral(buffer, valueStart, valueEnd, tag);
                entryHasSize[entry] = true;
            }
            default -> {
                // Header, trailer, and fields this connector does not model.
            }
        }
    }

    private void onSymbol(final DirectBuffer buffer, final int valueStart, final int valueEnd) {
        final int len = valueEnd - valueStart;
        if (len == 0) {
            throw new IllegalArgumentException("empty Symbol (55)");
        }
        if (symbolOffset == NOT_SEEN) {
            symbolOffset = valueStart;
            symbolLength = len;
            return;
        }
        if (len != symbolLength || !regionEquals(buffer, symbolOffset, valueStart, len)) {
            throw new IllegalArgumentException("more than one instrument in a single message");
        }
    }

    private void startEntry() {
        if (entryCount == entryType.length) {
            final int grown = entryCount * 2;
            entryAction = Arrays.copyOf(entryAction, grown);
            entryType = Arrays.copyOf(entryType, grown);
            entryPrice = Arrays.copyOf(entryPrice, grown);
            entrySize = Arrays.copyOf(entrySize, grown);
            entryHasPrice = Arrays.copyOf(entryHasPrice, grown);
            entryHasSize = Arrays.copyOf(entryHasSize, grown);
        }
        entryAction[entryCount] = UNSET;
        entryType[entryCount] = UNSET;
        entryHasPrice[entryCount] = false;
        entryHasSize[entryCount] = false;
        entryCount++;
    }

    private int currentEntry(final int tag) {
        if (entryCount == 0) {
            throw new IllegalArgumentException("tag " + tag + " outside an MD entry");
        }
        return entryCount - 1;
    }

    // ---- pass 2: validate --------------------------------------------------

    private void validate(final boolean snapshot) {
        if (symbolOffset == NOT_SEEN) {
            throw new IllegalArgumentException("missing Symbol (55)");
        }
        if (declaredEntries != NOT_SEEN && declaredEntries != entryCount) {
            throw new IllegalArgumentException(
                    "NoMDEntries (268) is " + declaredEntries + " but " + entryCount + " entries present");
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
        if (!snapshot && entryAction[i] == ACTION_DELETE) {
            side.remove(entryPrice[i]);
        } else {
            side.upsert(entryPrice[i], entrySize[i]);
        }
    }

    private InstrumentBook bookFor(final DirectBuffer buffer) {
        for (int i = 0; i < books.size(); i++) {
            final InstrumentBook candidate = books.get(i);
            if (candidate.matches(buffer, symbolOffset, symbolLength)) {
                return candidate;
            }
        }
        final byte[] ascii = new byte[symbolLength];
        buffer.getBytes(symbolOffset, ascii);
        final InstrumentBook created = new InstrumentBook(ascii);
        books.add(created);
        return created;
    }

    // ---- byte-level helpers ------------------------------------------------

    private static int indexOf(final DirectBuffer buffer, final int from, final int to, final byte target) {
        for (int i = from; i < to; i++) {
            if (buffer.getByte(i) == target) {
                return i;
            }
        }
        return -1;
    }

    private static boolean regionEquals(final DirectBuffer buffer, final int a, final int b, final int len) {
        for (int i = 0; i < len; i++) {
            if (buffer.getByte(a + i) != buffer.getByte(b + i)) {
                return false;
            }
        }
        return true;
    }

    private static int parseTag(final DirectBuffer buffer, final int start, final int end) {
        if (start == end) {
            throw new IllegalArgumentException("empty tag");
        }
        int tag = 0;
        for (int i = start; i < end; i++) {
            final int digit = buffer.getByte(i) - '0';
            if (digit < 0 || digit > 9) {
                throw new IllegalArgumentException("non-numeric tag");
            }
            tag = Math.addExact(Math.multiplyExact(tag, 10), digit);
        }
        return tag;
    }

    private static byte singleByte(final DirectBuffer buffer, final int start, final int end, final int tag) {
        if (end - start != 1) {
            throw new IllegalArgumentException("tag " + tag + " must be a single character");
        }
        return buffer.getByte(start);
    }

    /**
     * Parse a FIX decimal whose value is a whole number: an optional
     * sign, digits, and an optional fractional part of zeros only.
     */
    private static long parseIntegral(final DirectBuffer buffer, final int start, final int end, final int tag) {
        int i = start;
        boolean negative = false;
        if (i < end && buffer.getByte(i) == '-') {
            negative = true;
            i++;
        }
        final int digitsStart = i;
        long value = 0L;
        while (i < end && buffer.getByte(i) != '.') {
            final int digit = buffer.getByte(i) - '0';
            if (digit < 0 || digit > 9) {
                throw new IllegalArgumentException("tag " + tag + " is not numeric");
            }
            value = Math.addExact(Math.multiplyExact(value, 10L), digit);
            i++;
        }
        if (i == digitsStart) {
            throw new IllegalArgumentException("tag " + tag + " has no integer digits");
        }
        for (i++; i < end; i++) {
            final byte b = buffer.getByte(i);
            if (b < '0' || b > '9') {
                throw new IllegalArgumentException("tag " + tag + " is not numeric");
            }
            if (b != '0') {
                throw new IllegalArgumentException(
                        "tag " + tag + " has a fractional value, which integer ticks cannot represent");
            }
        }
        return negative ? -value : value;
    }

    // ---- book state --------------------------------------------------------

    /** Book and last trade for one instrument on this session. */
    private static final class InstrumentBook {

        private final byte[] symbolAscii;
        private final String symbol;
        private final BookSide bids = new BookSide(true);
        private final BookSide asks = new BookSide(false);
        private long lastTradePriceTicks;
        private long lastTradeQty;

        InstrumentBook(final byte[] symbolAsciiArg) {
            this.symbolAscii = symbolAsciiArg;
            this.symbol = new String(symbolAsciiArg, StandardCharsets.US_ASCII);
        }

        boolean matches(final DirectBuffer buffer, final int offset, final int length) {
            if (length != symbolAscii.length) {
                return false;
            }
            for (int i = 0; i < length; i++) {
                if (buffer.getByte(offset + i) != symbolAscii[i]) {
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
