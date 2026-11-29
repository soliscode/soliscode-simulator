/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;

import com.soliscode.simulator.agent.api.ClOrdId;
import com.soliscode.simulator.agent.api.OrderType;
import com.soliscode.simulator.agent.api.Side;
import com.soliscode.simulator.agent.api.TimeInForce;

import uk.co.real_logic.artio.builder.Encoder;
import uk.co.real_logic.artio.session.Session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Tests the threading discipline T-0025 established: an Artio {@link
 * Session} is only ever touched while holding the library lock, and
 * no code outside the two classes that own the lock calls {@code
 * trySend} or {@code FixLibrary.poll}.
 */
final class ArtioSessionSenderLockingTest {

    private static final FixOutboundMessage.NewOrder ORDER = new FixOutboundMessage.NewOrder(
            new ClOrdId("AGENT01-1"), "AAPL", Side.BUY, OrderType.LIMIT, TimeInForce.DAY, 100, 19000, null);

    private ReentrantLock lock;
    private Session session;
    private ArtioSessionSender sender;

    @BeforeEach
    void setUp() {
        lock = new ReentrantLock(true);
        session = Mockito.mock(Session.class);
        sender = new ArtioSessionSender(session, "AGENT01.OE", lock, new LibraryLockTimes(), VenueClock.MACHINE,
                TestPrices.UNIT);
    }

    @Test
    void shouldHoldLibraryLockWhileSending() {
        final boolean[] heldDuringSend = new boolean[1];
        Mockito.when(session.trySend(ArgumentMatchers.any(Encoder.class))).thenAnswer(invocation -> {
            heldDuringSend[0] = lock.isHeldByCurrentThread();
            return 1L;
        });

        assertThat(sender.send(ORDER)).isTrue();

        assertThat(heldDuringSend[0]).as("lock held inside trySend").isTrue();
        assertThat(lock.isLocked()).as("lock released after send").isFalse();
    }

    /** F-003 R-32 (T-0136): a FIX 5.0 SP2 market-data session sends no order, and nothing reaches the session. */
    @Test
    void shouldRefuseAnOrderOnAFix50Sp2Session() {
        final ArtioSessionSender fixt = new ArtioSessionSender(session, "AGENT01.MD", lock, new LibraryLockTimes(),
                VenueClock.MACHINE, TestPrices.UNIT, WireProtocol.FIX_5_0_SP2);

        assertThatThrownBy(() -> fixt.send(ORDER)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("a FIX 5.0 SP2 market-data session sends no NewOrder (AGENT01.MD)");
        Mockito.verify(session, Mockito.never()).trySend(ArgumentMatchers.any(Encoder.class));
        assertThat(lock.isLocked()).as("lock released").isFalse();
    }

    @Test
    void shouldStampOrdersInTheMarketsTimeWhenItsClockIsOffset() {
        final Duration offset = Duration.ofHours(-8).plusMinutes(-44);
        final ArtioSessionSender offsetSender =
                new ArtioSessionSender(session, "AGENT01.OE", lock, new LibraryLockTimes(), VenueClock.offset(offset),
                        TestPrices.UNIT);
        final String[] sent = new String[1];
        Mockito.when(session.trySend(ArgumentMatchers.any(Encoder.class))).thenAnswer(invocation -> {
            sent[0] = invocation.getArgument(0).toString();
            return 1L;
        });

        final Instant before = Instant.now();
        assertThat(offsetSender.send(ORDER)).isTrue();
        final Instant after = Instant.now();

        final Matcher stamp = Pattern.compile("\\d{8}-\\d{2}:\\d{2}:\\d{2}\\.\\d{3}").matcher(sent[0]);
        assertThat(stamp.find()).as("a TransactTime in %s", sent[0]).isTrue();
        final Instant stamped = LocalDateTime.parse(stamp.group(), DateTimeFormatter.ofPattern("yyyyMMdd-HH:mm:ss.SSS"))
                .toInstant(ZoneOffset.UTC);
        assertThat(stamped).isBetween(before.plus(offset).minusMillis(1), after.plus(offset));
    }

    @Test
    void shouldReportBackpressureAndReleaseLock() {
        Mockito.when(session.trySend(ArgumentMatchers.any(Encoder.class))).thenReturn(-2L);

        assertThat(sender.send(ORDER)).isFalse();
        assertThat(lock.isLocked()).isFalse();
    }

    @Test
    void shouldReleaseLockAndPropagateWhenSendThrows() {
        Mockito.when(session.trySend(ArgumentMatchers.any(Encoder.class)))
                .thenThrow(new IndexOutOfBoundsException("corrupt claim"));

        assertThatThrownBy(() -> sender.send(ORDER)).isInstanceOf(IndexOutOfBoundsException.class);
        assertThat(lock.isLocked()).as("lock released after a failed send").isFalse();
    }

    @Test
    void shouldHoldLibraryLockWhileReadingSessionState() {
        final boolean[] held = new boolean[1];
        Mockito.when(session.isActive()).thenAnswer(invocation -> {
            held[0] = lock.isHeldByCurrentThread();
            return true;
        });

        assertThat(sender.isLoggedOn()).isTrue();
        assertThat(held[0]).isTrue();
        assertThat(lock.isLocked()).isFalse();
    }

    @Test
    void shouldHoldLibraryLockWhileRequestingDisconnect() {
        final boolean[] held = new boolean[1];
        Mockito.when(session.isConnected()).thenReturn(true);
        Mockito.when(session.requestDisconnect()).thenAnswer(invocation -> {
            held[0] = lock.isHeldByCurrentThread();
            return 1L;
        });

        sender.requestDisconnect();

        assertThat(held[0]).isTrue();
        assertThat(lock.isLocked()).isFalse();
    }

    @Test
    void shouldNotDisconnectASessionThatIsNotConnected() {
        Mockito.when(session.isConnected()).thenReturn(false);

        sender.requestDisconnect();

        Mockito.verify(session, Mockito.never()).requestDisconnect();
    }

    @Test
    void shouldHoldLibraryLockWhileLoggingOut() {
        final boolean[] held = new boolean[1];
        Mockito.when(session.isActive()).thenReturn(true);
        Mockito.when(session.startLogout()).thenAnswer(invocation -> {
            held[0] = lock.isHeldByCurrentThread();
            return 1L;
        });

        sender.logout();

        assertThat(held[0]).isTrue();
        assertThat(lock.isLocked()).isFalse();
        Mockito.verify(session, Mockito.never()).requestDisconnect();
    }

    @Test
    void shouldDropTheConnectionWhenTheLogoutCannotBeWritten() {
        Mockito.when(session.isActive()).thenReturn(true);
        Mockito.when(session.isConnected()).thenReturn(true);
        Mockito.when(session.startLogout()).thenReturn(-1L);

        sender.logout();

        Mockito.verify(session).requestDisconnect();
    }

    @Test
    void shouldNotLogOutASessionThatIsNotLoggedOn() {
        Mockito.when(session.isActive()).thenReturn(false);

        sender.logout();

        Mockito.verify(session, Mockito.never()).startLogout();
    }

    @Test
    void shouldHoldLibraryLockWhileReadingWhetherItIsConnected() {
        final boolean[] held = new boolean[1];
        Mockito.when(session.isConnected()).thenAnswer(invocation -> {
            held[0] = lock.isHeldByCurrentThread();
            return true;
        });

        assertThat(sender.isConnected()).isTrue();
        assertThat(held[0]).isTrue();
        assertThat(lock.isLocked()).isFalse();
    }

    @Test
    void shouldSendWhenCallerAlreadyHoldsTheLock() {
        // An inbound handler runs inside FixLibrary.poll, which already holds the lock.
        Mockito.when(session.trySend(ArgumentMatchers.any(Encoder.class))).thenReturn(1L);

        lock.lock();
        try {
            assertThat(sender.send(ORDER)).isTrue();
            assertThat(lock.getHoldCount()).isEqualTo(1);
        } finally {
            lock.unlock();
        }
    }

    @Test
    void onlyTheLockOwnersTouchTrySendAndPoll() throws IOException {
        final Path sources = Path.of("src/main/java/com/soliscode/simulator/connector");
        final List<Path> offenders;
        try (Stream<Path> files = Files.walk(sources)) {
            offenders = files
                    .filter(p -> p.toString().endsWith(".java"))
                    .filter(p -> !p.endsWith("ArtioSessionSender.java"))
                    .filter(p -> !p.endsWith("ArtioConnectorBootstrap.java"))
                    .filter(ArtioSessionSenderLockingTest::callsTrySendOrPoll)
                    .toList();
        }

        assertThat(offenders)
                .as("only ArtioSessionSender and ArtioConnectorBootstrap may call trySend / FixLibrary.poll")
                .isEmpty();
    }

    private static boolean callsTrySendOrPoll(final Path file) {
        try {
            return Files.readAllLines(file).stream()
                    .map(String::strip)
                    .filter(line -> !line.startsWith("*") && !line.startsWith("//") && !line.startsWith("/*"))
                    .anyMatch(line -> line.contains(".trySend(") || line.contains(".poll("));
        } catch (final IOException e) {
            throw new IllegalStateException("cannot read " + file, e);
        }
    }
}
