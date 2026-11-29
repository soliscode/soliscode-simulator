/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.integration.test.topologya;

import java.io.IOException;
import java.net.ServerSocket;

/**
 * Test helper that allocates a free TCP port by binding a server socket
 * to {@code 0} and immediately closing it. Mirrors the pattern used by
 * the market project's own {@code TopologyASystemTest.findFreePort}.
 *
 * <p>There is an inherent race between allocation and the subsequent
 * bind by the market application — another process may grab the port
 * in between. On a single CI host this is rare enough to treat as an
 * environment failure rather than to retry around. See F-004
 * "Edge Cases" for the trade-off.
 */
final class FreePort {

    private FreePort() {}

    static int allocate() {
        try (ServerSocket ss = new ServerSocket(0)) {
            return ss.getLocalPort();
        } catch (final IOException e) {
            throw new IllegalStateException("Failed to allocate a free TCP port", e);
        }
    }
}
