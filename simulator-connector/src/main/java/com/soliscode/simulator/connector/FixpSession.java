/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.channels.SelectionKey;
import java.nio.channels.SocketChannel;
import java.nio.channels.UnresolvedAddressException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.simulator.connector.fixp.sbe.session.generated.TerminationCode;

/**
 * One FIXP order-entry session, by name, for the run (F-003 R-33, design
 * "FIXP 1.1 order entry"): its FIXP session id, the next number out, the
 * market's numbering ({@link FixpRecovery}), and its present connection.
 * It outlives connections: a reconnect establishes the same id again, and
 * negotiates a new one only when the market no longer knows it.
 *
 * <p>Every read, every timer and every change of state runs on its I/O
 * thread, which calls the connector without holding any lock. Other
 * threads open, re-establish, log out and drop it, each by a task handed
 * to that thread, and send through {@link FixpSessionSender}.
 */
final class FixpSession {

    private static final Logger LOG = LoggerFactory.getLogger(FixpSession.class);
    private static final long PARK_NANOS = 1_000_000L;
    private static final long CLOSE_FLUSH_NANOS = 500_000_000L;
    private static final long WAIT_MARGIN_NANOS = 1_000_000_000L;
    private static final long NULL_UINT64 = -1L;

    private final String name;
    private final ArtioConnectorBootstrap.SessionEndpoint endpoint;
    private final FixpApplication application;
    private final byte[] credentials;
    private final long keepaliveMillis;
    private final FixpIoLoop loop;
    private final FixpCounters counters;
    private final PriceGrid prices;
    private final VenueClock venueClock;
    private final long logonTimeoutNanos;
    private final long logoutTimeoutNanos;
    private final int sendBufferBytes;
    private final FixpRecovery recovery;
    private final FixpSessionMessages messages;
    private final List<byte[]> beforeAttach = new ArrayList<>();
    private final List<Long> beforeAttachNumbers = new ArrayList<>();

    private volatile @Nullable FixpConnection connection;
    private volatile @Nullable OrderEntryEvents events;
    private volatile @Nullable Attempt attempt;
    private FixpApplication.Codec inbound;
    private int generation;
    private boolean hasId;
    private long idMsb;
    private long idLsb;
    private long nextOut = 1L;
    private boolean everEstablished;
    private long lastTimestamp;

    FixpSession(final String nameArg, final ArtioConnectorBootstrap.SessionEndpoint endpointArg,
                final FixpIoLoop loopArg, final FixpCounters countersArg,
                final ArtioConnectorBootstrap.BootstrapConfig config, final PriceGrid pricesArg) {
        this.name = nameArg;
        this.endpoint = endpointArg;
        final FixpSettings settings = Objects.requireNonNull(endpointArg.fixp(), "a FIXP endpoint's settings");
        this.application = settings.applicationSchema();
        this.credentials = application.credentials(nameArg);
        this.keepaliveMillis = settings.keepaliveInterval().toMillis();
        this.loop = loopArg;
        this.counters = countersArg;
        this.prices = pricesArg;
        this.venueClock = config.venueClock();
        this.logonTimeoutNanos = config.logonTimeoutNanos();
        this.logoutTimeoutNanos = config.logoutTimeoutNanos();
        this.sendBufferBytes = config.fixpSendBufferBytes();
        this.inbound = application.newCodec(pricesArg);
        this.recovery = new FixpRecovery(nameArg, countersArg, logonTimeoutNanos, config.fixpRetransmitBatch(),
                new RecoverySink());
        this.messages = new FixpSessionMessages(this);
    }

    String name() {
        return name;
    }

    FixpCounters counters() {
        return counters;
    }

    FixpRecovery recovery() {
        return recovery;
    }

    @Nullable FixpConnection connection() {
        return connection;
    }

    /** Makes a connection made by a test, over a channel of its own, the session's present one. */
    void adoptForTest(final FixpConnection made) {
        connection = made;
    }

    // ---- Any thread -----------------------------------------------------------

    /**
     * Opens a connection and waits until the session is established and recovered, or the logon timeout
     * has passed with recovery still going on behind it; or, the market finishing, until the same session is
     * established again to go on with the finish.
     *
     * @return true if the session carries orders; false if it was established again to finish
     * @throws ArtioInitiationException if the connection, the negotiation or the establishment fails, naming
     *         the step, and the market's code and reason
     */
    boolean connectAndWait() {
        final Attempt next = new Attempt();
        loop.execute(() -> begin(next));
        final long deadline = System.nanoTime() + 2L * logonTimeoutNanos + WAIT_MARGIN_NANOS;
        while (!next.done) {
            if (System.nanoTime() - deadline > 0L) {
                final FixpConnection stuck = connection;
                if (stuck != null) {
                    loop.execute(() -> close(stuck, "no answer within the caller's wait"));
                }
                throw new ArtioInitiationException("FIXP session " + name + ": no answer within "
                        + Duration.ofNanos(logonTimeoutNanos), null);
            }
            LockSupport.parkNanos(PARK_NANOS);
        }
        final String failure = next.failure;
        if (failure != null) {
            throw new ArtioInitiationException("FIXP session " + name + ": " + failure, null);
        }
        return next.carriesOrders;
    }

    /** Gives the session its connector; what arrived before is handed over first, in order. */
    void attach(final OrderEntryEvents connector) {
        loop.execute(() -> {
            events = connector;
            for (int i = 0; i < beforeAttach.size(); i++) {
                final byte[] message = beforeAttach.get(i);
                decode(beforeAttachNumbers.get(i), new UnsafeBuffer(message), 0, message.length, connector);
            }
            beforeAttach.clear();
            beforeAttachNumbers.clear();
        });
    }

    /** Whether the connector has been attached. */
    boolean isAttached() {
        return events != null;
    }

    boolean isLoggedOn() {
        final FixpConnection current = connection;
        return current != null && current.state().isLoggedOn() && !current.isBroken();
    }

    boolean isConnected() {
        final FixpConnection current = connection;
        return current != null && current.state().isOpen();
    }

    /** Ends the session: {@code Terminate} (Finished), and the close when the market answers. */
    void logout() {
        final FixpConnection current = connection;
        if (current == null || !current.state().isLoggedOn()) {
            return;
        }
        loop.execute(() -> {
            if (current.state().isOpen() && current.state() != FixpState.TERMINATING) {
                if (current.sendTerminate(idMsb, idLsb, TerminationCode.Finished, "Finished")) {
                    current.state(FixpState.TERMINATING);
                } else {
                    close(current, "the Terminate could not be written");
                }
            }
        });
    }

    /** Drops the connection at once, with no {@code Terminate} (F-003 R-25). */
    void requestDisconnect() {
        final FixpConnection current = connection;
        if (current == null) {
            return;
        }
        loop.execute(() -> close(current, "disconnect requested"));
    }

    /** A sending thread's write failed: the connection is closed on the I/O thread, which reports it. */
    void onBroken(final FixpConnection broken) {
        loop.execute(() -> close(broken, "a write failed"));
    }

    // ---- The next number out: under the connection's write lock ------------------

    long nextOut() {
        return nextOut;
    }

    void takeNextOut() {
        nextOut++;
    }

    // ---- The I/O thread: connections ---------------------------------------------------

    private void begin(final Attempt next) {
        final FixpConnection current = connection;
        if (current != null && current.state().isOpen()) {
            close(current, "a new connection for the session");
        }
        attempt = next;
        openConnection(next);
    }

    /** Opens a new connection for the attempt: it negotiates if the session has no id, else establishes. */
    void openConnection(final Attempt next) {
        final SocketChannel channel;
        try {
            channel = SocketChannel.open();
        } catch (final IOException e) {
            fail(next, "connect to " + endpoint.host() + ":" + endpoint.port() + ": " + e);
            return;
        }
        final FixpConnection opened = new FixpConnection(this, ++generation, channel, application.newCodec(prices),
                sendBufferBytes, loop::wakeup);
        connection = opened;
        inbound = application.newCodec(prices);
        opened.logonDeadline = System.nanoTime() + logonTimeoutNanos;
        try {
            channel.configureBlocking(false);
            final boolean connected = channel.connect(new InetSocketAddress(endpoint.host(), endpoint.port()));
            loop.register(opened, channel, connected ? SelectionKey.OP_READ : SelectionKey.OP_CONNECT);
            if (connected) {
                onConnected(opened);
            }
        } catch (final IOException | UnresolvedAddressException e) {
            fail(next, "connect to " + endpoint.host() + ":" + endpoint.port() + ": " + e);
            opened.closeChannel();
        }
    }

    void onConnectable(final FixpConnection conn) {
        try {
            if (!((SocketChannel) conn.channel()).finishConnect()) {
                return;
            }
            conn.interest(SelectionKey.OP_READ);
        } catch (final IOException e) {
            failCurrent(conn, "connect to " + endpoint.host() + ":" + endpoint.port() + ": " + e.getMessage());
            return;
        }
        onConnected(conn);
    }

    private void onConnected(final FixpConnection conn) {
        if (hasId) {
            establish(conn);
        } else {
            negotiate(conn);
        }
    }

    void negotiate(final FixpConnection conn) {
        final UUID id = UUID.randomUUID();
        conn.pendingMsb = id.getMostSignificantBits();
        conn.pendingLsb = id.getLeastSignificantBits();
        conn.negotiateTimestamp = nextTimestamp();
        conn.state(FixpState.NEGOTIATING);
        if (!conn.sendNegotiate(conn.pendingMsb, conn.pendingLsb, conn.negotiateTimestamp, credentials)) {
            failCurrent(conn, "Negotiate could not be written");
        }
    }

    void establish(final FixpConnection conn) {
        conn.establishTimestamp = nextTimestamp();
        conn.state(FixpState.ESTABLISHING);
        if (!conn.sendEstablish(idMsb, idLsb, conn.establishTimestamp, keepaliveMillis, credentials)) {
            failCurrent(conn, "Establish could not be written");
        }
    }

    void onReadable(final FixpConnection conn) {
        final int read;
        try {
            read = conn.readSome();
        } catch (final IOException e) {
            drop(conn, "the read failed: " + e.getMessage());
            return;
        }
        if (read < 0) {
            drop(conn, "the market closed the connection");
            return;
        }
        messages.onBytes(conn);
    }

    void onWritable(final FixpConnection conn) {
        if (!conn.flush()) {
            drop(conn, "a write failed");
        } else if (conn.isFlushed()) {
            conn.interest(SelectionKey.OP_READ);
        }
    }

    /** A step on the I/O thread threw: the connection is closed. */
    void onFailure(final FixpConnection conn, final RuntimeException e) {
        failCurrent(conn, "failed: " + e);
    }

    // ---- The I/O thread: timers ---------------------------------------------------------

    /** The soonest any of the connection's timers is due. */
    long nextDeadline(final FixpConnection conn, final long now) {
        final FixpState state = conn.state();
        if (state == FixpState.CLOSING) {
            return conn.closeDeadline;
        }
        if (state == FixpState.TERMINATING || state == FixpState.CLOSED) {
            return now + TimeUnit.MILLISECONDS.toNanos(FixpIoLoop.MAX_SELECT_MILLIS);
        }
        if (!state.isEstablished()) {
            return conn.logonDeadline;
        }
        return Math.min(conn.lastSentNanos() + keepaliveNanos(conn),
                conn.lastHeardNanos + 2L * conn.ackedKeepaliveNanos);
    }

    void onTick(final FixpConnection conn, final long now) {
        final FixpState state = conn.state();
        if (state == FixpState.CLOSING) {
            onClosingTick(conn, now);
            return;
        }
        if (conn != connection) {
            return;
        }
        if (conn.isBroken()) {
            drop(conn, "a write failed");
        } else if (state == FixpState.CONNECTING || state == FixpState.NEGOTIATING
                || state == FixpState.ESTABLISHING) {
            if (now - conn.logonDeadline >= 0L) {
                failCurrent(conn, "no answer to " + step(state) + " within "
                        + Duration.ofNanos(logonTimeoutNanos));
            }
        } else if (state.isEstablished()) {
            onEstablishedTick(conn, now);
        }
    }

    /** A connection being closed: flushed while it can be, then closed. */
    private static void onClosingTick(final FixpConnection conn, final long now) {
        final boolean done = conn.isBroken() || !conn.flush() || conn.isFlushed();
        if (done || now - conn.closeDeadline >= 0L) {
            conn.session().closeNow(conn);
        }
    }

    private void onEstablishedTick(final FixpConnection conn, final long now) {
        if (conn.state() == FixpState.RECOVERING && conn.recoveryDeadline != 0L
                && now - conn.recoveryDeadline >= 0L) {
            LOG.warn("FIXP session {}: still recovering after {}; reported up, recovery going on behind it",
                    name, Duration.ofNanos(logonTimeoutNanos));
            conn.recoveryDeadline = 0L;
            enterEstablished(conn);
        }
        recovery.onTick(now, conn.flushedThrough(conn.requestMark));
        if (conn != connection || !conn.state().isEstablished()) {
            return;
        }
        if (conn.finishDeadline != 0L && now - conn.finishDeadline >= 0L) {
            LOG.warn("FIXP session {}: the market sent no Terminate within {} of FinishedReceiving; closing",
                    name, Duration.ofNanos(logoutTimeoutNanos));
            conn.abandonId = true;
            close(conn, "the finish was not ended by the market");
            return;
        }
        if (now - conn.lastHeardNanos > 2L * conn.ackedKeepaliveNanos) {
            LOG.warn("FIXP session {}: nothing heard from the market for {} ms; ending the connection", name,
                    TimeUnit.NANOSECONDS.toMillis(now - conn.lastHeardNanos));
            terminate(conn, "Keepalive lapsed");
            return;
        }
        if (now - conn.lastSentNanos() >= keepaliveNanos(conn) && !conn.sendSequence()) {
            drop(conn, "the keepalive could not be written");
        }
    }

    /** How long the simulator may stay silent: the smaller of the interval asked for and the one given. */
    private long keepaliveNanos(final FixpConnection conn) {
        return Math.min(TimeUnit.MILLISECONDS.toNanos(keepaliveMillis), conn.ackedKeepaliveNanos);
    }

    private static String step(final FixpState state) {
        return switch (state) {
            case CONNECTING -> "the connection";
            case NEGOTIATING -> "Negotiate";
            default -> "Establish";
        };
    }

    // ---- The I/O thread: what the market says ------------------------------------------

    /** The market accepted the negotiation: the id is the session's, and it establishes. */
    void onNegotiated(final FixpConnection conn, final int serverFlow) {
        if (serverFlow != 0) {
            failCurrent(conn, "Negotiate answered with a ServerFlow of " + serverFlow + ", not Recoverable (0)");
            return;
        }
        if (everEstablished) {
            recovery.reset();
            nextOut = 1L;
        }
        hasId = true;
        idMsb = conn.pendingMsb;
        idLsb = conn.pendingLsb;
        counters.countNegotiation();
        LOG.info("FIXP session {}: negotiated session id {}", name, new UUID(idMsb, idLsb));
        establish(conn);
    }

    /** The market refused the negotiation. */
    void onNegotiationRejected(final FixpConnection conn, final int code, final String reason) {
        failCurrent(conn, "Negotiate refused: code " + code + ", " + reason);
    }

    /** The market acknowledged the establishment, with its next number and its keepalive interval. */
    void onEstablishmentAck(final FixpConnection conn, final long keepaliveAckedMillis, final long nextSeqNo) {
        if (nextSeqNo == NULL_UINT64) {
            failCurrent(conn, "EstablishmentAck gives no NextSeqNo, which a Recoverable flow must");
            return;
        }
        conn.ackedKeepaliveNanos = TimeUnit.MILLISECONDS.toNanos(keepaliveAckedMillis);
        conn.loggedOn = true;
        conn.requireSequence();
        final boolean finishing = recovery.isFinishing() && !recovery.finishAnswered();
        conn.state(finishing ? FixpState.FINISHING : FixpState.RECOVERING);
        counters.countEstablishment();
        final boolean firstOfRun = !everEstablished;
        everEstablished = true;
        if (!recovery.onEstablished(nextSeqNo, firstOfRun)) {
            return;
        }
        LOG.info("FIXP session {}: established; the market's next number is {}, ours {}", name, nextSeqNo,
                nextOut);
        recovery.allowRequests();
        if (conn != connection || !conn.state().isEstablished()) {
            return;
        }
        if (finishing) {
            resumeFinish(conn);
        } else if (recovery.isRecovered()) {
            enterEstablished(conn);
        } else {
            conn.recoveryDeadline = System.nanoTime() + logonTimeoutNanos;
        }
    }

    /** The market refused the establishment: an unknown id is negotiated again in the same attempt. */
    void onEstablishmentRejected(final FixpConnection conn, final int code, final String reason) {
        final Attempt current = attempt;
        if (code == 0 && current != null && !current.done && !current.renegotiated) {
            LOG.info("FIXP session {}: the market does not know session id {} ({}); negotiating a new one",
                    name, new UUID(idMsb, idLsb), reason);
            current.renegotiated = true;
            hasId = false;
            closeNow(conn);
            openConnection(current);
            return;
        }
        failCurrent(conn, "Establish refused: code " + code + ", " + reason);
    }

    /** The market's {@code Sequence}. */
    void onSequence(final FixpConnection conn, final long nextSeqNo) {
        recovery.onSequence(nextSeqNo);
        afterRecoveryStep(conn);
    }

    /** After the market's numbers moved: in or out of Recovering. */
    void afterRecoveryStep(final FixpConnection conn) {
        if (conn != connection) {
            return;
        }
        final FixpState state = conn.state();
        if (state == FixpState.RECOVERING && recovery.isRecovered()) {
            enterEstablished(conn);
        } else if (state == FixpState.ESTABLISHED && !recovery.isRecovered()) {
            conn.state(FixpState.RECOVERING);
        }
    }

    /** The market's {@code Terminate}: answered unless it answers ours, and the connection closed. */
    void onTerminate(final FixpConnection conn, final int code, final String reason) {
        if (conn.terminateSent) {
            close(conn, "the market answered the Terminate");
            return;
        }
        if (recovery.finishAnswered()) {
            LOG.info("FIXP session {}: the market ended its finish (code {}, {})", name, code, reason);
            conn.abandonId = true;
        } else {
            LOG.warn("FIXP session {}: the market ended the connection: code {}, {}", name, code, reason);
        }
        final boolean _ = conn.sendTerminate(idMsb, idLsb, TerminationCode.Finished, "Finished");
        if (conn.loggedOn) {
            close(conn, "the market sent Terminate");
        } else {
            failCurrent(conn, "the market ended the connection: code " + code + ", " + reason);
        }
    }

    /** The market's {@code FinishedSending}. */
    void onFinishedSending(final FixpConnection conn, final long lastSeqNo) {
        if (conn.state().isLoggedOn()) {
            conn.state(FixpState.FINISHING);
            // An attempt still waiting (recovering after a reconnect) ends, with order entry not up.
            final Attempt current = attempt;
            if (current != null && !current.done) {
                current.done = true;
            }
        }
        recovery.onFinishedSending(lastSeqNo);
    }

    /** A frame that cannot be read: {@code Terminate}, and the connection closed. */
    void onFrameError(final FixpConnection conn, final String what) {
        LOG.error("FIXP session {}: a frame from the market could not be read ({}); ending the connection", name,
                what);
        counters.countFrameError();
        terminate(conn, "Decoding error: " + what);
    }

    /** Whether a message names this session's id. */
    boolean isOwnId(final long msb, final long lsb) {
        return hasId && msb == idMsb && lsb == idLsb;
    }

    /** Hands one delivered message to the application, or keeps it until the connector is attached. */
    void decode(final long number, final DirectBuffer buffer, final int offset, final int length,
                final @Nullable OrderEntryEvents connector) {
        final int templateId = FixpFraming.headerField(buffer, offset, 1);
        final int schemaId = FixpFraming.headerField(buffer, offset, 2);
        if (schemaId == FixpFraming.SESSION_SCHEMA_ID) {
            messages.onApplied(number, templateId, buffer, offset);
            return;
        }
        if (connector == null) {
            final byte[] copy = new byte[length];
            buffer.getBytes(offset, copy);
            beforeAttach.add(copy);
            beforeAttachNumbers.add(number);
            return;
        }
        if (schemaId != application.schemaId()) {
            LOG.warn("FIXP session {}: message {} is of schema {}, neither the session's nor {}'s; dropped", name,
                    number, schemaId, application.name());
            counters.countDecodeFailure();
            return;
        }
        final int blockLength = FixpFraming.headerField(buffer, offset, 0);
        final int version = FixpFraming.headerField(buffer, offset, 3);
        inbound.onMessage(number, templateId, blockLength, version, buffer, offset + FixpFraming.SBE_HEADER_LENGTH,
                length - FixpFraming.SBE_HEADER_LENGTH, connector, counters);
    }

    // ---- The I/O thread: endings -------------------------------------------------------

    /** Ends the connection with {@code Terminate} (UnspecifiedError). */
    void terminate(final FixpConnection conn, final String reason) {
        if (!conn.state().isOpen() || conn.state() == FixpState.CLOSING) {
            return;
        }
        final boolean _ = conn.sendTerminate(idMsb, idLsb, TerminationCode.UnspecifiedError, reason);
        close(conn, reason);
    }

    /** The connection dropped, or must be dropped: closed with no {@code Terminate}. */
    void drop(final FixpConnection conn, final String why) {
        close(conn, why);
    }

    /** A failure before the session is up: the attempt fails and the connection is closed. */
    private void failCurrent(final FixpConnection conn, final String why) {
        final Attempt current = attempt;
        if (current != null && !current.done && conn == connection) {
            fail(current, why);
        }
        close(conn, why);
    }

    private void fail(final Attempt failed, final String why) {
        if (!failed.done) {
            failed.failure = why;
            failed.done = true;
        }
    }

    private void enterEstablished(final FixpConnection conn) {
        conn.state(FixpState.ESTABLISHED);
        conn.recoveryDeadline = 0L;
        final Attempt current = attempt;
        if (current != null && !current.done) {
            current.carriesOrders = true;
            current.done = true;
        }
    }

    /**
     * The same session established again while the market was finishing: the finish goes on, the
     * connection carries no orders, and the attempt ends without order entry reported up.
     */
    private void resumeFinish(final FixpConnection conn) {
        LOG.info("FIXP session {}: re-established while the market finishes; the finish goes on", name);
        conn.state(FixpState.FINISHING);
        final Attempt current = attempt;
        if (current != null && !current.done) {
            current.done = true;
        }
    }

    /** Starts the close: a {@code Terminate} queued is flushed for a moment first. */
    void close(final FixpConnection conn, final String why) {
        final FixpState state = conn.state();
        if (state == FixpState.CLOSED || state == FixpState.CLOSING) {
            return;
        }
        LOG.info("FIXP session {}: closing connection {}: {}", name, conn.generation(), why);
        conn.state(FixpState.CLOSING);
        conn.closeDeadline = System.nanoTime() + CLOSE_FLUSH_NANOS;
        if (conn == connection) {
            onCurrentClosing(conn, why);
        }
        if (conn.isBroken() || !conn.flush() || conn.isFlushed()) {
            closeNow(conn);
        } else {
            // Nothing more is read once the close starts: only what is queued is still written.
            conn.interest(SelectionKey.OP_WRITE);
        }
    }

    /** The present connection is closing: its attempt fails, its in-flight state goes, maybe its id. */
    private void onCurrentClosing(final FixpConnection conn, final String why) {
        final Attempt current = attempt;
        if (current != null) {
            fail(current, why);
        }
        recovery.onConnectionClosed();
        if (conn.abandonId || recovery.finishAnswered()) {
            hasId = false;
        }
    }

    /** Closes the channel, and tells the connector of a session that was up. */
    void closeNow(final FixpConnection conn) {
        if (conn.state() != FixpState.CLOSING && conn == connection) {
            recovery.onConnectionClosed();
        }
        conn.closeChannel();
        final OrderEntryEvents connector = events;
        if (conn.loggedOn && connector != null) {
            conn.loggedOn = false;
            connector.onSessionStateChange(SessionRole.ORDER_ENTRY, false);
        }
    }

    /** The next request timestamp: the venue clock's nanoseconds, never repeated for the session. */
    long nextTimestamp() {
        final long now = FixpFraming.venueNanos(venueClock);
        lastTimestamp = now > lastTimestamp ? now : lastTimestamp + 1L;
        return lastTimestamp;
    }

    /** One open or re-establishment, and whoever waits for it. */
    static final class Attempt {
        private volatile boolean done;
        private volatile boolean carriesOrders;
        private volatile @Nullable String failure;
        private boolean renegotiated;
    }

    /** What the recovery asks of the session, on the I/O thread. */
    private final class RecoverySink implements FixpRecovery.Sink {

        @Override
        public void deliver(final long number, final DirectBuffer buffer, final int offset, final int length) {
            decode(number, buffer, offset, length, events);
        }

        @Override
        public long request(final long fromSeqNo, final long count) {
            final FixpConnection conn = connection;
            if (conn == null || !conn.state().isEstablished()) {
                return -1L;
            }
            final long timestamp = nextTimestamp();
            LOG.info("FIXP session {}: asking for {} from {}", name, count, fromSeqNo);
            final long mark = conn.sendRetransmitRequest(idMsb, idLsb, timestamp, fromSeqNo, count);
            if (mark < 0L) {
                drop(conn, "the RetransmitRequest could not be written");
                return -1L;
            }
            conn.requestMark = mark;
            return timestamp;
        }

        @Override
        public void terminate(final String reason) {
            final FixpConnection conn = connection;
            if (conn != null) {
                FixpSession.this.terminate(conn, reason);
            }
        }

        @Override
        public void finishedReceiving() {
            final FixpConnection conn = connection;
            if (conn == null) {
                return;
            }
            if (!conn.sendFinishedReceiving(idMsb, idLsb)) {
                drop(conn, "FinishedReceiving could not be written");
            } else if (conn.finishDeadline == 0L) {
                // Armed once: a repeated FinishedSending is answered, and does not put the end off.
                conn.finishDeadline = System.nanoTime() + logoutTimeoutNanos;
            }
        }

        @Override
        public void finishFailed() {
            final FixpConnection conn = connection;
            if (conn != null) {
                conn.abandonId = true;
                FixpSession.this.terminate(conn, "Finish incomplete");
            }
        }
    }
}
