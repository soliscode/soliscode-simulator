/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

import org.jspecify.annotations.Nullable;

/**
 * Thrown by {@link ArtioConnectorBootstrap} when an Artio
 * {@code FixLibrary.initiate(...)} reply does not complete successfully
 * within the configured logon timeout.
 *
 * <p>Per F-004 R-06. Carries the underlying Artio error (if any) as the
 * cause; the bootstrap surfaces this as connector {@code FAILED} for any
 * connector instance whose ownership has been recorded at the time of
 * the failure.
 */
public final class ArtioInitiationException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /**
     * The bootstrap could not initiate a session, or could not start.
     *
     * @param message human-readable detail
     * @param cause optional underlying Artio error
     */
    public ArtioInitiationException(final String message, final @Nullable Throwable cause) {
        super(message, cause);
    }
}
