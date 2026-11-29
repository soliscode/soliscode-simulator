/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agents.core;

import java.util.ArrayList;
import java.util.List;

import org.jspecify.annotations.Nullable;

import com.soliscode.simulator.agent.api.QuoteId;

/**
 * The quotes a requester has been shown for one request, or one line of a
 * list, in the order they came (T-0087): each live until the market says
 * otherwise. Kept apart from {@link RfqRequesterAgent}, which holds one for
 * each instrument and touches it only from its handlers.
 */
final class RfqShownQuotes {

    /** A price where there is none. */
    static final long NONE = Long.MIN_VALUE;
    /** In place of a dealer's index: any dealer, or none. */
    static final int ANY_DEALER = Integer.MIN_VALUE;

    private final List<Shown> quotes = new ArrayList<>();

    /** Hold a quote shown, live; {@code dealer} is its dealer's index in the panel, or -1 for none. */
    void add(final QuoteId quote, final long price, final int dealer, final boolean requote) {
        final Shown added = new Shown(quote, price, dealer);
        added.requote = requote;
        quotes.add(added);
    }

    boolean isEmpty() {
        return quotes.isEmpty();
    }

    int size() {
        return quotes.size();
    }

    /** The {@code k}-th quote shown, from zero. */
    QuoteId quoteAt(final int k) {
        return quotes.get(k).quote;
    }

    /** The latest quote shown; there must be one. */
    QuoteId latest() {
        return quotes.get(quotes.size() - 1).quote;
    }

    void clear() {
        quotes.clear();
    }

    /** The best live quote for a buyer or a seller, the earliest of equals; null if none is live. */
    @Nullable Shown best(final boolean buying) {
        Shown best = null;
        for (final Shown s : quotes) {
            if (s.live && (best == null || (buying ? s.price < best.price : s.price > best.price))) {
                best = s;
            }
        }
        return best;
    }

    /**
     * The best price shown, live or not: by any dealer, with {@link #ANY_DEALER}, or else by the dealer of that
     * index in the panel; {@link #NONE} if none.
     */
    long bestPrice(final boolean buying, final int dealer) {
        long best = NONE;
        for (final Shown q : quotes) {
            final boolean better = best == NONE || (buying ? q.price < best : q.price > best);
            if ((dealer == ANY_DEALER || q.dealer == dealer) && better) {
                best = q.price;
            }
        }
        return best;
    }

    /** Whether the quote was a re-quote answering its counter (T-0121); false for one not shown. */
    boolean isRequote(final QuoteId quote) {
        for (final Shown s : quotes) {
            if (s.quote.equals(quote)) {
                return s.requote;
            }
        }
        return false;
    }

    /** Whether a quote shown under the id is held live. */
    boolean isLive(final QuoteId quote) {
        for (final Shown s : quotes) {
            if (s.quote.equals(quote) && s.live) {
                return true;
            }
        }
        return false;
    }

    /** Hold every quote shown under the id live, or not. */
    void setLive(final QuoteId quote, final boolean live) {
        for (final Shown s : quotes) {
            if (s.quote.equals(quote)) {
                s.live = live;
            }
        }
    }

    /** Hold no quote live. */
    void noneLive() {
        for (final Shown s : quotes) {
            s.live = false;
        }
    }

    /** A quote shown for a request. */
    static final class Shown {
        private final QuoteId quote;
        private final long price;
        /** Its dealer's index in the panel; -1 for none named, or one outside the panel. */
        private final int dealer;
        private boolean live = true;
        /** A re-quote answering its counter (T-0121). */
        private boolean requote;

        private Shown(final QuoteId quoteArg, final long priceArg, final int dealerArg) {
            this.quote = quoteArg;
            this.price = priceArg;
            this.dealer = dealerArg;
        }

        QuoteId quote() {
            return quote;
        }

        long price() {
            return price;
        }

        /** Whether it is a re-quote answering its counter (T-0121). */
        boolean requote() {
            return requote;
        }
    }
}
