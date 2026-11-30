/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

import org.agrona.DirectBuffer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.simulator.connector.fixp.sbe.session.generated.AppliedDecoder;
import com.soliscode.simulator.connector.fixp.sbe.session.generated.ContextDecoder;
import com.soliscode.simulator.connector.fixp.sbe.session.generated.EstablishDecoder;
import com.soliscode.simulator.connector.fixp.sbe.session.generated.EstablishmentAckDecoder;
import com.soliscode.simulator.connector.fixp.sbe.session.generated.EstablishmentRejectDecoder;
import com.soliscode.simulator.connector.fixp.sbe.session.generated.FinishedReceivingDecoder;
import com.soliscode.simulator.connector.fixp.sbe.session.generated.FinishedSendingDecoder;
import com.soliscode.simulator.connector.fixp.sbe.session.generated.MessageTemplateDecoder;
import com.soliscode.simulator.connector.fixp.sbe.session.generated.NegotiateDecoder;
import com.soliscode.simulator.connector.fixp.sbe.session.generated.NegotiationRejectDecoder;
import com.soliscode.simulator.connector.fixp.sbe.session.generated.NegotiationResponseDecoder;
import com.soliscode.simulator.connector.fixp.sbe.session.generated.NotAppliedDecoder;
import com.soliscode.simulator.connector.fixp.sbe.session.generated.RestransmitRejectDecoder;
import com.soliscode.simulator.connector.fixp.sbe.session.generated.RetransmissionDecoder;
import com.soliscode.simulator.connector.fixp.sbe.session.generated.RetransmitRequestDecoder;
import com.soliscode.simulator.connector.fixp.sbe.session.generated.SequenceDecoder;
import com.soliscode.simulator.connector.fixp.sbe.session.generated.TerminateDecoder;
import com.soliscode.simulator.connector.fixp.sbe.session.generated.TopicDecoder;

/**
 * The reading of one FIXP session's frames (F-003 design, "Receiving"):
 * the SOFH checked and whole frames taken from the read buffer; a session
 * message checked against its template's block and handed to the session
 * by template; a numbered message (an application message, {@code Applied}
 * or {@code NotApplied}) handed to the recovery. Each session message is
 * read with its generated decoder, wrapped at the header's block length
 * and version, so a later version's longer block is read past. On the
 * session's I/O thread only.
 */
final class FixpSessionMessages {

    /** {@code Negotiate}, which a client never receives. */
    static final int NEGOTIATE = 1;
    /** {@code NegotiationResponse}. */
    static final int NEGOTIATION_RESPONSE = 2;
    /** {@code NegotiationReject}. */
    static final int NEGOTIATION_REJECT = 3;
    /** {@code Topic}, which a client never receives. */
    static final int TOPIC = 4;
    /** {@code Establish}, which a client never receives. */
    static final int ESTABLISH = 5;
    /** {@code EstablishmentAck}. */
    static final int ESTABLISHMENT_ACK = 6;
    /** {@code EstablishmentReject}. */
    static final int ESTABLISHMENT_REJECT = 7;
    /** {@code Sequence}. */
    static final int SEQUENCE = 8;
    /** {@code Context}, which a client never receives. */
    static final int CONTEXT = 9;
    /** {@code UnsequencedHeartbeat}. */
    static final int UNSEQUENCED_HEARTBEAT = 10;
    /** {@code RetransmitRequest}, which a client never receives. */
    static final int RETRANSMIT_REQUEST = 11;
    /** {@code Retransmission}. */
    static final int RETRANSMISSION = 12;
    /** {@code RestransmitReject}, as the published schema spells it. */
    static final int RETRANSMIT_REJECT = 13;
    /** {@code Terminate}. */
    static final int TERMINATE = 14;
    /** {@code FinishedSending}. */
    static final int FINISHED_SENDING = 15;
    /** {@code FinishedReceiving}. */
    static final int FINISHED_RECEIVING = 16;
    /** {@code Applied}, numbered in the market's flow. */
    static final int APPLIED = 17;
    /** {@code NotApplied}, numbered in the market's flow. */
    static final int NOT_APPLIED = 18;
    /** {@code MessageTemplate}, which a client never receives. */
    static final int MESSAGE_TEMPLATE = 19;

    private static final Logger LOG = LoggerFactory.getLogger(FixpSessionMessages.class);
    private static final int[] BLOCK_LENGTHS = {
        -1,
        NegotiateDecoder.BLOCK_LENGTH,
        NegotiationResponseDecoder.BLOCK_LENGTH,
        NegotiationRejectDecoder.BLOCK_LENGTH,
        TopicDecoder.BLOCK_LENGTH,
        EstablishDecoder.BLOCK_LENGTH,
        EstablishmentAckDecoder.BLOCK_LENGTH,
        EstablishmentRejectDecoder.BLOCK_LENGTH,
        SequenceDecoder.BLOCK_LENGTH,
        ContextDecoder.BLOCK_LENGTH,
        0,
        RetransmitRequestDecoder.BLOCK_LENGTH,
        RetransmissionDecoder.BLOCK_LENGTH,
        RestransmitRejectDecoder.BLOCK_LENGTH,
        TerminateDecoder.BLOCK_LENGTH,
        FinishedSendingDecoder.BLOCK_LENGTH,
        FinishedReceivingDecoder.BLOCK_LENGTH,
        AppliedDecoder.BLOCK_LENGTH,
        NotAppliedDecoder.BLOCK_LENGTH,
        MessageTemplateDecoder.BLOCK_LENGTH,
    };

    private final FixpSession session;
    private final NegotiationResponseDecoder negotiationResponse = new NegotiationResponseDecoder();
    private final NegotiationRejectDecoder negotiationReject = new NegotiationRejectDecoder();
    private final EstablishmentAckDecoder establishmentAck = new EstablishmentAckDecoder();
    private final EstablishmentRejectDecoder establishmentReject = new EstablishmentRejectDecoder();
    private final SequenceDecoder sequence = new SequenceDecoder();
    private final RetransmissionDecoder retransmission = new RetransmissionDecoder();
    private final RestransmitRejectDecoder retransmitReject = new RestransmitRejectDecoder();
    private final TerminateDecoder terminate = new TerminateDecoder();
    private final FinishedSendingDecoder finishedSending = new FinishedSendingDecoder();
    private final AppliedDecoder applied = new AppliedDecoder();
    private final NotAppliedDecoder notApplied = new NotAppliedDecoder();

    FixpSessionMessages(final FixpSession sessionArg) {
        this.session = sessionArg;
    }

    /** Takes every whole frame the read buffer holds; a frame not yet whole waits for the next read. */
    void onBytes(final FixpConnection conn) {
        final DirectBuffer buffer = conn.readBuffer();
        final int end = conn.readEnd();
        int position = 0;
        while (end - position >= FixpFraming.SOFH_LENGTH && conn.state() != FixpState.CLOSING) {
            final long length = FixpFraming.frameLength(buffer, position);
            final int type = FixpFraming.encodingType(buffer, position);
            if (type != FixpFraming.ENCODING_TYPE) {
                session.onFrameError(conn, "bad encoding type 0x" + Integer.toHexString(type));
                return;
            }
            if (length < FixpFraming.MIN_FRAME_LENGTH || length > FixpFraming.MAX_FRAME_LENGTH) {
                session.onFrameError(conn, "bad frame length " + length);
                return;
            }
            if (end - position < length) {
                break;
            }
            conn.lastHeardNanos = System.nanoTime();
            onFrame(conn, buffer, position + FixpFraming.SOFH_LENGTH, (int) length - FixpFraming.SOFH_LENGTH);
            if (conn != session.connection() || !conn.state().isOpen() || conn.state() == FixpState.CLOSING) {
                return;
            }
            position += (int) length;
        }
        conn.consume(position);
    }

    private void onFrame(final FixpConnection conn, final DirectBuffer buffer, final int header,
                         final int length) {
        final int schemaId = FixpFraming.headerField(buffer, header, 2);
        if (schemaId != FixpFraming.SESSION_SCHEMA_ID) {
            onNumbered(conn, buffer, header, length);
            return;
        }
        final int blockLength = FixpFraming.headerField(buffer, header, 0);
        final int templateId = FixpFraming.headerField(buffer, header, 1);
        final int version = FixpFraming.headerField(buffer, header, 3);
        final int block = header + FixpFraming.SBE_HEADER_LENGTH;
        final int end = header + length;
        final String fault = fault(templateId, blockLength, buffer, block, end);
        if (fault != null) {
            session.onFrameError(conn, fault);
            return;
        }
        onSessionMessage(conn, templateId, blockLength, version, buffer, block, header, length);
    }

    /** What makes a session message unreadable, or null if nothing does. */
    private static @Nullable String fault(final int templateId, final int blockLength, final DirectBuffer buffer,
                                final int block, final int end) {
        if (templateId < 1 || templateId >= BLOCK_LENGTHS.length) {
            return "unknown template " + templateId;
        }
        if (blockLength < BLOCK_LENGTHS[templateId]) {
            return "bad block length";
        }
        if (block + blockLength > end
                || (hasReason(templateId) && !FixpFraming.varDataFits(buffer, block, blockLength, end))) {
            return "truncated message";
        }
        return null;
    }

    private static boolean hasReason(final int templateId) {
        return templateId == NEGOTIATION_REJECT || templateId == ESTABLISHMENT_REJECT
                || templateId == RETRANSMIT_REJECT || templateId == TERMINATE;
    }

    private void onSessionMessage(final FixpConnection conn, final int templateId, final int blockLength,
                                  final int version, final DirectBuffer buffer, final int block, final int header,
                                  final int length) {
        switch (templateId) {
            case NEGOTIATION_RESPONSE -> onNegotiationResponse(conn, buffer, block, blockLength, version);
            case NEGOTIATION_REJECT -> onNegotiationReject(conn, buffer, block, blockLength, version);
            case ESTABLISHMENT_ACK -> onEstablishmentAck(conn, buffer, block, blockLength, version);
            case ESTABLISHMENT_REJECT -> onEstablishmentReject(conn, buffer, block, blockLength, version);
            case SEQUENCE -> onSequence(conn, buffer, block, blockLength, version);
            case RETRANSMISSION -> onRetransmission(conn, buffer, block, blockLength, version);
            case RETRANSMIT_REJECT -> onRetransmitReject(conn, buffer, block, blockLength, version);
            case TERMINATE -> onTerminate(conn, buffer, block, blockLength, version);
            case FINISHED_SENDING -> onFinishedSending(conn, buffer, block, blockLength, version);
            case APPLIED, NOT_APPLIED -> onNumbered(conn, buffer, header, length);
            case UNSEQUENCED_HEARTBEAT -> LOG.trace("FIXP session {}: UnsequencedHeartbeat", session.name());
            default -> LOG.warn("FIXP session {}: template {}, which a client is never sent, ignored",
                    session.name(), templateId);
        }
    }

    private void onNegotiationResponse(final FixpConnection conn, final DirectBuffer buffer, final int block,
                                       final int blockLength, final int version) {
        final NegotiationResponseDecoder d = negotiationResponse.wrap(buffer, block, blockLength, version);
        if (conn.state() != FixpState.NEGOTIATING || d.requestTimestamp() != conn.negotiateTimestamp
                || !isPendingId(conn, buffer, block)) {
            ignored("NegotiationResponse");
            return;
        }
        session.onNegotiated(conn, d.serverFlowRaw());
    }

    private void onNegotiationReject(final FixpConnection conn, final DirectBuffer buffer, final int block,
                                     final int blockLength, final int version) {
        final NegotiationRejectDecoder d = negotiationReject.wrap(buffer, block, blockLength, version);
        if (conn.state() != FixpState.NEGOTIATING || d.requestTimestamp() != conn.negotiateTimestamp) {
            ignored("NegotiationReject");
            return;
        }
        session.onNegotiationRejected(conn, d.codeRaw(), d.reason());
    }

    private void onEstablishmentAck(final FixpConnection conn, final DirectBuffer buffer, final int block,
                                    final int blockLength, final int version) {
        final EstablishmentAckDecoder d = establishmentAck.wrap(buffer, block, blockLength, version);
        if (conn.state() != FixpState.ESTABLISHING || d.requestTimestamp() != conn.establishTimestamp
                || !isOwnId(buffer, block)) {
            ignored("EstablishmentAck");
            return;
        }
        session.onEstablishmentAck(conn, d.keepaliveInterval(), d.nextSeqNo());
    }

    private void onEstablishmentReject(final FixpConnection conn, final DirectBuffer buffer, final int block,
                                       final int blockLength, final int version) {
        final EstablishmentRejectDecoder d = establishmentReject.wrap(buffer, block, blockLength, version);
        if (conn.state() != FixpState.ESTABLISHING || d.requestTimestamp() != conn.establishTimestamp) {
            ignored("EstablishmentReject");
            return;
        }
        session.onEstablishmentRejected(conn, d.codeRaw(), d.reason());
    }

    private void onSequence(final FixpConnection conn, final DirectBuffer buffer, final int block,
                            final int blockLength, final int version) {
        if (!conn.state().isReceiving()) {
            ignored("Sequence");
            return;
        }
        session.onSequence(conn, sequence.wrap(buffer, block, blockLength, version).nextSeqNo());
    }

    private void onRetransmission(final FixpConnection conn, final DirectBuffer buffer, final int block,
                                  final int blockLength, final int version) {
        if (!conn.state().isReceiving() || !isOwnId(buffer, block)) {
            ignored("Retransmission");
            return;
        }
        final RetransmissionDecoder d = retransmission.wrap(buffer, block, blockLength, version);
        session.recovery().onRetransmission(d.requestTimestamp(), d.nextSeqNo(), d.count(), System.nanoTime());
        session.afterRecoveryStep(conn);
    }

    private void onRetransmitReject(final FixpConnection conn, final DirectBuffer buffer, final int block,
                                    final int blockLength, final int version) {
        if (!conn.state().isReceiving() || !isOwnId(buffer, block)) {
            ignored("RetransmitReject");
            return;
        }
        final RestransmitRejectDecoder d = retransmitReject.wrap(buffer, block, blockLength, version);
        session.recovery().onRetransmitReject(d.requestTimestamp(), d.codeRaw(), d.reason());
        session.afterRecoveryStep(conn);
    }

    private void onTerminate(final FixpConnection conn, final DirectBuffer buffer, final int block,
                             final int blockLength, final int version) {
        if (conn.state().isReceiving() && !isOwnId(buffer, block)) {
            ignored("Terminate");
            return;
        }
        final TerminateDecoder d = terminate.wrap(buffer, block, blockLength, version);
        session.onTerminate(conn, d.codeRaw(), d.reason());
    }

    private void onFinishedSending(final FixpConnection conn, final DirectBuffer buffer, final int block,
                                   final int blockLength, final int version) {
        if (!conn.state().isReceiving() || !isOwnId(buffer, block)) {
            ignored("FinishedSending");
            return;
        }
        final long last = finishedSending.wrap(buffer, block, blockLength, version).lastSeqNo();
        session.onFinishedSending(conn, last);
        session.afterRecoveryStep(conn);
    }

    private void onNumbered(final FixpConnection conn, final DirectBuffer buffer, final int header,
                            final int length) {
        if (!conn.state().isReceiving()) {
            LOG.warn("FIXP session {}: a numbered message before the establishment; dropped", session.name());
            session.counters().countDecodeFailure();
            return;
        }
        session.recovery().onNumbered(buffer, header, length);
        session.afterRecoveryStep(conn);
    }

    /** A delivered {@code Applied} or {@code NotApplied}: logged and counted, nothing sent again. */
    void onApplied(final long number, final int templateId, final DirectBuffer buffer, final int header) {
        final int blockLength = FixpFraming.headerField(buffer, header, 0);
        final int version = FixpFraming.headerField(buffer, header, 3);
        final int block = header + FixpFraming.SBE_HEADER_LENGTH;
        if (templateId == APPLIED) {
            final AppliedDecoder d = applied.wrap(buffer, block, blockLength, version);
            LOG.debug("FIXP session {}: message {}: the market applied {} from {}", session.name(), number,
                    d.count(), d.fromSeqNo());
            session.counters().countApplied();
        } else {
            final NotAppliedDecoder d = notApplied.wrap(buffer, block, blockLength, version);
            LOG.warn("FIXP session {}: message {}: the market never received our {} from {}; nothing is sent "
                    + "again", session.name(), number, d.count(), d.fromSeqNo());
            session.counters().countNotApplied();
        }
    }

    private boolean isOwnId(final DirectBuffer buffer, final int block) {
        return session.isOwnId(FixpFraming.uuidMsb(buffer, block), FixpFraming.uuidLsb(buffer, block));
    }

    private static boolean isPendingId(final FixpConnection conn, final DirectBuffer buffer, final int block) {
        return FixpFraming.uuidMsb(buffer, block) == conn.pendingMsb
                && FixpFraming.uuidLsb(buffer, block) == conn.pendingLsb;
    }

    private void ignored(final String what) {
        LOG.warn("FIXP session {}: a {} that answers no request in progress, or names another session, ignored",
                session.name(), what);
    }
}
