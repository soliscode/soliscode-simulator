/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.Mockito;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.ExecutionReportEvent;
import com.soliscode.simulator.connector.artiogen.decoder.ExecutionReportDecoder;

import io.aeron.logbuffer.ControlledFragmentHandler.Action;
import uk.co.real_logic.artio.fields.DecimalFloat;
import uk.co.real_logic.artio.library.OnMessageInfo;
import uk.co.real_logic.artio.session.Session;
import uk.co.real_logic.artio.util.MutableAsciiBuffer;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Tests how {@link ArtioInboundSessionHandler} reads the numeric fields
 * of an execution report (F-003 R-16, T-0044): {@code LeavesQty},
 * {@code CumQty}, {@code LastQty}, and {@code LastPx} are FIX decimals,
 * so a whole number may arrive written with a fractional part of
 * zeros, and a fractional one must not be delivered as if it were
 * whole.
 */
final class ArtioInboundSessionHandlerExecutionReportTest {

    private static final AgentId AGENT = new AgentId("AGENT01");
    private static final long OE_SESSION_ID = 5L;
    private static final String HEADER = "8=FIX.4.4|9=000|35=8|49=MARKET|56=AGENT01.OE|34=7|52=20261007-12:00:00.000|";
    private static final String TRAILER = "10=000|";

    /** The four numeric fields the handler reads, each with a way to write it and to read it back. */
    private enum Field {
        LEAVES_QTY(151, ExecutionReportDecoder::leavesQty, ExecutionReportEvent::leavesQty),
        CUM_QTY(14, ExecutionReportDecoder::cumQty, ExecutionReportEvent::cumQty),
        LAST_QTY(32, ExecutionReportDecoder::lastQty, ExecutionReportEvent::lastQty),
        LAST_PX(31, ExecutionReportDecoder::lastPx, ExecutionReportEvent::lastPriceTicks);

        private final int tag;
        private final Function<ExecutionReportDecoder, DecimalFloat> decoded;
        private final Function<ExecutionReportEvent, Long> delivered;

        Field(final int tagArg, final Function<ExecutionReportDecoder, DecimalFloat> decodedArg,
              final Function<ExecutionReportEvent, Long> deliveredArg) {
            this.tag = tagArg;
            this.decoded = decodedArg;
            this.delivered = deliveredArg;
        }
    }

    private CapturingMailboxSink mailbox;
    private final AtomicInteger decodeFailures = new AtomicInteger();
    private final List<String> offTicks = new ArrayList<>();
    private ArtioMarketConnector connector;
    private ArtioInboundSessionHandler handler;
    private Session session;

    @BeforeEach
    void setUp() {
        mailbox = new CapturingMailboxSink();
        connector = new ArtioMarketConnector(
                AGENT, new FakeKernelHandle(1_000L), mailbox,
                new StubSessionSender("AGENT01.OE"), new StubSessionSender("AGENT01.MD"));
        handler = handlerOn(TestPrices.UNIT);
        session = Mockito.mock(Session.class);
        Mockito.when(session.id()).thenReturn(OE_SESSION_ID);
    }

    private ArtioInboundSessionHandler handlerOn(final PriceGrid prices) {
        return new ArtioInboundSessionHandler(
                id -> id == OE_SESSION_ID ? connector : null,
                id -> { },
                decodeFailures::incrementAndGet,
                new InboundSequence(),
                () -> { },
                prices,
                (symbol, field, price, ticks) -> offTicks.add(symbol + " " + field + " " + price + " " + ticks));
    }

    // ---- what Artio's decoder yields --------------------------------------

    /**
     * What the generated decoder hands the handler for a number written
     * four ways. Artio drops trailing zeros as it decodes, so a whole
     * number has scale 0 however it was written, and {@code value()}
     * alone is right for it. A fractional number keeps its scale, and
     * there {@code value()} alone is ten times the number: 100.5 reads
     * as 1005. Recorded in the F-003 design.
     */
    @ParameterizedTest
    @CsvSource({
        "100,    100,  0",
        "100.0,  100,  0",
        "100.00, 100,  0",
        "100.5,  1005, 1"
    })
    void artioYieldsTheDigitsAndTheScaleAsWritten(final String written, final long digits, final int scale) {
        for (final Field field : Field.values()) {
            final ExecutionReportDecoder decoder = decode(report(field, written));

            final DecimalFloat decoded = field.decoded.apply(decoder);

            assertThat(decoded.value()).as("%s written %s: value()", field, written).isEqualTo(digits);
            assertThat(decoded.scale()).as("%s written %s: scale()", field, written).isEqualTo(scale);
        }
    }

    // ---- what the handler delivers ----------------------------------------

    @ParameterizedTest
    @EnumSource(Field.class)
    void aWholeValueIsDeliveredAsItIs(final Field field) {
        deliver(report(field, "100"));

        assertThat(field.delivered.apply(onlyReport())).isEqualTo(100L);
        assertThat(decodeFailures.get()).isZero();
    }

    @ParameterizedTest
    @EnumSource(Field.class)
    void aValueWrittenWithTrailingZerosIsTheSameWholeNumber(final Field field) {
        deliver(report(field, "100.0"));
        deliver(report(field, "100.00"));
        deliver(report(field, "100.000000"));

        assertThat(executionReports()).hasSize(3)
                .allSatisfy(event -> assertThat(field.delivered.apply(event)).isEqualTo(100L));
        assertThat(decodeFailures.get()).isZero();
    }

    @ParameterizedTest
    @EnumSource(value = Field.class, names = "LAST_PX", mode = EnumSource.Mode.EXCLUDE)
    void aFractionalQuantityFailsTheReportAndIsNotDelivered(final Field field) {
        final Action action = deliver(report(field, "100.5"));

        assertThat(action).as("the poll thread carries on").isEqualTo(Action.CONTINUE);
        assertThat(executionReports()).as("nothing delivered as if it were whole").isEmpty();
        assertThat(decodeFailures.get()).isEqualTo(1);

        // And the handler is none the worse for it: the next report is read normally.
        deliver(report(field, "100"));
        assertThat(field.delivered.apply(onlyReport())).isEqualTo(100L);
        assertThat(decodeFailures.get()).isEqualTo(1);
    }

    @Test
    void aReportMixingWaysOfWritingWholeNumbersIsReadCorrectly() {
        deliver(body("151=60.0|14=40|32=40.00|31=101.000|"));

        final ExecutionReportEvent event = onlyReport();
        assertThat(event.leavesQty()).isEqualTo(60L);
        assertThat(event.cumQty()).isEqualTo(40L);
        assertThat(event.lastQty()).isEqualTo(40L);
        assertThat(event.lastPriceTicks()).isEqualTo(101L);
        assertThat(decodeFailures.get()).isZero();
    }

    @Test
    void oneFractionalQuantityAmongWholeOnesFailsTheWholeReport() {
        deliver(body("151=60.0|14=40|32=40.50|31=101.000|"));

        assertThat(executionReports()).isEmpty();
        assertThat(decodeFailures.get()).isEqualTo(1);
    }

    /** The decimal price, as venues send it, read back into ticks of the instrument's tick (T-0086). */
    @ParameterizedTest
    @CsvSource({
        "0.01,       265.01,    26501",
        "0.01,       265.010,   26501",
        "0.05,       20.05,     401",
        "0.00390625, 99.515625, 25476",
        "0.00390625, 99.5,      25472",
        "5,          125,       25"
    })
    void aDecimalLastPriceIsReadInTicksOfTheInstrumentsTick(final String tick, final String lastPx, final long ticks) {
        handler = handlerOn(PriceGrid.of(Map.of("AAPL", new BigDecimal(tick))));

        deliver(body("151=60|14=40|32=40|31=" + lastPx + "|"));

        assertThat(onlyReport().lastPriceTicks()).isEqualTo(ticks);
        assertThat(offTicks).isEmpty();
        assertThat(decodeFailures.get()).isZero();
    }

    @Test
    void aLastPriceOffTheTickIsTakenAtTheNearestTickAndReported() {
        handler = handlerOn(PriceGrid.of(Map.of("AAPL", new BigDecimal("0.05"))));

        deliver(body("151=60|14=40|32=40|31=20.07|"));
        deliver(body("151=60|14=40|32=40|31=20.075|"));

        assertThat(executionReports()).extracting(ExecutionReportEvent::lastPriceTicks).containsExactly(401L, 402L);
        assertThat(offTicks).containsExactly("AAPL LastPx (31) 20.07 401", "AAPL LastPx (31) 20.075 402");
        assertThat(decodeFailures.get()).isZero();
    }

    @Test
    void aReportForAnInstrumentWithoutATickReadsOnlyAZeroPrice() {
        handler = handlerOn(PriceGrid.NONE);

        deliver(body("151=0|14=0|32=0|31=0|"));
        assertThat(onlyReport().lastPriceTicks()).isZero();

        deliver(body("151=0|14=1|32=1|31=101|"));
        assertThat(executionReports()).as("a price it cannot read is not delivered").hasSize(1);
        assertThat(decodeFailures.get()).isEqualTo(1);
    }

    @Test
    void aReportWithoutLastQuantityAndPriceStillReadsTheOthers() {
        deliver(body("151=100.0|14=0.0|"));

        final ExecutionReportEvent event = onlyReport();
        assertThat(event.leavesQty()).isEqualTo(100L);
        assertThat(event.cumQty()).isZero();
        assertThat(event.lastQty()).isZero();
        assertThat(event.lastPriceTicks()).isZero();
    }

    @Test
    void aReportWithoutARequiredQuantityIsRefusedNotReadAsANumber() {
        deliver(body("14=40|32=40|31=101|"));
        deliver(body("151=60|32=40|31=101|"));

        assertThat(executionReports()).as("no LeavesQty, then no CumQty").isEmpty();
        assertThat(decodeFailures.get()).isEqualTo(2);
    }

    @Test
    void aFieldThatIsNotANumberFailsTheReport() {
        deliver(body("151=sixty|14=40|32=40|31=101|"));

        assertThat(executionReports()).isEmpty();
        assertThat(decodeFailures.get()).isEqualTo(1);
    }

    @Test
    void zeroAndSmallValuesWrittenWithAScaleAreRead() {
        deliver(body("151=0.00|14=5.0|32=5.0|31=7.0|"));

        final ExecutionReportEvent event = onlyReport();
        assertThat(event.leavesQty()).isZero();
        assertThat(event.cumQty()).isEqualTo(5L);
        assertThat(event.lastQty()).isEqualTo(5L);
        assertThat(event.lastPriceTicks()).isEqualTo(7L);
    }

    // ---- helpers -----------------------------------------------------------

    /** A report in which {@code field} is written as given and the other three are plain whole numbers. */
    private static String report(final Field field, final String written) {
        final StringBuilder numbers = new StringBuilder();
        for (final Field each : Field.values()) {
            numbers.append(each.tag).append('=').append(each == field ? written : "7").append('|');
        }
        return body(numbers.toString());
    }

    private static String body(final String numbers) {
        return HEADER + "37=ORDER1|11=AGENT01-1|17=EXEC1|150=F|39=1|55=AAPL|54=1|" + numbers + "6=0|" + TRAILER;
    }

    private static byte[] wire(final String message) {
        return message.replace('|', '\u0001').getBytes(StandardCharsets.US_ASCII);
    }

    private static ExecutionReportDecoder decode(final String message) {
        final byte[] bytes = wire(message);
        final ExecutionReportDecoder decoder = new ExecutionReportDecoder();
        decoder.decode(new MutableAsciiBuffer(bytes), 0, bytes.length);
        return decoder;
    }

    private Action deliver(final String message) {
        final byte[] bytes = wire(message);
        return handler.onMessage(new UnsafeBuffer(bytes), 0, bytes.length,
                1, session, 0, ExecutionReportDecoder.MESSAGE_TYPE, 0L, 0L, new OnMessageInfo().isValid(true));
    }

    private List<ExecutionReportEvent> executionReports() {
        return mailbox.entries().stream()
                .map(CapturingMailboxSink.Enqueued::event)
                .filter(ExecutionReportEvent.class::isInstance)
                .map(ExecutionReportEvent.class::cast)
                .toList();
    }

    private ExecutionReportEvent onlyReport() {
        final List<ExecutionReportEvent> reports = executionReports();
        assertThat(reports).hasSize(1);
        return reports.get(0);
    }
}
