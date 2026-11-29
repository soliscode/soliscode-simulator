/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agents.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicReferenceArray;

import org.agrona.collections.IntArrayList;

/**
 * A requester's panel of dealers and its record with each (T-0122, F-005
 * R-20): whom it asks, and how each has answered and priced for it. Kept
 * apart from {@link RfqRequesterAgent}, which draws from it on its own
 * random stream and tells it each invitation's credit.
 */
final class RfqDealerChoice {

    private final RfqRequesterAgent.Panel panel;
    private final double[] relationship;
    private final long[] dealerInvitations;
    private final long[] dealerNamed;
    private final double[] dealerCredit;
    /** Each panel dealer's record as one value, made afresh at each change, so it may be read anywhere (T-0155). */
    private final AtomicReferenceArray<RfqRequesterAgent.DealerRecord> records;
    private final double[] weights;

    RfqDealerChoice(final RfqRequesterAgent.Panel panelArg) {
        this.panel = panelArg;
        final int dealers = panelArg.partyIds().size();
        this.relationship = new double[dealers];
        this.dealerInvitations = new long[dealers];
        this.dealerNamed = new long[dealers];
        this.dealerCredit = new double[dealers];
        this.records = new AtomicReferenceArray<>(dealers);
        for (int d = 0; d < dealers; d++) {
            records.set(d, new RfqRequesterAgent.DealerRecord(0L, 0L, 0.0));
        }
        this.weights = new double[dealers];
        for (int d = 0; d < dealers; d++) {
            relationship[d] = 1.0 / Math.pow(d + 1, panelArg.concentration());
        }
    }

    /**
     * The dealers to ask (T-0122, F-005 R-20): from {@code min} to {@code
     * max} of the panel, at most all of it, drawn without repeats with
     * chance proportional to relationship times record to {@code
     * recordWeight}, from {@code rng}. Without a panel, none, and no draw.
     */
    IntArrayList choose(final Random rng, final int min, final int max) {
        final IntArrayList chosen = new IntArrayList();
        final int n = relationship.length;
        if (n == 0) {
            return chosen;
        }
        final int k = Math.min(n, min + rng.nextInt(max - min + 1));
        final boolean[] taken = new boolean[n];
        for (int d = 0; d < n; d++) {
            final double score = (dealerCredit[d] + 1.0) / (dealerInvitations[d] + 2.0);
            weights[d] = relationship[d] * Math.pow(score, panel.recordWeight());
        }
        for (int j = 0; j < k; j++) {
            // The total over those not yet taken, afresh each draw, so that rounding cannot drift.
            double total = 0.0;
            int left = 0;
            for (int d = 0; d < n; d++) {
                if (!taken[d]) {
                    total += weights[d];
                    left++;
                }
            }
            final double u = rng.nextDouble();
            int pick = -1;
            if (total > 0.0) {
                final double at = u * total;
                double sum = 0.0;
                for (int d = 0; d < n; d++) {
                    if (!taken[d] && weights[d] > 0.0) {
                        pick = d;
                        sum += weights[d];
                        if (at < sum) {
                            break;
                        }
                    }
                }
            }
            if (pick < 0) {
                // No weight left (it cannot underflow within the parameters' bounds): evenly among the rest.
                int nth = Math.min(left - 1, (int) (u * left));
                for (int d = 0; d < n; d++) {
                    if (!taken[d] && nth-- == 0) {
                        pick = d;
                        break;
                    }
                }
            }
            chosen.addInt(pick);
            taken[pick] = true;
        }
        return chosen;
    }

    void countNamed(final IntArrayList dealers) {
        for (int k = 0; k < dealers.size(); k++) {
            final int d = dealers.getInt(k);
            dealerNamed[d]++;
            publish(d);
        }
    }

    List<String> partyIds(final IntArrayList dealers) {
        final List<String> ids = new ArrayList<>(dealers.size());
        for (int k = 0; k < dealers.size(); k++) {
            ids.add(panel.partyIds().get(dealers.getInt(k)));
        }
        return ids;
    }

    /** One invitation for panel dealer {@code d}, earning {@code credit}, 0 to 1. */
    void invited(final int d, final double credit) {
        dealerInvitations[d]++;
        dealerCredit[d] += credit;
        publish(d);
    }

    /** Panel dealer {@code d}'s record so far. */
    RfqRequesterAgent.DealerRecord record(final int d) {
        return records.getAcquire(d);
    }

    private void publish(final int d) {
        records.setRelease(d,
                new RfqRequesterAgent.DealerRecord(dealerNamed[d], dealerInvitations[d], dealerCredit[d]));
    }
}
