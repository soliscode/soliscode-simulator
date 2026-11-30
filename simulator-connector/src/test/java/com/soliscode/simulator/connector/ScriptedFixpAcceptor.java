/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.function.LongFunction;
import java.util.function.Predicate;

import org.agrona.MutableDirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;

import com.soliscode.simulator.connector.fixp.sbe.oe.generated.BusinessMessageRejectEncoder;
import com.soliscode.simulator.connector.fixp.sbe.oe.generated.ExecutionReportEncoder;
import com.soliscode.simulator.connector.fixp.sbe.oe.generated.NewOrderSingleDecoder;
import com.soliscode.simulator.connector.fixp.sbe.oe.generated.OrderCancelRejectEncoder;
import com.soliscode.simulator.connector.fixp.sbe.oe.generated.OrderMassCancelReportEncoder;
import com.soliscode.simulator.connector.fixp.sbe.oe.generated.PriceNULLDecoder;
import com.soliscode.simulator.connector.fixp.sbe.session.generated.AppliedEncoder;
import com.soliscode.simulator.connector.fixp.sbe.session.generated.EstablishDecoder;
import com.soliscode.simulator.connector.fixp.sbe.session.generated.EstablishmentAckEncoder;
import com.soliscode.simulator.connector.fixp.sbe.session.generated.EstablishmentRejectCode;
import com.soliscode.simulator.connector.fixp.sbe.session.generated.EstablishmentRejectEncoder;
import com.soliscode.simulator.connector.fixp.sbe.session.generated.FinishedReceivingEncoder;
import com.soliscode.simulator.connector.fixp.sbe.session.generated.FinishedSendingEncoder;
import com.soliscode.simulator.connector.fixp.sbe.session.generated.FlowType;
import com.soliscode.simulator.connector.fixp.sbe.session.generated.MessageHeaderEncoder;
import com.soliscode.simulator.connector.fixp.sbe.session.generated.NegotiateDecoder;
import com.soliscode.simulator.connector.fixp.sbe.session.generated.NegotiationRejectCode;
import com.soliscode.simulator.connector.fixp.sbe.session.generated.NegotiationRejectEncoder;
import com.soliscode.simulator.connector.fixp.sbe.session.generated.NegotiationResponseEncoder;
import com.soliscode.simulator.connector.fixp.sbe.session.generated.NotAppliedEncoder;
import com.soliscode.simulator.connector.fixp.sbe.session.generated.RestransmitRejectEncoder;
import com.soliscode.simulator.connector.fixp.sbe.session.generated.RetransmissionEncoder;
import com.soliscode.simulator.connector.fixp.sbe.session.generated.RetransmitRejectCode;
import com.soliscode.simulator.connector.fixp.sbe.session.generated.RetransmitRequestDecoder;
import com.soliscode.simulator.connector.fixp.sbe.session.generated.SequenceDecoder;
import com.soliscode.simulator.connector.fixp.sbe.session.generated.SequenceEncoder;
import com.soliscode.simulator.connector.fixp.sbe.session.generated.TerminateDecoder;
import com.soliscode.simulator.connector.fixp.sbe.session.generated.TerminateEncoder;
import com.soliscode.simulator.connector.fixp.sbe.session.generated.TerminationCode;
import com.soliscode.simulator.connector.fixp.sbe.session.generated.UnsequencedHeartbeatEncoder;

/**
 * A FIXP 1.1 acceptor for the session layer's tests, on a loopback port,
 * written with the same generated codecs: it answers as its script says
 * and records every frame it reads. By default it accepts a negotiation
 * (Recoverable), acknowledges an establishment with its own next number
 * and the keepalive asked for, answers the check of order entry with a
 * rejecting {@code ExecutionReport}, and answers a {@code Terminate} with
 * one of its own and a close. A test changes any of that, or sends frames
 * of its own, numbered by the acceptor's outbound count. Not a market.
 */
final class ScriptedFixpAcceptor implements AutoCloseable {

    /** What the acceptor does with a {@code Negotiate}. */
    enum Negotiation { ACCEPT, REJECT, WRONG_FLOW, SILENT }

    /** What the acceptor does with an {@code Establish}. */
    enum Establishment { ACK, ACK_NULL_NEXT, REJECT, UNNEGOTIATED_ONCE, SILENT }

    static final long WAIT_SECONDS = 10L;

    private static final long PARK_NANOS = 1_000_000L;
    private static final int HEADER_AT = FixpFraming.SOFH_LENGTH;

    private final ServerSocket server;
    private final Thread acceptor;
    private final List<Peer> peers = new CopyOnWriteArrayList<>();
    private final List<Frame> frames = new CopyOnWriteArrayList<>();
    private final AtomicLong nextOut = new AtomicLong(1L);
    private final AtomicLong appliedFrom = new AtomicLong();
    private volatile Negotiation negotiation = Negotiation.ACCEPT;
    private volatile Establishment establishment = Establishment.ACK;
    private volatile boolean answersChecks = true;
    private volatile boolean answersTerminate = true;
    private volatile long ackedKeepaliveMillis = -1L;
    private volatile long ackNextOverride = -1L;
    private volatile long msb;
    private volatile long lsb;

    ScriptedFixpAcceptor() throws IOException {
        server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        acceptor = new Thread(this::acceptLoop, "scripted-fixp-acceptor");
        acceptor.setDaemon(true);
        acceptor.start();
    }

    int port() {
        return server.getLocalPort();
    }

    void negotiation(final Negotiation next) {
        negotiation = next;
    }

    void establishment(final Establishment next) {
        establishment = next;
    }

    void answersChecks(final boolean answers) {
        answersChecks = answers;
    }

    void answersTerminate(final boolean answers) {
        answersTerminate = answers;
    }

    /** The keepalive interval the acknowledgement gives, or -1 for the one asked for. */
    void ackedKeepaliveMillis(final long millis) {
        ackedKeepaliveMillis = millis;
    }

    /** The next number the next acknowledgement gives, or -1 for the acceptor's own. */
    void ackNext(final long next) {
        ackNextOverride = next;
    }

    /** The acceptor's next outbound number, which its numbered frames take. */
    long nextOut() {
        return nextOut.get();
    }

    void nextOut(final long next) {
        nextOut.set(next);
    }

    long sessionMsb() {
        return msb;
    }

    long sessionLsb() {
        return lsb;
    }

    List<Frame> frames() {
        return List.copyOf(frames);
    }

    /** The frames of a session template read so far. */
    List<Frame> session(final int templateId) {
        return select(f -> f.schemaId == FixpFraming.SESSION_SCHEMA_ID && f.templateId == templateId);
    }

    /** The frames of an application template read so far. */
    List<Frame> application(final int templateId) {
        return select(f -> f.schemaId == OeSbeV1Application.SCHEMA_ID && f.templateId == templateId);
    }

    List<Frame> select(final Predicate<Frame> which) {
        final List<Frame> selected = new ArrayList<>();
        for (final Frame frame : frames) {
            if (which.test(frame)) {
                selected.add(frame);
            }
        }
        return selected;
    }

    int connections() {
        return peers.size();
    }

    @Nullable Peer latest() {
        return peers.isEmpty() ? null : peers.get(peers.size() - 1);
    }

    /** Waits for the first frame of a session template on or after a frame index. */
    Frame awaitSession(final int templateId, final int fromIndex) {
        final Frame[] found = new Frame[1];
        if (!await(() -> {
            final List<Frame> all = frames;
            for (int i = fromIndex; i < all.size(); i++) {
                final Frame f = all.get(i);
                if (f.schemaId == FixpFraming.SESSION_SCHEMA_ID && f.templateId == templateId) {
                    found[0] = f;
                    return true;
                }
            }
            return false;
        }, WAIT_SECONDS)) {
            throw new AssertionError("no session template " + templateId + " after frame " + fromIndex + ": "
                    + frames);
        }
        return found[0];
    }

    /** Sends a frame on the latest connection. */
    void send(final byte[] frame) {
        final Peer peer = latest();
        if (peer == null) {
            throw new AssertionError("no connection");
        }
        peer.send(frame);
    }

    /** Sends an application frame, taking the acceptor's next number. */
    long sendNumbered(final LongFunction<byte[]> frame) {
        final long number = nextOut.getAndIncrement();
        send(frame.apply(number));
        return number;
    }

    /** Closes the latest connection from the acceptor's side. */
    void dropLatest() {
        final Peer peer = latest();
        if (peer != null) {
            peer.close();
        }
    }

    boolean awaitClosed(final int peerIndex) {
        return await(() -> peers.size() > peerIndex && peers.get(peerIndex).closed, WAIT_SECONDS);
    }

    @Override
    public void close() throws IOException {
        server.close();
        for (final Peer peer : peers) {
            peer.close();
        }
    }

    static boolean await(final BooleanSupplier condition, final long seconds) {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() - deadline > 0L) {
                return false;
            }
            LockSupport.parkNanos(PARK_NANOS);
        }
        return true;
    }

    private void acceptLoop() {
        while (!server.isClosed()) {
            try {
                final Socket socket = server.accept();
                socket.setTcpNoDelay(true);
                final Peer peer = new Peer(socket, peers.size());
                peers.add(peer);
                final Thread reader = new Thread(() -> readLoop(peer), "scripted-fixp-peer-" + peer.index);
                reader.setDaemon(true);
                reader.start();
            } catch (final IOException e) {
                return;
            }
        }
    }

    private void readLoop(final Peer peer) {
        try (DataInputStream in = new DataInputStream(peer.socket.getInputStream())) {
            while (true) {
                final int length = in.readInt();
                final byte[] frame = new byte[length];
                final UnsafeBuffer view = new UnsafeBuffer(frame);
                view.putInt(0, length, ByteOrder.BIG_ENDIAN);
                in.readFully(frame, Integer.BYTES, length - Integer.BYTES);
                final Frame read = new Frame(peer.index, frame, System.nanoTime());
                frames.add(read);
                respond(peer, read);
            }
        } catch (final EOFException e) {
            peer.closed = true;
        } catch (final IOException e) {
            peer.closed = true;
        }
    }

    private void respond(final Peer peer, final Frame frame) {
        if (frame.schemaId == OeSbeV1Application.SCHEMA_ID) {
            respondApplication(frame);
            return;
        }
        switch (frame.templateId) {
            case FixpSessionMessages.NEGOTIATE -> onNegotiate(peer, frame);
            case FixpSessionMessages.ESTABLISH -> onEstablish(peer, frame);
            case FixpSessionMessages.TERMINATE -> {
                if (answersTerminate) {
                    peer.send(terminate(msb, lsb, TerminationCode.Finished, "Finished"));
                    peer.close();
                }
            }
            default -> { }
        }
    }

    private void onNegotiate(final Peer peer, final Frame frame) {
        final NegotiateDecoder d = new NegotiateDecoder().wrap(frame.buffer(), frame.block(), frame.blockLength,
                0);
        final long requestMsb = FixpFraming.uuidMsb(frame.buffer(), frame.block());
        final long requestLsb = FixpFraming.uuidLsb(frame.buffer(), frame.block());
        switch (negotiation) {
            case ACCEPT -> {
                msb = requestMsb;
                lsb = requestLsb;
                nextOut.set(1L);
                peer.send(negotiationResponse(requestMsb, requestLsb, d.timestamp(), FlowType.Recoverable));
            }
            case WRONG_FLOW -> peer.send(negotiationResponse(requestMsb, requestLsb, d.timestamp(),
                    FlowType.Unsequenced));
            case REJECT -> peer.send(negotiationReject(requestMsb, requestLsb, d.timestamp(),
                    NegotiationRejectCode.Credentials, "Authentication failed"));
            case SILENT -> { }
        }
    }

    private void onEstablish(final Peer peer, final Frame frame) {
        final EstablishDecoder d = new EstablishDecoder().wrap(frame.buffer(), frame.block(), frame.blockLength, 0);
        final long keepalive = ackedKeepaliveMillis < 0L ? d.keepaliveInterval() : ackedKeepaliveMillis;
        switch (establishment) {
            case ACK -> {
                final long next = ackNextOverride < 0L ? nextOut.get() : ackNextOverride;
                ackNextOverride = -1L;
                nextOut.set(next);
                peer.send(establishmentAck(msb, lsb, d.timestamp(), keepalive, next));
            }
            case ACK_NULL_NEXT -> peer.send(establishmentAck(msb, lsb, d.timestamp(), keepalive,
                    EstablishmentAckEncoder.nextSeqNoNullValue()));
            case REJECT -> peer.send(establishmentReject(msb, lsb, d.timestamp(),
                    EstablishmentRejectCode.KeepaliveInterval, "Keepalive interval out of bounds"));
            case UNNEGOTIATED_ONCE -> {
                establishment = Establishment.ACK;
                peer.send(establishmentReject(msb, lsb, d.timestamp(), EstablishmentRejectCode.Unnegotiated,
                        "Session not negotiated"));
            }
            case SILENT -> { }
        }
    }

    private void respondApplication(final Frame frame) {
        if (frame.templateId != OeSbeV1Codec.NEW_ORDER_SINGLE || !answersChecks) {
            return;
        }
        final NewOrderSingleDecoder d = new NewOrderSingleDecoder().wrap(frame.buffer(), frame.block(),
                frame.blockLength, 1);
        if (!WireProtocol.FIXP_1_1.checkSymbol().equals(d.symbol())) {
            return;
        }
        final String clOrdId = d.clOrdId();
        sendNumbered(n -> executionReport(n, clOrdId, "", d.symbol(), '1', '8', 0L, 0L,
                ExecutionReportEncoder.lastQtyNullValue(), PriceNULLDecoder.mantissaNullValue(), '2',
                "Unknown symbol"));
    }

    // ---- Frames ---------------------------------------------------------------------

    private static byte[] frame(final MutableDirectBuffer buffer, final int bodyLength) {
        final int length = FixpFraming.MIN_FRAME_LENGTH + bodyLength;
        FixpFraming.writeSofh(buffer, 0, length);
        final byte[] bytes = new byte[length];
        buffer.getBytes(0, bytes);
        return bytes;
    }

    private static UnsafeBuffer scratch() {
        return new UnsafeBuffer(new byte[8_192]);
    }

    static byte[] negotiationResponse(final long msb, final long lsb, final long timestamp, final FlowType flow) {
        final UnsafeBuffer b = scratch();
        final NegotiationResponseEncoder e = new NegotiationResponseEncoder()
                .wrapAndApplyHeader(b, HEADER_AT, new MessageHeaderEncoder());
        FixpFraming.putUuid(b, e.offset(), msb, lsb);
        e.requestTimestamp(timestamp).serverFlow(flow).putCredentials(new byte[0], 0, 0);
        return frame(b, e.encodedLength());
    }

    static byte[] negotiationReject(final long msb, final long lsb, final long timestamp,
                                    final NegotiationRejectCode code, final String reason) {
        final UnsafeBuffer b = scratch();
        final NegotiationRejectEncoder e = new NegotiationRejectEncoder()
                .wrapAndApplyHeader(b, HEADER_AT, new MessageHeaderEncoder());
        FixpFraming.putUuid(b, e.offset(), msb, lsb);
        e.requestTimestamp(timestamp).code(code).reason(reason);
        return frame(b, e.encodedLength());
    }

    static byte[] establishmentAck(final long msb, final long lsb, final long timestamp, final long keepalive,
                                   final long next) {
        final UnsafeBuffer b = scratch();
        final EstablishmentAckEncoder e = new EstablishmentAckEncoder()
                .wrapAndApplyHeader(b, HEADER_AT, new MessageHeaderEncoder());
        FixpFraming.putUuid(b, e.offset(), msb, lsb);
        e.requestTimestamp(timestamp).keepaliveInterval(keepalive).nextSeqNo(next);
        return frame(b, e.encodedLength());
    }

    static byte[] establishmentReject(final long msb, final long lsb, final long timestamp,
                                      final EstablishmentRejectCode code, final String reason) {
        final UnsafeBuffer b = scratch();
        final EstablishmentRejectEncoder e = new EstablishmentRejectEncoder()
                .wrapAndApplyHeader(b, HEADER_AT, new MessageHeaderEncoder());
        FixpFraming.putUuid(b, e.offset(), msb, lsb);
        e.requestTimestamp(timestamp).code(code).reason(reason);
        return frame(b, e.encodedLength());
    }

    static byte[] sequence(final long next) {
        final UnsafeBuffer b = scratch();
        final SequenceEncoder e = new SequenceEncoder().wrapAndApplyHeader(b, HEADER_AT, new MessageHeaderEncoder());
        e.nextSeqNo(next);
        return frame(b, e.encodedLength());
    }

    static byte[] heartbeat() {
        final UnsafeBuffer b = scratch();
        final UnsequencedHeartbeatEncoder e = new UnsequencedHeartbeatEncoder()
                .wrapAndApplyHeader(b, HEADER_AT, new MessageHeaderEncoder());
        return frame(b, e.encodedLength());
    }

    static byte[] retransmission(final long msb, final long lsb, final long timestamp, final long next,
                                 final long count) {
        final UnsafeBuffer b = scratch();
        final RetransmissionEncoder e = new RetransmissionEncoder()
                .wrapAndApplyHeader(b, HEADER_AT, new MessageHeaderEncoder());
        FixpFraming.putUuid(b, e.offset(), msb, lsb);
        e.requestTimestamp(timestamp).nextSeqNo(next).count(count);
        return frame(b, e.encodedLength());
    }

    static byte[] retransmitReject(final long msb, final long lsb, final long timestamp,
                                   final RetransmitRejectCode code, final String reason) {
        final UnsafeBuffer b = scratch();
        final RestransmitRejectEncoder e = new RestransmitRejectEncoder()
                .wrapAndApplyHeader(b, HEADER_AT, new MessageHeaderEncoder());
        FixpFraming.putUuid(b, e.offset(), msb, lsb);
        e.requestTimestamp(timestamp).code(code).reason(reason);
        return frame(b, e.encodedLength());
    }

    static byte[] terminate(final long msb, final long lsb, final TerminationCode code, final String reason) {
        final UnsafeBuffer b = scratch();
        final TerminateEncoder e = new TerminateEncoder().wrapAndApplyHeader(b, HEADER_AT, new MessageHeaderEncoder());
        FixpFraming.putUuid(b, e.offset(), msb, lsb);
        e.code(code).reason(reason);
        return frame(b, e.encodedLength());
    }

    static byte[] finishedSending(final long msb, final long lsb, final long last) {
        final UnsafeBuffer b = scratch();
        final FinishedSendingEncoder e = new FinishedSendingEncoder()
                .wrapAndApplyHeader(b, HEADER_AT, new MessageHeaderEncoder());
        FixpFraming.putUuid(b, e.offset(), msb, lsb);
        e.lastSeqNo(last);
        return frame(b, e.encodedLength());
    }

    static byte[] finishedReceiving(final long msb, final long lsb) {
        final UnsafeBuffer b = scratch();
        final FinishedReceivingEncoder e = new FinishedReceivingEncoder()
                .wrapAndApplyHeader(b, HEADER_AT, new MessageHeaderEncoder());
        FixpFraming.putUuid(b, e.offset(), msb, lsb);
        return frame(b, e.encodedLength());
    }

    static byte[] applied(final long from, final long count) {
        final UnsafeBuffer b = scratch();
        final AppliedEncoder e = new AppliedEncoder().wrapAndApplyHeader(b, HEADER_AT, new MessageHeaderEncoder());
        e.fromSeqNo(from).count(count);
        return frame(b, e.encodedLength());
    }

    static byte[] notApplied(final long from, final long count) {
        final UnsafeBuffer b = scratch();
        final NotAppliedEncoder e = new NotAppliedEncoder().wrapAndApplyHeader(b, HEADER_AT,
                new MessageHeaderEncoder());
        e.fromSeqNo(from).count(count);
        return frame(b, e.encodedLength());
    }

    /** A session-schema frame of any template and block, its block zeroed. */
    static byte[] rawSession(final int templateId, final int blockLength, final int bodyLength) {
        return raw(FixpFraming.SESSION_SCHEMA_ID, templateId, blockLength, bodyLength);
    }

    /** A frame of any schema, template and block, its body of {@code bodyLength} zeroed bytes. */
    static byte[] raw(final int schemaId, final int templateId, final int blockLength, final int bodyLength) {
        final UnsafeBuffer b = scratch();
        b.putShort(HEADER_AT, (short) blockLength, ByteOrder.LITTLE_ENDIAN);
        b.putShort(HEADER_AT + 2, (short) templateId, ByteOrder.LITTLE_ENDIAN);
        b.putShort(HEADER_AT + 4, (short) schemaId, ByteOrder.LITTLE_ENDIAN);
        b.putShort(HEADER_AT + 6, (short) 0, ByteOrder.LITTLE_ENDIAN);
        return frame(b, bodyLength);
    }

    static byte[] executionReport(final long seqNum, final String clOrdId, final String origClOrdId,
                                  final String symbol, final char side, final char execType, final long leaves,
                                  final long cum, final long lastQty, final long lastPx, final char ordType,
                                  final String text) {
        final UnsafeBuffer b = scratch();
        final ExecutionReportEncoder e = new ExecutionReportEncoder()
                .wrapAndApplyHeader(b, HEADER_AT, new com.soliscode.simulator.connector.fixp.sbe.oe.generated
                        .MessageHeaderEncoder());
        e.seqNum(seqNum).sendingTimeEpochNs(0L).orderId(7L).clOrdId(clOrdId).origClOrdId(origClOrdId)
                .execId("E1").execType((byte) execType).ordStatus((byte) execType).symbol(symbol)
                .side((byte) side).orderQty(10L).ordType((byte) ordType).lastQty(lastQty).leavesQty(leaves)
                .cumQty(cum);
        e.lastPx().mantissa(lastPx);
        e.price().mantissa(PriceNULLDecoder.mantissaNullValue());
        e.text(text);
        return frame(b, e.encodedLength());
    }

    static byte[] cancelReject(final long seqNum, final String clOrdId, final String origClOrdId,
                               final char responseTo, final int reason, final String text) {
        final UnsafeBuffer b = scratch();
        final OrderCancelRejectEncoder e = new OrderCancelRejectEncoder()
                .wrapAndApplyHeader(b, HEADER_AT, new com.soliscode.simulator.connector.fixp.sbe.oe.generated
                        .MessageHeaderEncoder());
        e.seqNum(seqNum).orderId("NONE").clOrdId(clOrdId).origClOrdId(origClOrdId).ordStatus((byte) '8')
                .cxlRejResponseTo((byte) responseTo).cxlRejReason(reason).text(text);
        return frame(b, e.encodedLength());
    }

    static byte[] businessReject(final long seqNum, final long refSeqNum, final int refMsgType,
                                 final short reason, final String refId, final String text) {
        final UnsafeBuffer b = scratch();
        final BusinessMessageRejectEncoder e = new BusinessMessageRejectEncoder()
                .wrapAndApplyHeader(b, HEADER_AT, new com.soliscode.simulator.connector.fixp.sbe.oe.generated
                        .MessageHeaderEncoder());
        e.seqNum(seqNum).refSeqNum(refSeqNum).refMsgType(refMsgType).businessRejectReason(reason)
                .businessRejectRefId(refId).text(text);
        return frame(b, e.encodedLength());
    }

    static byte[] massCancelReport(final long seqNum) {
        final UnsafeBuffer b = scratch();
        final OrderMassCancelReportEncoder e = new OrderMassCancelReportEncoder()
                .wrapAndApplyHeader(b, HEADER_AT, new com.soliscode.simulator.connector.fixp.sbe.oe.generated
                        .MessageHeaderEncoder());
        e.seqNum(seqNum).orderId("NONE").clOrdId("1").text("");
        return frame(b, e.encodedLength());
    }

    // ---- What was read ----------------------------------------------------------------

    /** A frame the acceptor read. */
    static final class Frame {
        final int peer;
        final byte[] bytes;
        final long readAt;
        final int blockLength;
        final int templateId;
        final int schemaId;

        Frame(final int peerArg, final byte[] bytesArg, final long readAtArg) {
            this.peer = peerArg;
            this.bytes = bytesArg;
            this.readAt = readAtArg;
            final UnsafeBuffer view = new UnsafeBuffer(bytesArg);
            this.blockLength = FixpFraming.headerField(view, HEADER_AT, 0);
            this.templateId = FixpFraming.headerField(view, HEADER_AT, 1);
            this.schemaId = FixpFraming.headerField(view, HEADER_AT, 2);
        }

        UnsafeBuffer buffer() {
            return new UnsafeBuffer(bytes);
        }

        int block() {
            return FixpFraming.MIN_FRAME_LENGTH;
        }

        long sequenceNext() {
            return new SequenceDecoder().wrap(buffer(), block(), blockLength, 0).nextSeqNo();
        }

        long establishNext() {
            return new EstablishDecoder().wrap(buffer(), block(), blockLength, 0).nextSeqNo();
        }

        long establishKeepalive() {
            return new EstablishDecoder().wrap(buffer(), block(), blockLength, 0).keepaliveInterval();
        }

        long negotiateTimestamp() {
            return new NegotiateDecoder().wrap(buffer(), block(), blockLength, 0).timestamp();
        }

        int negotiateFlow() {
            return new NegotiateDecoder().wrap(buffer(), block(), blockLength, 0).clientFlowRaw();
        }

        String negotiateCredentials() {
            final NegotiateDecoder d = new NegotiateDecoder().wrap(buffer(), block(), blockLength, 0);
            final byte[] credentials = new byte[d.credentialsLength()];
            d.getCredentials(credentials, 0, credentials.length);
            return new String(credentials, java.nio.charset.StandardCharsets.UTF_8);
        }

        long establishTimestamp() {
            return new EstablishDecoder().wrap(buffer(), block(), blockLength, 0).timestamp();
        }

        long requestTimestamp() {
            return new RetransmitRequestDecoder().wrap(buffer(), block(), blockLength, 0).timestamp();
        }

        long requestFrom() {
            return new RetransmitRequestDecoder().wrap(buffer(), block(), blockLength, 0).fromSeqNo();
        }

        long requestCount() {
            return new RetransmitRequestDecoder().wrap(buffer(), block(), blockLength, 0).count();
        }

        int terminateCode() {
            return new TerminateDecoder().wrap(buffer(), block(), blockLength, 0).codeRaw();
        }

        String terminateReason() {
            return new TerminateDecoder().wrap(buffer(), block(), blockLength, 0).reason();
        }

        long uuidMsb() {
            return FixpFraming.uuidMsb(buffer(), block());
        }

        long uuidLsb() {
            return FixpFraming.uuidLsb(buffer(), block());
        }

        @Override
        public String toString() {
            return "peer " + peer + " schema " + schemaId + " template " + templateId;
        }
    }

    /** One accepted connection. */
    static final class Peer {
        final Socket socket;
        final int index;
        volatile boolean closed;

        Peer(final Socket socketArg, final int indexArg) {
            this.socket = socketArg;
            this.index = indexArg;
        }

        synchronized void send(final byte[] frame) {
            try {
                final OutputStream out = socket.getOutputStream();
                out.write(frame);
                out.flush();
            } catch (final IOException e) {
                closed = true;
            }
        }

        void close() {
            closed = true;
            try {
                socket.close();
            } catch (final IOException e) {
                closed = true;
            }
        }
    }
}
