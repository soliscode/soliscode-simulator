/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

import org.jspecify.annotations.Nullable;

/**
 * A FIX counterparty for the bootstrap's tests, over a plain socket: it
 * answers a {@code Logon} in the session's own {@code BeginString}
 * ({@code FIXT.1.1} with {@code DefaultApplVerID} 9 for FIX 5.0 SP2), a
 * {@code TestRequest}, a {@code ResendRequest} (with a gap fill), and,
 * unless told otherwise, the order-entry check (an order, answered with
 * a rejecting {@code ExecutionReport}) and a {@code Logout}. Everything
 * else it reads and records. Its outbound numbers are kept per session
 * name across connections, so that a session that continues its numbers
 * finds them continued. Not a market: just enough of one.
 */
final class FakeFixAcceptor implements AutoCloseable {

    private static final char SOH = '\u0001';
    private static final DateTimeFormatter SENDING_TIME = DateTimeFormatter.ofPattern("yyyyMMdd-HH:mm:ss.SSS");
    private static final long WAIT_PARK_NANOS = 1_000_000L;

    private final ServerSocket server;
    private final Thread acceptor;
    private final List<Connection> connections = new CopyOnWriteArrayList<>();
    /** Every message read, by session name, with SOH shown as a bar. */
    private final Map<String, List<String>> received = new ConcurrentHashMap<>();
    /** The next outbound MsgSeqNum of each session name. */
    private final Map<String, AtomicInteger> nextOutbound = new ConcurrentHashMap<>();
    private final AtomicInteger executions = new AtomicInteger();
    private volatile boolean answersLogons = true;
    /** Until true, a Logon waits for its answer; null for none. */
    private volatile java.util.function.@Nullable BooleanSupplier logonGate;
    private volatile boolean answersChecks = true;
    private volatile boolean answersResendRequests = true;
    /** The session names whose Logout goes unanswered. */
    private final Set<String> silentOnLogout = ConcurrentHashMap.newKeySet();
    /** How many numbers the next Logon answering a continued session skips, so that the session asks again. */
    private volatile int logonGap;

    FakeFixAcceptor() throws IOException {
        server = new ServerSocket(0);
        acceptor = new Thread(this::acceptLoop, "fake-fix-acceptor");
        acceptor.setDaemon(true);
        acceptor.start();
    }

    int port() {
        return server.getLocalPort();
    }

    /** Holds each Logon's answer until the gate opens (or ten seconds pass). */
    void holdLogonsUntil(final java.util.function.@Nullable BooleanSupplier gate) {
        this.logonGate = gate;
    }

    void answersLogons(final boolean answers) {
        this.answersLogons = answers;
    }

    void answersChecks(final boolean answers) {
        this.answersChecks = answers;
    }

    /** Leave the Logout of the session of that name unanswered, and its connection open. */
    void ignoresLogoutFrom(final String compId) {
        silentOnLogout.add(compId);
    }

    void answersResendRequests(final boolean answers) {
        this.answersResendRequests = answers;
    }

    void skipsOnNextContinuedLogon(final int gap) {
        this.logonGap = gap;
    }

    /** The messages of that type read from the session of that name, in order. */
    List<String> received(final String compId, final String msgType) {
        final List<String> all = received.getOrDefault(compId, List.of());
        final List<String> of = new ArrayList<>();
        for (final String message : all) {
            if (msgType.equals(field(message, "35"))) {
                of.add(message);
            }
        }
        return of;
    }

    /** Close, from this side, every connection of the session of that name, as a network fault would. */
    void drop(final String compId) {
        for (final Connection connection : connections) {
            if (compId.equals(connection.compId)) {
                connection.close();
            }
        }
    }

    /** Whether the session of that name has a connection the other side has closed, and none open. */
    boolean closedByPeer(final String compId) {
        boolean closed = false;
        for (final Connection connection : connections) {
            if (compId.equals(connection.compId)) {
                if (!connection.closedByPeer) {
                    return false;
                }
                closed = true;
            }
        }
        return closed;
    }

    /** Wait, up to {@code seconds}, for the condition; whether it held. */
    static boolean await(final BooleanSupplier condition, final long seconds) {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() - deadline > 0L) {
                return false;
            }
            LockSupport.parkNanos(WAIT_PARK_NANOS);
        }
        return true;
    }

    /** The value of a tag in a message shown with bars, or null. */
    static @Nullable String field(final String message, final String tag) {
        final String key = "|" + tag + "=";
        final int at = ("|" + message).indexOf(key);
        if (at < 0) {
            return null;
        }
        final int start = at + key.length() - 1;
        final int end = message.indexOf('|', start);
        return message.substring(start, end < 0 ? message.length() : end);
    }

    @Override
    public void close() throws IOException {
        server.close();
        for (final Connection connection : connections) {
            connection.close();
        }
    }

    private void acceptLoop() {
        while (!server.isClosed()) {
            try {
                final Connection connection = new Connection(server.accept());
                connections.add(connection);
                final Thread reader = new Thread(connection::readLoop, "fake-fix-connection");
                reader.setDaemon(true);
                reader.start();
            } catch (final IOException e) {
                return;
            }
        }
    }

    /** One connection: reads messages and answers them, one at a time, on its own thread. */
    private final class Connection {

        private final Socket socket;
        @Nullable private volatile String compId;
        private volatile boolean closedByPeer;
        private String beginString = "FIX.4.4";

        Connection(final Socket socketArg) {
            this.socket = socketArg;
        }

        void readLoop() {
            try (InputStream in = socket.getInputStream()) {
                final ByteArrayOutputStream pending = new ByteArrayOutputStream();
                final byte[] chunk = new byte[4096];
                while (true) {
                    final int read = in.read(chunk);
                    if (read < 0) {
                        closedByPeer = true;
                        return;
                    }
                    pending.write(chunk, 0, read);
                    String text = pending.toString(StandardCharsets.US_ASCII);
                    int end = messageEnd(text);
                    while (end > 0) {
                        onMessage(text.substring(0, end).replace(SOH, '|'));
                        text = text.substring(end);
                        end = messageEnd(text);
                    }
                    pending.reset();
                    pending.write(text.getBytes(StandardCharsets.US_ASCII));
                }
            } catch (final SocketException e) {
                // Closed from this side.
            } catch (final IOException e) {
                throw new IllegalStateException(e);
            }
        }

        void close() {
            try {
                socket.close();
            } catch (final IOException e) {
                throw new IllegalStateException(e);
            }
        }

        /** Where the first whole message ends, past its checksum's SOH, or -1. */
        private static int messageEnd(final String text) {
            final int checksum = text.indexOf(SOH + "10=");
            if (checksum < 0) {
                return -1;
            }
            final int end = text.indexOf(SOH, checksum + 1);
            return end < 0 ? -1 : end + 1;
        }

        private void onMessage(final String message) throws IOException {
            final String sender = field(message, "49");
            if (sender == null) {
                return;
            }
            compId = sender;
            received.computeIfAbsent(sender, name -> new CopyOnWriteArrayList<>()).add(message);
            final String type = String.valueOf(field(message, "35"));
            switch (type) {
                case "A" -> onLogon(sender, message);
                case "1" -> send(sender, "0", Map.of("112", String.valueOf(field(message, "112"))));
                case "2" -> {
                    if (answersResendRequests) {
                        gapFill(sender, Integer.parseInt(String.valueOf(field(message, "7"))));
                    }
                }
                case "5" -> {
                    if (!silentOnLogout.contains(sender)) {
                        send(sender, "5", Map.of());
                        close();
                    }
                }
                case "D" -> {
                    if (answersChecks) {
                        reject(sender, message);
                    }
                }
                default -> { }
            }
        }

        private void onLogon(final String sender, final String message) throws IOException {
            if (!answersLogons) {
                return;
            }
            final java.util.function.BooleanSupplier gate = logonGate;
            if (gate != null) {
                final boolean _ = await(gate, 10L);
            }
            beginString = String.valueOf(field(message, "8"));
            final boolean reset = "Y".equals(field(message, "141"));
            final AtomicInteger next = nextOutbound.computeIfAbsent(sender, name -> new AtomicInteger(1));
            if (reset) {
                next.set(1);
            } else {
                next.addAndGet(logonGap);
                logonGap = 0;
            }
            final Map<String, String> body = new LinkedHashMap<>();
            body.put("98", "0");
            body.put("108", String.valueOf(field(message, "108")));
            if (reset) {
                body.put("141", "Y");
            }
            if ("FIXT.1.1".equals(beginString)) {
                body.put("1137", "9");
            }
            send(sender, "A", body);
        }

        /** Answer a ResendRequest from {@code begin} with one gap fill to the next number. */
        private void gapFill(final String sender, final int begin) throws IOException {
            final int next = nextOutbound.computeIfAbsent(sender, name -> new AtomicInteger(1)).get();
            final Map<String, String> body = new LinkedHashMap<>();
            body.put("123", "Y");
            body.put("36", String.valueOf(next));
            write(sender, "4", begin, true, body);
        }

        private void reject(final String sender, final String order) throws IOException {
            final Map<String, String> body = new LinkedHashMap<>();
            body.put("37", "NONE");
            body.put("11", String.valueOf(field(order, "11")));
            body.put("17", "E" + executions.incrementAndGet());
            body.put("150", "8");
            body.put("39", "8");
            body.put("55", String.valueOf(field(order, "55")));
            body.put("54", String.valueOf(field(order, "54")));
            body.put("151", "0");
            body.put("14", "0");
            body.put("6", "0");
            body.put("58", "unknown instrument");
            send(sender, "8", body);
        }

        private void send(final String sender, final String msgType, final Map<String, String> body)
                throws IOException {
            final int seq = nextOutbound.computeIfAbsent(sender, name -> new AtomicInteger(1)).getAndIncrement();
            write(sender, msgType, seq, false, body);
        }

        private void write(final String sender, final String msgType, final int seq, final boolean possDup,
                           final Map<String, String> body) throws IOException {
            final String now = ZonedDateTime.now(ZoneOffset.UTC).format(SENDING_TIME);
            final StringBuilder rest = new StringBuilder()
                    .append("35=").append(msgType).append(SOH)
                    .append("49=MARKET").append(SOH)
                    .append("56=").append(sender).append(SOH)
                    .append("34=").append(seq).append(SOH);
            if (possDup) {
                rest.append("43=Y").append(SOH).append("122=").append(now).append(SOH);
            }
            rest.append("52=").append(now).append(SOH);
            for (final Map.Entry<String, String> field : body.entrySet()) {
                rest.append(field.getKey()).append('=').append(field.getValue()).append(SOH);
            }
            final String head = "8=" + beginString + SOH + "9=" + rest.length() + SOH;
            final String unsummed = head + rest;
            int sum = 0;
            for (final byte b : unsummed.getBytes(StandardCharsets.US_ASCII)) {
                sum += b;
            }
            final String message = unsummed + "10=" + String.format("%03d", sum % 256) + SOH;
            final OutputStream out = socket.getOutputStream();
            synchronized (this) {
                out.write(message.getBytes(StandardCharsets.US_ASCII));
                out.flush();
            }
        }
    }
}
