/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agents.core;

import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;

import org.agrona.collections.IntArrayList;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link RfqDealerChoice#choose}: how many it draws, without repeats, and its draw when no weight is
 * left among those not yet taken.
 */
final class RfqDealerChoiceTest {

    private static final List<String> PANEL = List.of("A", "B", "C");

    @Test
    void withoutAPanelItChoosesNoOne() {
        final RfqDealerChoice choice = new RfqDealerChoice(RfqRequesterAgent.Panel.NONE);

        assertThat(choice.choose(new Random(1L), 1, 3)).isEmpty();
    }

    @Test
    void itDrawsFromMinToMaxWithoutRepeatsAndNeverMoreThanThePanel() {
        final RfqDealerChoice choice = new RfqDealerChoice(new RfqRequesterAgent.Panel(PANEL, 1.0, 1.0));
        final Random rng = new Random(7L);

        for (int n = 0; n < 50; n++) {
            final IntArrayList chosen = choice.choose(rng, 2, 5);
            assertThat(chosen.size()).isEqualTo(new HashSet<>(chosen).size()).isBetween(2, 3);
        }
    }

    @Test
    void aDealerWithNoWeightIsDrawnOnlyOnceTheOthersAreTaken() {
        final RfqDealerChoice choice = new RfqDealerChoice(new RfqRequesterAgent.Panel(PANEL, 0.0, 1.0));
        // Deliberately outside invited's contract (a credit from 0 to 1): a credit of -1 leaves a dealer's
        // record, and so its weight, at 0, which only an underflow could leave, to reach the fallback.
        choice.invited(0, -1.0);
        choice.invited(1, -1.0);
        final Random rng = new Random(3L);

        final Set<Integer> secondPicks = new HashSet<>();
        for (int n = 0; n < 40; n++) {
            final IntArrayList chosen = choice.choose(rng, 3, 3);
            assertThat(chosen.getInt(0)).as("the only dealer with weight comes first").isEqualTo(2);
            assertThat(new HashSet<>(chosen)).containsExactlyInAnyOrder(0, 1, 2);
            secondPicks.add(chosen.getInt(1));
        }
        assertThat(secondPicks).as("evenly among those left").containsExactlyInAnyOrder(0, 1);
    }

    @Test
    void withNoWeightLeftAnywhereItDrawsEvenly() {
        final RfqDealerChoice choice = new RfqDealerChoice(new RfqRequesterAgent.Panel(PANEL, 0.0, 1.0));
        // Deliberately outside invited's contract, as above: no weight left anywhere.
        for (int d = 0; d < PANEL.size(); d++) {
            choice.invited(d, -1.0);
        }
        final Random rng = new Random(5L);

        final int[] firstPicks = new int[PANEL.size()];
        for (int n = 0; n < 300; n++) {
            final IntArrayList chosen = choice.choose(rng, 1, 1);
            assertThat(chosen.size()).isEqualTo(1);
            firstPicks[chosen.getInt(0)]++;
        }
        for (final int count : firstPicks) {
            assertThat(count).as("each about a third of the draws").isBetween(60, 140);
        }
    }
}
