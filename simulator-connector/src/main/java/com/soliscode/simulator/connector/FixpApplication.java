/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

import org.agrona.DirectBuffer;
import org.agrona.MutableDirectBuffer;

/**
 * One application schema carried over the FIXP 1.1 session layer, and
 * the venue's conventions FIXP leaves open, the form of the {@code
 * Credentials} first among them (F-003 R-33). The session layer frames,
 * numbers, holds and passes on its messages and never reads their bodies;
 * another venue's FIXP schema is another implementation, its generated
 * codecs, and a name in {@link FixpApplications}.
 *
 * <p>An implementation is stateless and shared; each connection makes its
 * own {@link Codec}, whose encoders are used under the connection's write
 * lock and whose decoders on its I/O thread.
 */
public interface FixpApplication {

    /**
     * The schema's name, as a deployment gives it, such as {@code oe-sbe-v1}.
     *
     * @return the name
     */
    String name();

    /**
     * The schema's id, which every one of its messages carries in its SBE header.
     *
     * @return the schema id
     */
    int schemaId();

    /**
     * The schema's version.
     *
     * @return the version
     */
    int version();

    /**
     * The lengths its text fields hold and the exponent of its prices.
     *
     * @return the limits
     */
    FieldLimits limits();

    /**
     * The {@code Negotiate} and {@code Establish} credentials for a session name, in the venue's form.
     *
     * @param sessionName the session's name, such as {@code AGENT.OE}
     * @return the credentials' bytes
     */
    byte[] credentials(String sessionName);

    /**
     * A codec for one connection.
     *
     * @param prices each instrument's tick, by which prices are written and read
     * @return a new codec
     */
    Codec newCodec(PriceGrid prices);

    /**
     * The lengths the schema's text fields hold, and its prices' exponent.
     *
     * @param clOrdIdLength  the characters a {@code ClOrdID} holds
     * @param symbolLength   the characters a {@code Symbol} holds
     * @param accountLength  the characters an {@code Account} holds
     * @param priceExponent  the constant exponent of every price, such as -9
     * @param asciiText      whether its text fields hold printable US-ASCII only, as their
     *                       {@code characterEncoding} says
     */
    record FieldLimits(int clOrdIdLength, int symbolLength, int accountLength, int priceExponent,
                       boolean asciiText) {

        /**
         * The most decimals a tick may have to be written exactly as a mantissa at this exponent.
         *
         * @return the decimals, 9 at an exponent of -9
         */
        public int priceDecimals() {
            return -priceExponent;
        }

        /**
         * Whether a text value can be written to the schema's fields: printable US-ASCII, if they hold only that.
         *
         * @param value the value
         * @return true if every character can be carried
         */
        public boolean carries(final String value) {
            if (!asciiText) {
                return true;
            }
            for (int i = 0; i < value.length(); i++) {
                final char c = value.charAt(i);
                if (c < ' ' || c > '~') {
                    return false;
                }
            }
            return true;
        }
    }

    /** One connection's encoders and decoders for the schema. */
    interface Codec {

        /**
         * Encodes a message into the buffer at an offset, the SBE header included. Checks every value
         * first, and throws before anything is encoded if one does not fit.
         *
         * @param message the message
         * @param buffer  where to encode it
         * @param offset  where its SBE header starts
         * @return the encoded length, the SBE header included
         * @throws IllegalArgumentException if a value does not fit its field, naming the field, the value's
         *         length and the limit; {@link PriceGrid.UnpricedException} for an instrument without a tick
         * @throws IllegalStateException if the schema has no form for the message
         */
        int encode(FixOutboundMessage message, MutableDirectBuffer buffer, int offset);

        /**
         * Decodes one numbered application message and hands its event to the connector. A message it
         * cannot read is logged and counted as a decode failure; nothing is thrown.
         *
         * @param number      the message's FIXP number, implicit in the flow
         * @param templateId  its SBE template id
         * @param blockLength its SBE header's block length
         * @param version     its SBE header's version
         * @param buffer      the buffer holding it
         * @param offset      where its block starts, after the SBE header
         * @param length      the bytes from the block's start to the frame's end
         * @param connector   where its event goes
         * @param counters    where a decode failure, an off-tick price and a number that differs are counted
         */
        void onMessage(long number, int templateId, int blockLength, int version, DirectBuffer buffer,
                       int offset, int length, OrderEntryEvents connector, FixpCounters counters);
    }
}
