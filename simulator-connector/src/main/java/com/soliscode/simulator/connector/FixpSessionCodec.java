/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

import org.agrona.MutableDirectBuffer;

import com.soliscode.simulator.connector.fixp.sbe.session.generated.EstablishEncoder;
import com.soliscode.simulator.connector.fixp.sbe.session.generated.FinishedReceivingEncoder;
import com.soliscode.simulator.connector.fixp.sbe.session.generated.FlowType;
import com.soliscode.simulator.connector.fixp.sbe.session.generated.MessageHeaderEncoder;
import com.soliscode.simulator.connector.fixp.sbe.session.generated.NegotiateEncoder;
import com.soliscode.simulator.connector.fixp.sbe.session.generated.RetransmitRequestEncoder;
import com.soliscode.simulator.connector.fixp.sbe.session.generated.SequenceEncoder;
import com.soliscode.simulator.connector.fixp.sbe.session.generated.TerminateEncoder;
import com.soliscode.simulator.connector.fixp.sbe.session.generated.TerminationCode;

/**
 * The FIXP 1.1 session messages the simulator sends, each written as a
 * whole frame, SOFH first, at the start of a buffer (api-contracts 2.14,
 * "Session messages, Out"). One per connection, used under its write
 * lock only.
 */
final class FixpSessionCodec {

    /** The bytes of a {@code Sequence} frame: the headers and its eight-byte block. */
    static final int SEQUENCE_FRAME_LENGTH =
            FixpFraming.MIN_FRAME_LENGTH + SequenceEncoder.BLOCK_LENGTH;

    private static final int HEADER_AT = FixpFraming.SOFH_LENGTH;

    private final MessageHeaderEncoder header = new MessageHeaderEncoder();
    private final NegotiateEncoder negotiate = new NegotiateEncoder();
    private final EstablishEncoder establish = new EstablishEncoder();
    private final SequenceEncoder sequence = new SequenceEncoder();
    private final RetransmitRequestEncoder retransmitRequest = new RetransmitRequestEncoder();
    private final TerminateEncoder terminate = new TerminateEncoder();
    private final FinishedReceivingEncoder finishedReceiving = new FinishedReceivingEncoder();

    /** {@code Negotiate}: a new session id, the time, an Idempotent flow and the credentials. */
    int negotiate(final MutableDirectBuffer buffer, final long msb, final long lsb, final long timestamp,
                  final byte[] credentials) {
        negotiate.wrapAndApplyHeader(buffer, HEADER_AT, header);
        FixpFraming.putUuid(buffer, negotiate.offset() + NegotiateEncoder.sessionIdEncodingOffset(), msb, lsb);
        negotiate.timestamp(timestamp).clientFlow(FlowType.Idempotent)
                .putCredentials(credentials, 0, credentials.length);
        return frame(buffer, negotiate.encodedLength());
    }

    /** {@code Establish}: the session id, the time, the keepalive asked for, the next number out, the credentials. */
    int establish(final MutableDirectBuffer buffer, final long msb, final long lsb, final long timestamp,
                  final long keepaliveMillis, final long nextSeqNo, final byte[] credentials) {
        establish.wrapAndApplyHeader(buffer, HEADER_AT, header);
        FixpFraming.putUuid(buffer, establish.offset() + EstablishEncoder.sessionIdEncodingOffset(), msb, lsb);
        establish.timestamp(timestamp).keepaliveInterval(keepaliveMillis).nextSeqNo(nextSeqNo)
                .putCredentials(credentials, 0, credentials.length);
        return frame(buffer, establish.encodedLength());
    }

    /** {@code Sequence}: the next number out. */
    int sequence(final MutableDirectBuffer buffer, final long nextSeqNo) {
        sequence.wrapAndApplyHeader(buffer, HEADER_AT, header).nextSeqNo(nextSeqNo);
        return frame(buffer, sequence.encodedLength());
    }

    /** {@code RetransmitRequest}: the session id, the request's unique time, the first number and the count. */
    int retransmitRequest(final MutableDirectBuffer buffer, final long msb, final long lsb, final long timestamp,
                          final long fromSeqNo, final long count) {
        retransmitRequest.wrapAndApplyHeader(buffer, HEADER_AT, header);
        FixpFraming.putUuid(buffer,
                retransmitRequest.offset() + RetransmitRequestEncoder.sessionIdEncodingOffset(), msb, lsb);
        retransmitRequest.timestamp(timestamp).fromSeqNo(fromSeqNo).count(count);
        return frame(buffer, retransmitRequest.encodedLength());
    }

    /** {@code Terminate}: the session id, the code and the reason. */
    int terminate(final MutableDirectBuffer buffer, final long msb, final long lsb, final TerminationCode code,
                  final String reason) {
        terminate.wrapAndApplyHeader(buffer, HEADER_AT, header);
        FixpFraming.putUuid(buffer, terminate.offset() + TerminateEncoder.sessionIdEncodingOffset(), msb, lsb);
        terminate.code(code).reason(reason);
        return frame(buffer, terminate.encodedLength());
    }

    /** {@code FinishedReceiving}: the session id. */
    int finishedReceiving(final MutableDirectBuffer buffer, final long msb, final long lsb) {
        finishedReceiving.wrapAndApplyHeader(buffer, HEADER_AT, header);
        FixpFraming.putUuid(buffer,
                finishedReceiving.offset() + FinishedReceivingEncoder.sessionIdEncodingOffset(), msb, lsb);
        return frame(buffer, finishedReceiving.encodedLength());
    }

    /** Writes the SOFH before a message of {@code bodyLength} bytes after its SBE header, and gives the frame's. */
    private static int frame(final MutableDirectBuffer buffer, final int bodyLength) {
        final int length = FixpFraming.MIN_FRAME_LENGTH + bodyLength;
        FixpFraming.writeSofh(buffer, 0, length);
        return length;
    }
}
