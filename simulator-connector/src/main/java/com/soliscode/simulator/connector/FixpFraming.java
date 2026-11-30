/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

import java.nio.ByteOrder;
import java.time.Instant;

import org.agrona.DirectBuffer;
import org.agrona.MutableDirectBuffer;

/**
 * The wire's fixed parts for FIXP over TCP (F-003 R-33, api-contracts
 * 2.14): the Simple Open Framing Header, big-endian, before every
 * message; the SBE message header, little-endian, after it; a session id
 * as 16 bytes in RFC 4122 order; and the venue clock's nanoseconds.
 */
final class FixpFraming {

    /** The Simple Open Framing Header: a {@code uint32} length and a {@code uint16} encoding type. */
    static final int SOFH_LENGTH = 6;

    /** The SBE message header: block length, template id, schema id and version, each a {@code uint16}. */
    static final int SBE_HEADER_LENGTH = 8;

    /** The shortest frame: the two headers and an empty block. */
    static final int MIN_FRAME_LENGTH = SOFH_LENGTH + SBE_HEADER_LENGTH;

    /** The longest frame a {@code uint16} block and its data can need, the headers included. */
    static final int MAX_FRAME_LENGTH = 65_535;

    /** SBE 1.0, little-endian, as the SOFH registers it. */
    static final int ENCODING_TYPE = 0xEB50;

    /** The FIXP 1.1 session schema's id. */
    static final int SESSION_SCHEMA_ID = 2748;

    private static final int UINT16_MASK = 0xFFFF;
    private static final long UINT32_MASK = 0xFFFF_FFFFL;
    private static final long NANOS_PER_SECOND = 1_000_000_000L;
    private static final int UUID_HALF = 8;

    private FixpFraming() { }

    /** Writes the SOFH for a frame of {@code frameLength} bytes, the header's own six included. */
    static void writeSofh(final MutableDirectBuffer buffer, final int offset, final int frameLength) {
        buffer.putInt(offset, frameLength, ByteOrder.BIG_ENDIAN);
        buffer.putShort(offset + Integer.BYTES, (short) ENCODING_TYPE, ByteOrder.BIG_ENDIAN);
    }

    /** The frame length a SOFH gives, as an unsigned number. */
    static long frameLength(final DirectBuffer buffer, final int offset) {
        return buffer.getInt(offset, ByteOrder.BIG_ENDIAN) & UINT32_MASK;
    }

    /** The encoding type a SOFH gives. */
    static int encodingType(final DirectBuffer buffer, final int offset) {
        return buffer.getShort(offset + Integer.BYTES, ByteOrder.BIG_ENDIAN) & UINT16_MASK;
    }

    /** One of the SBE header's {@code uint16} fields, by its index from zero. */
    static int headerField(final DirectBuffer buffer, final int headerOffset, final int index) {
        return buffer.getShort(headerOffset + index * Short.BYTES, ByteOrder.LITTLE_ENDIAN) & UINT16_MASK;
    }

    /** Writes a session id, most significant half first, as RFC 4122 orders its bytes. */
    static void putUuid(final MutableDirectBuffer buffer, final int offset, final long msb, final long lsb) {
        buffer.putLong(offset, msb, ByteOrder.BIG_ENDIAN);
        buffer.putLong(offset + UUID_HALF, lsb, ByteOrder.BIG_ENDIAN);
    }

    /** The most significant half of a session id at the offset. */
    static long uuidMsb(final DirectBuffer buffer, final int offset) {
        return buffer.getLong(offset, ByteOrder.BIG_ENDIAN);
    }

    /** The least significant half of a session id at the offset. */
    static long uuidLsb(final DirectBuffer buffer, final int offset) {
        return buffer.getLong(offset + UUID_HALF, ByteOrder.BIG_ENDIAN);
    }

    /** Nanoseconds since the epoch on the market's clock, now. */
    static long venueNanos(final VenueClock clock) {
        final Instant venue = clock.at(Instant.now());
        return venue.getEpochSecond() * NANOS_PER_SECOND + venue.getNano();
    }

    /** Whether a block of {@code blockLength} and one variable-length field after it fit before {@code end}. */
    static boolean varDataFits(final DirectBuffer buffer, final int blockOffset, final int blockLength,
                               final int end) {
        final int lengthAt = blockOffset + blockLength;
        if (lengthAt + Short.BYTES > end) {
            return false;
        }
        final int length = buffer.getShort(lengthAt, ByteOrder.LITTLE_ENDIAN) & UINT16_MASK;
        return lengthAt + Short.BYTES + length <= end;
    }
}
