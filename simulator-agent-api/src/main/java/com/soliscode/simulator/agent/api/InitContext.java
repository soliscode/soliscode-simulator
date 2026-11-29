/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agent.api;

/**
 * Context passed to {@link Agent#onInit}.
 *
 * @param kernel the agent's own kernel handle
 */
public record InitContext(KernelHandle kernel) { }
