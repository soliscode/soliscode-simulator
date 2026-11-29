/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

/**
 * A market the simulator starts itself (F-010 R-05 to R-07): {@link
 * com.soliscode.simulator.app.market.MarketConfiguration}, the one class
 * that knows the market's configuration format; {@link
 * com.soliscode.simulator.app.market.MarketSettings}, the settings a
 * release lists in its jar, which a bundle's {@code market.yaml} must
 * cover (T-0079); and {@link
 * com.soliscode.simulator.app.market.MarketProcess}, the market's jar run
 * as a child process. The market is reached over FIX like any other; no
 * market class is on this module's classpath.
 */
@NullMarked
package com.soliscode.simulator.app.market;

import org.jspecify.annotations.NullMarked;
