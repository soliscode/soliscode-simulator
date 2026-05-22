/**
 * Per-run report generator. Deferred to a later session.
 *
 * <p>Writes the per-run ZIP bundle (metadata, resolved scenario,
 * stylised-fact statistics, alarms, per-metric CSVs, events.csv).
 * Bounded scenarios produce a single ZIP at scenario end; ongoing
 * scenarios produce periodic checkpoint ZIPs. Per ADR-010 (and the
 * T-0011 amendment for ongoing mode).
 */
package com.soliscode.simulator.report;
