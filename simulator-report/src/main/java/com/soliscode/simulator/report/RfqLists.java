package com.soliscode.simulator.report;

import java.util.List;

/**
 * RFQ lists over the whole run (T-0119, F-010 design, "Lists"): the
 * lists the clients sent, and how many dealers the market's lists traded
 * with. A list here is a list as the market named it to the dealers, the
 * {@code QuoteReqID} of a whole-list invitation; its dealers are those
 * with a fill on a quote they sent for one of its lines.
 *
 * @param listsSent    lists the clients sent
 * @param linesSent    their lines, in all
 * @param invitedWhole lists the market invited dealers to whole; none for a
 *                     market that invites line by line
 * @param tradedWith   of those, how many traded with 1, 2, 3 and 4 dealers,
 *                     and with 5 or more
 */
public record RfqLists(long listsSent, long linesSent, long invitedWhole, List<Long> tradedWith) {

    /** How many counts {@link #tradedWith} has: 1 to 4 dealers, and 5 or more. */
    public static final int TRADED_WITH_BUCKETS = 5;

    /** No list. */
    public static final RfqLists NONE = new RfqLists(0L, 0L, 0L, List.of(0L, 0L, 0L, 0L, 0L));

    public RfqLists {
        tradedWith = List.copyOf(tradedWith);
        if (tradedWith.size() != TRADED_WITH_BUCKETS) {
            throw new IllegalArgumentException("tradedWith needs " + TRADED_WITH_BUCKETS + " counts, had "
                    + tradedWith.size());
        }
    }

    /** The mean number of lines a list; {@code NaN} if none was sent. */
    public double meanLength() {
        return listsSent == 0L ? Double.NaN : (double) linesSent / listsSent;
    }

    /** How many lists traded with {@code dealers} dealers, 5 meaning 5 or more. */
    public long tradedWithDealers(final int dealers) {
        if (dealers < 1 || dealers > TRADED_WITH_BUCKETS) {
            throw new IllegalArgumentException("1 to " + TRADED_WITH_BUCKETS + " dealers, was " + dealers);
        }
        return tradedWith.get(dealers - 1);
    }
}
