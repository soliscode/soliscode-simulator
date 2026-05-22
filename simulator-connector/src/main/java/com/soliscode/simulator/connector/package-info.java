/**
 * Artio-backed market connector. Deferred to a later session.
 *
 * <p>One {@code FixLibrary} instance per agent process hosting all
 * sessions; per-agent OE+MD session pairs in {@code split} mode or a
 * single session in {@code shared} mode. Per ADR-003.
 */
package com.soliscode.simulator.connector;
