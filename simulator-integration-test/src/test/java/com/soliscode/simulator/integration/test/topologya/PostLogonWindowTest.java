package com.soliscode.simulator.integration.test.topologya;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Function;
import java.util.function.Predicate;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.simulator.connector.ArtioConnectorBootstrap;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * What the market answers in the instant after an order-entry logon
 * (T-0076): a FIX client of its own, over a plain socket, logs on and
 * sends one message the moment the market's Logon reply has been read,
 * before anything else can happen, many times over.
 */
class PostLogonWindowTest {

    private static final Logger LOG = LoggerFactory.getLogger(PostLogonWindowTest.class);
    private static final String SOH = "\u0001";
    private static final DateTimeFormatter SENDING_TIME = DateTimeFormatter.ofPattern("yyyyMMdd-HH:mm:ss.SSS");
    private static final int LOGONS = 40;
    private static final int ANSWER_WAIT_MS = 3_000;
    private static final int LOGON_WAIT_MS = 10_000;
    private static final int MAX_RESENDS = 5;
    private static final int CHECKSUM_MODULUS = 256;
    private static final String LOOPBACK = "127.0.0.1";
    private static final String SESSION = "SIM_AGENT3.OE";

    @Nullable private static TopologyAFixture fixture;

    @BeforeAll
    static void startMarket() {
        fixture = TopologyAFixture.startWithoutConnectors(ArtioConnectorBootstrap.BootstrapConfig.defaults());
    }

    @AfterAll
    static void stopMarket() {
        final TopologyAFixture f = fixture;
        if (f != null) {
            f.close();
        }
    }

    @Test
    void anOrderSentAtOnceCanBeLost() throws IOException {
        final int[] answered = rounds("an order", List.of(PostLogonWindowTest::order));
        assertThat(answered[0]).as("orders answered").isPositive();
    }

    @Test
    void anOrderForAnUnknownSymbolSentAtOnceCanBeLost() throws IOException {
        final int[] answered = rounds("an order for an unknown symbol", List.of(PostLogonWindowTest::unknownSymbol));
        assertThat(answered[0]).as("rejects").isPositive();
    }

    @Test
    void aTestRequestIsAnsweredEvenWhenTheOrderAfterItIsLost() throws IOException {
        // Sent together: the TestRequest's Heartbeat does not show that order entry is open.
        final int[] answered = rounds("a TestRequest and then an order",
                List.of(PostLogonWindowTest::testRequest, PostLogonWindowTest::order));
        assertThat(answered[0]).as("TestRequests answered").isEqualTo(LOGONS);
    }

    @Test
    void anOrderSentOnceAnotherHasBeenAnsweredIsAnswered() throws IOException {
        // What the connector relies on (T-0076): once an order-entry request has been answered, the
        // session carries orders. The first is sent again until it is answered, as the connector does.
        final int[] answered = rounds("an order after an answered reject",
                List.of(PostLogonWindowTest::unknownSymbolUntilAnswered, PostLogonWindowTest::order));
        assertThat(answered[0]).as("first requests answered, sent again until they were").isEqualTo(LOGONS);
        assertThat(answered[1]).as("orders sent after the answer").isEqualTo(LOGONS);
    }

    /** One message to send right after logon, and what answers it. */
    private record Probe(String body, Predicate<String> answer, boolean resend) { }

    private static Probe order(final String id) {
        return new Probe(newOrder(id, "AAPL"), m -> m.contains(SOH + "11=" + id + SOH), false);
    }

    private static Probe unknownSymbol(final String id) {
        return new Probe(newOrder(id, "NOSUCH"), m -> m.contains(SOH + "11=" + id + SOH), false);
    }

    private static Probe unknownSymbolUntilAnswered(final String id) {
        return new Probe(newOrder(id, "NOSUCH"), m -> m.contains(SOH + "11=" + id + SOH), true);
    }

    private static Probe testRequest(final String id) {
        return new Probe(field("35", "1") + field("112", id), m -> m.contains(SOH + "112=" + id + SOH), false);
    }

    /** A one-share immediate-or-cancel limit buy at the lowest price: always answered, never resting. */
    private static String newOrder(final String id, final String symbol) {
        return field("35", "D") + field("11", id) + field("55", symbol) + field("54", "1") + field("38", "1")
                + field("40", "2") + field("44", "1") + field("59", "3") + field("60", now());
    }

    /**
     * Log on {@link #LOGONS} times. Each time, the moment the market's
     * Logon has been read, send the probes in one write, then wait for
     * their answers.
     *
     * @return how many of each probe were answered, by position
     */
    private int[] rounds(final String what, final List<Function<String, Probe>> probes) throws IOException {
        final TopologyAFixture f = fixture;
        assertThat(f).isNotNull();
        final int[] answered = new int[probes.size()];
        final List<Long> firstAnswerMillis = new ArrayList<>();
        int sentAgain = 0;
        int lostBehindAnswer = 0;
        for (int round = 1; round <= LOGONS; round++) {
            try (Socket socket = new Socket(LOOPBACK, f.orderEntryPort())) {
                socket.setTcpNoDelay(true);
                final FixStream fix = new FixStream(socket);
                fix.send(field("35", "A") + field("98", "0") + field("108", "30") + field("141", "Y"));
                assertThat(fix.await(m -> m.contains(SOH + "35=A" + SOH), LOGON_WAIT_MS))
                        .as("the market's Logon").isNotNull();
                final List<Probe> sent = new ArrayList<>();
                final StringBuilder bodies = new StringBuilder();
                for (int i = 0; i < probes.size(); i++) {
                    final Probe probe = probes.get(i).apply("W" + round + "-" + i + "-" + System.nanoTime());
                    sent.add(probe);
                    if (i == 0 || !sent.get(0).resend()) {
                        bodies.append(fix.frame(probe.body()));
                    }
                }
                final long start = System.nanoTime();
                fix.write(bodies.toString());
                final boolean[] got = new boolean[sent.size()];
                for (int i = 0; i < sent.size(); i++) {
                    final Probe probe = sent.get(i);
                    if (i > 0 && sent.get(0).resend()) {
                        fix.write(fix.frame(probe.body()));
                    }
                    String answer = fix.await(probe.answer(), ANSWER_WAIT_MS);
                    while (answer == null && probe.resend() && sentAgain < LOGONS * MAX_RESENDS) {
                        sentAgain++;
                        fix.write(fix.frame(probe.body()));
                        answer = fix.await(probe.answer(), ANSWER_WAIT_MS);
                    }
                    got[i] = answer != null;
                    if (got[i]) {
                        answered[i]++;
                        if (i == 0) {
                            firstAnswerMillis.add((System.nanoTime() - start) / 1_000_000L);
                        }
                    }
                }
                if (got[0] && sent.size() > 1 && !got[1]) {
                    lostBehindAnswer++;
                }
                fix.write(fix.frame(field("35", "5")));
                fix.await(m -> m.contains(SOH + "35=5" + SOH), LOGON_WAIT_MS);
            }
        }
        LOG.info("T-0076 window: {}, sent at once after logon {} times: answered {} (first answered in ms {}); "
                + "sent again {}; second lost though the first was answered {}", what, LOGONS,
                Arrays.toString(answered), firstAnswerMillis, sentAgain, lostBehindAnswer);
        return answered;
    }

    private static String field(final String tag, final String value) {
        return tag + "=" + value + SOH;
    }

    private static String now() {
        return ZonedDateTime.now(ZoneOffset.UTC).format(SENDING_TIME);
    }

    /** One FIX 4.4 session's messages, framed and checksummed by hand. */
    private static final class FixStream {

        private final Socket socket;
        private final InputStream in;
        private final OutputStream out;
        private final StringBuilder pending = new StringBuilder();
        private int nextSeq = 1;

        FixStream(final Socket socketArg) throws IOException {
            this.socket = socketArg;
            this.in = socketArg.getInputStream();
            this.out = socketArg.getOutputStream();
        }

        void send(final String body) throws IOException {
            write(frame(body));
        }

        /** The body framed as the next message: header, length, and checksum. */
        String frame(final String body) {
            final String header = field("49", SESSION) + field("56", "MARKET")
                    + field("34", Integer.toString(nextSeq++)) + field("52", now());
            final int type = body.indexOf(SOH) + 1;
            final String rest = body.substring(0, type) + header + body.substring(type);
            final String message = field("8", "FIX.4.4") + field("9", Integer.toString(rest.length())) + rest;
            int sum = 0;
            for (final byte b : message.getBytes(StandardCharsets.US_ASCII)) {
                sum += b;
            }
            return message + field("10", String.format("%03d", sum % CHECKSUM_MODULUS));
        }

        void write(final String messages) throws IOException {
            out.write(messages.getBytes(StandardCharsets.US_ASCII));
            out.flush();
        }

        /** The first message that matches, within the time; {@code null} if none came. */
        @Nullable String await(final Predicate<String> matches, final int millis) throws IOException {
            final long deadline = System.nanoTime() + millis * 1_000_000L;
            final byte[] chunk = new byte[4096];
            while (true) {
                final String message = next();
                if (message != null) {
                    if (matches.test(message)) {
                        return message;
                    }
                    continue;
                }
                final long left = (deadline - System.nanoTime()) / 1_000_000L;
                if (left <= 0L) {
                    return null;
                }
                socket.setSoTimeout((int) Math.max(1L, left));
                try {
                    final int read = in.read(chunk);
                    if (read < 0) {
                        return null;
                    }
                    pending.append(new String(chunk, 0, read, StandardCharsets.US_ASCII));
                } catch (final SocketTimeoutException e) {
                    return null;
                }
            }
        }

        private @Nullable String next() {
            final int end = pending.indexOf(SOH + "10=");
            if (end < 0 || pending.length() < end + 8) {
                return null;
            }
            final String message = pending.substring(0, end + 8);
            pending.delete(0, end + 8);
            return message;
        }
    }
}
