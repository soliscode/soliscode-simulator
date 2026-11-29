/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agents.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

import org.agrona.collections.Object2IntHashMap;
import org.jspecify.annotations.Nullable;

import com.soliscode.simulator.agent.api.QuoteStatusReqId;

/**
 * One RFQ kind's recovery after its order-entry session came back
 * (T-0131, F-005 R-18): the items it held at that {@code READY}, keyed by
 * their request's {@code QuoteReqID}, the status requests it sent for
 * their instruments, and which items are settled.
 *
 * <p>Owned by one agent and touched only from its handlers, so it has no
 * locks. What an answer decides is the kind's; this holds the
 * bookkeeping the requester and the dealer share.
 */
final class RfqRecovery {

    /** The wakeup at which the recovery ends, {@code status_wait} after the asks. */
    static final String STATUS_TAG = "rfq-status";

    private static final int MISSING = -1;

    private final Map<String, Item> items = new LinkedHashMap<>();
    private final Object2IntHashMap<String> asks = new Object2IntHashMap<>(MISSING);
    private long endsAt = Long.MAX_VALUE;

    /** Hold an item, unsettled, in an instrument. */
    void hold(final String item, final int instrument) {
        items.put(item, new Item(instrument));
    }

    /** Whether it holds no item. */
    boolean isEmpty() {
        return items.isEmpty();
    }

    /** The instruments with an item, in index order. */
    List<Integer> instruments() {
        final TreeSet<Integer> each = new TreeSet<>();
        for (final Item item : items.values()) {
            each.add(item.instrument);
        }
        return new ArrayList<>(each);
    }

    /** A status request sent for an instrument. */
    void asked(final QuoteStatusReqId id, final int instrument) {
        asks.put(id.value(), instrument);
    }

    /** Whether any status request was sent. */
    boolean askedAny() {
        return !asks.isEmpty();
    }

    /** The instrument a status request of this recovery's was for, or -1 if the id is not one of its. */
    int instrumentAskedUnder(final String statusRequest) {
        return asks.getValue(statusRequest);
    }

    /** When the wait ends, in simulated time. */
    long endsAt() {
        return endsAt;
    }

    void endsAt(final long at) {
        this.endsAt = at;
    }

    /** Whether the item is one of this recovery's. */
    boolean holds(final String item) {
        return items.containsKey(item);
    }

    /** Whether the item is one of this recovery's and not yet settled: nothing is sent about it. */
    boolean isHeld(final String item) {
        final Item it = items.get(item);
        return it != null && !it.settled;
    }

    /** Whether the item is one of this recovery's and settled. */
    boolean isSettled(final String item) {
        final Item it = items.get(item);
        return it != null && it.settled;
    }

    /** Settle an item: from now on the kind handles it as usual. */
    void settle(final String item) {
        final Item it = items.get(item);
        if (it != null) {
            it.settled = true;
        }
    }

    /** The item has ended: the recovery settles it no further. */
    void forget(final String item) {
        items.remove(item);
    }

    /** Note that an answer said the item itself is open (the dealer's invitation answered 0). */
    void noteOpen(final String item) {
        final Item it = items.get(item);
        if (it != null) {
            it.reportedOpen = true;
        }
    }

    /** Whether an answer said the item itself is open. */
    boolean reportedOpen(final String item) {
        final Item it = items.get(item);
        return it != null && it.reportedOpen;
    }

    /** The unsettled items in an instrument, in the order held. */
    List<String> unsettledIn(final int instrument) {
        final List<String> each = new ArrayList<>();
        for (final Map.Entry<String, Item> e : items.entrySet()) {
            if (!e.getValue().settled && e.getValue().instrument == instrument) {
                each.add(e.getKey());
            }
        }
        return each;
    }

    /** Every unsettled item, in the order held. */
    List<String> unsettled() {
        final List<String> each = new ArrayList<>();
        for (final Map.Entry<String, Item> e : items.entrySet()) {
            if (!e.getValue().settled) {
                each.add(e.getKey());
            }
        }
        return each;
    }

    /** The item's instrument, or -1 if it is not one of this recovery's. */
    int instrumentOf(final String item) {
        final @Nullable Item it = items.get(item);
        return it == null ? MISSING : it.instrument;
    }

    /** One item's state. */
    private static final class Item {
        private final int instrument;
        private boolean settled;
        private boolean reportedOpen;

        private Item(final int instrumentArg) {
            this.instrument = instrumentArg;
        }
    }
}
