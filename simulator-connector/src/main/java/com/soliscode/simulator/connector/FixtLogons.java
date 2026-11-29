/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

import com.soliscode.simulator.connector.artiogen.fix50sp2.builder.LogonEncoder;

import uk.co.real_logic.artio.builder.AbstractLogonEncoder;
import uk.co.real_logic.artio.builder.AbstractLogoutEncoder;
import uk.co.real_logic.artio.session.SessionCustomisationStrategy;

/**
 * Sets {@code DefaultApplVerID} (1137) on the Logon of a FIX 5.0 SP2
 * session over FIXT.1.1 (F-003 R-32), which FIXT.1.1 requires and Artio's
 * initiator leaves empty. A FIX 4.4 Logon is written by another encoder
 * and is left alone, so one library carries sessions of both. Stateless,
 * as every library's poll thread may call it.
 */
final class FixtLogons implements SessionCustomisationStrategy {

    @Override
    public void configureLogon(final AbstractLogonEncoder logon, final long sessionId) {
        if (logon instanceof LogonEncoder fixt && !fixt.hasDefaultApplVerID()) {
            fixt.defaultApplVerID(applVerId());
        }
    }

    @Override
    public void configureLogout(final AbstractLogoutEncoder logout, final long sessionId) {
        // FIXT.1.1's Logout is FIX 4.4's.
    }

    private static String applVerId() {
        final String id = WireProtocol.FIX_5_0_SP2.defaultApplVerId();
        if (id == null) {
            throw new IllegalStateException("FIX 5.0 SP2 has no DefaultApplVerID");
        }
        return id;
    }
}
