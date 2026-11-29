/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

/**
 * The orchestrator service behind the admin interface (F-010, T-0065):
 * {@link com.soliscode.simulator.app.service.RunService} runs bundles,
 * one active at a time, and {@link
 * com.soliscode.simulator.app.service.OrchestratorController} is its HTTP
 * API, in the Spring application {@link
 * com.soliscode.simulator.app.service.OrchestratorApplication}. The
 * admin interface's webui plugins reach it over HTTP only.
 */
@NullMarked
package com.soliscode.simulator.app.service;

import org.jspecify.annotations.NullMarked;
