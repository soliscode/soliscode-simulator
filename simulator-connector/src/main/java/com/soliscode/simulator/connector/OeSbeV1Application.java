/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

import java.nio.charset.StandardCharsets;

/**
 * {@code oe-sbe-v1}, the market project's SBE order-entry schema (id 300,
 * version 1), carried over FIXP 1.1 (F-003 R-33, api-contracts 2.14):
 * orders, cancels and replaces out, as FIX's 35=D, 35=F and 35=G; their
 * answers in, as FIX's 35=8, 35=9 and 35=j. Its credentials are the market
 * project's {@code <client-comp-id>[:<password>]} in UTF-8: the session's
 * name, and no password, as FIX's sessions send none.
 */
final class OeSbeV1Application implements FixpApplication {

    /** The one instance: the schema is stateless; its codecs are made per connection. */
    static final OeSbeV1Application INSTANCE = new OeSbeV1Application();

    /** The schema's name, as a deployment gives it. */
    static final String NAME = "oe-sbe-v1";

    /** The schema's id. */
    static final int SCHEMA_ID = 300;

    /** The schema's version. */
    static final int VERSION = 1;

    /** Its text fields' lengths, and the exponent of every price. */
    static final FieldLimits LIMITS = new FieldLimits(20, 16, 16, -9, true);

    private OeSbeV1Application() { }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public int schemaId() {
        return SCHEMA_ID;
    }

    @Override
    public int version() {
        return VERSION;
    }

    @Override
    public FieldLimits limits() {
        return LIMITS;
    }

    @Override
    public byte[] credentials(final String sessionName) {
        return sessionName.getBytes(StandardCharsets.UTF_8);
    }

    @Override
    public Codec newCodec(final PriceGrid prices) {
        return new OeSbeV1Codec(prices);
    }
}
