package com.soliscode.simulator.connector;

import java.util.function.LongConsumer;
import java.util.function.LongFunction;

import org.agrona.DirectBuffer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.simulator.agent.api.ClOrdId;
import com.soliscode.simulator.agent.api.ExecType;
import com.soliscode.simulator.agent.api.ExecutionReportEvent;
import com.soliscode.simulator.agent.api.KernelHandle;
import com.soliscode.simulator.agent.api.MarketDataEvent;
import com.soliscode.simulator.agent.api.OrderCancelRejectEvent;
import com.soliscode.simulator.agent.api.Side;
import com.soliscode.simulator.agent.api.TradingStatusEvent;
import com.soliscode.simulator.connector.codec.decoder.ExecutionReportDecoder;
import com.soliscode.simulator.connector.codec.decoder.HeaderDecoder;
import com.soliscode.simulator.connector.codec.decoder.MarketDataIncrementalRefreshDecoder;
import com.soliscode.simulator.connector.codec.decoder.MarketDataRequestRejectDecoder;
import com.soliscode.simulator.connector.codec.decoder.MarketDataSnapshotFullRefreshDecoder;
import com.soliscode.simulator.connector.codec.decoder.OrderCancelRejectDecoder;
import com.soliscode.simulator.connector.codec.decoder.SecurityStatusDecoder;

import io.aeron.logbuffer.ControlledFragmentHandler.Action;
import uk.co.real_logic.artio.fields.DecimalFloat;
import uk.co.real_logic.artio.library.OnMessageInfo;
import uk.co.real_logic.artio.library.SessionHandler;
import uk.co.real_logic.artio.messages.DisconnectReason;
import uk.co.real_logic.artio.session.Session;
import uk.co.real_logic.artio.util.MutableAsciiBuffer;

/**
 * Per-Artio-session inbound dispatch handler. Owned by {@link
 * ArtioConnectorBootstrap}'s {@code SessionAcquireHandler}; one
 * instance per acquired {@link Session}.
 *
 * <p>Decodes inbound application messages and routes them to the
 * corresponding {@link ArtioMarketConnector} via a lookup function
 * keyed on {@link Session#id()}.
 *
 * <p>Decodes {@code ExecutionReport} (35=8) and {@code
 * OrderCancelReject} (35=9) via the generated Artio FIX 4.4 codec, and
 * {@code MarketDataSnapshotFullRefresh} (35=W) / {@code
 * MarketDataIncrementalRefresh} (35=X) via {@link
 * InboundMarketDataDecoder}, which also holds this session's
 * per-instrument books. A {@code MarketDataRequestReject} (35=Y) is
 * logged and passed to the connector, which fails the subscription.
 * Other application messages are accepted and ignored
 * (CONTINUE returned). A message that fails to decode is logged and
 * dropped; it never propagates out of the poll thread. Every such drop
 * is reported to the decode-failure callback, and an order-entry
 * message that fails to decode is logged with its raw FIX text, so the
 * failure can be diagnosed from the log line alone.
 *
 * <p>An application message is taken in once (T-0082). One Artio has
 * marked invalid is passed over: it refused it, or found a gap before
 * it and asked for it again. One resent, marked {@code PossDupFlag=Y},
 * that the session name's {@link InboundSequence} has already taken in
 * is dropped and counted. Session messages are left to Artio and not
 * counted: they are numbered in the same series, but the market's own
 * {@code ResendRequest} can arrive ahead of the messages it is
 * resending. Resent market data is dropped too: a book is restored by the
 * snapshot a resubscription brings, not by replaying old updates.
 *
 * <p>Threading: callbacks fire on the Artio library poll thread; the
 * decoders, the buffer, the books, and the value-extraction scratch
 * state are all owned exclusively by that single thread.
 */
final class ArtioInboundSessionHandler implements SessionHandler {

    private static final Logger LOG = LoggerFactory.getLogger(ArtioInboundSessionHandler.class);

    private static final char SOH = '\u0001';
    private static final int BYTE_MASK = 0xFF;
    private static final long EXECUTION_REPORT_MSG_TYPE = ExecutionReportDecoder.MESSAGE_TYPE;
    private static final long ORDER_CANCEL_REJECT_MSG_TYPE = OrderCancelRejectDecoder.MESSAGE_TYPE;
    private static final long MD_SNAPSHOT_MSG_TYPE = MarketDataSnapshotFullRefreshDecoder.MESSAGE_TYPE;
    private static final long MD_INCREMENTAL_MSG_TYPE = MarketDataIncrementalRefreshDecoder.MESSAGE_TYPE;
    private static final long MD_REQUEST_REJECT_MSG_TYPE = MarketDataRequestRejectDecoder.MESSAGE_TYPE;
    private static final long SECURITY_STATUS_MSG_TYPE = SecurityStatusDecoder.MESSAGE_TYPE;

    private final LongFunction<@Nullable ArtioMarketConnector> connectorByLong;
    private final LongConsumer evictBySessionId;
    private final Runnable onDecodeFailure;
    private final InboundSequence sequence;
    private final Runnable onDuplicate;
    private final HeaderDecoder headerDecoder = new HeaderDecoder();
    private final ExecutionReportDecoder erDecoder = new ExecutionReportDecoder();
    private final OrderCancelRejectDecoder cancelRejectDecoder = new OrderCancelRejectDecoder();
    private final MarketDataRequestRejectDecoder mdRejectDecoder = new MarketDataRequestRejectDecoder();
    private final SecurityStatusDecoder securityStatusDecoder = new SecurityStatusDecoder();
    private final InboundMarketDataDecoder mdDecoder;
    private final PriceGrid prices;
    private final PriceGrid.OffTickListener offTick;
    private final MutableAsciiBuffer asciiBuffer = new MutableAsciiBuffer();

    /**
     * @param connectorByLongArg lookup of the connector that owns the
     *        {@link Session} on which a given inbound message arrived,
     *        keyed on {@code session.id()}. Returns {@code null} for
     *        unknown sessions, in which case the handler drops the
     *        message with a logged warning.
     * @param evictBySessionIdArg called on session disconnect to drop
     *        the bootstrap's connector reference for that session id;
     *        prevents unbounded growth of the route map across
     *        reconnects.
     * @param onDecodeFailureArg called once for every inbound message
     *        that is dropped because it could not be decoded
     * @param sequenceArg what the session's name has taken in, kept
     *        across its reconnects
     * @param onDuplicateArg called once for every resent message that is
     *        dropped because it was taken in before
     * @param pricesArg each instrument's tick, by which the decimal
     *        prices that arrive are turned into ticks (T-0086)
     * @param offTickArg told of a price that is not a whole number of
     *        its instrument's ticks
     */
    ArtioInboundSessionHandler(
            final LongFunction<@Nullable ArtioMarketConnector> connectorByLongArg,
            final LongConsumer evictBySessionIdArg,
            final Runnable onDecodeFailureArg,
            final InboundSequence sequenceArg,
            final Runnable onDuplicateArg,
            final PriceGrid pricesArg,
            final PriceGrid.OffTickListener offTickArg) {
        this.connectorByLong = connectorByLongArg;
        this.evictBySessionId = evictBySessionIdArg;
        this.onDecodeFailure = onDecodeFailureArg;
        this.sequence = sequenceArg;
        this.onDuplicate = onDuplicateArg;
        this.prices = pricesArg;
        this.offTick = offTickArg;
        this.mdDecoder = new InboundMarketDataDecoder(pricesArg, offTickArg);
    }

    @Override
    public Action onMessage(final DirectBuffer buffer,
                            final int offset,
                            final int length,
                            final int libraryId,
                            final Session session,
                            final int sequenceIndex,
                            final long messageType,
                            final long timestampInNs,
                            final long position,
                            final OnMessageInfo messageInfo) {
        if (!isApplicationMessage(messageType)) {
            // Session messages are Artio's, and their numbers interleave with a resend's.
            return Action.CONTINUE;
        }
        if (!messageInfo.isValid()) {
            // Artio refused it, or asked for it again because of a gap before it.
            return Action.CONTINUE;
        }
        asciiBuffer.wrap(buffer);
        headerDecoder.reset();
        headerDecoder.decode(asciiBuffer, offset, length);
        final boolean possDup = headerDecoder.hasPossDupFlag() && headerDecoder.possDupFlag();
        if (!sequence.take(headerDecoder.msgSeqNum(), possDup)) {
            onDuplicate.run();
            return Action.CONTINUE;
        }
        if (messageType == EXECUTION_REPORT_MSG_TYPE) {
            onExecutionReport(buffer, offset, length, session);
        } else if (messageType == ORDER_CANCEL_REJECT_MSG_TYPE) {
            onOrderCancelReject(buffer, offset, length, session);
        } else if (messageType == MD_SNAPSHOT_MSG_TYPE) {
            if (!possDup) {
                onMarketData(buffer, offset, length, session, true);
            }
        } else if (messageType == MD_INCREMENTAL_MSG_TYPE) {
            if (!possDup) {
                onMarketData(buffer, offset, length, session, false);
            }
        } else if (messageType == MD_REQUEST_REJECT_MSG_TYPE) {
            onMarketDataRequestReject(buffer, offset, length, session);
        } else if (messageType == SECURITY_STATUS_MSG_TYPE) {
            // Resent ones too, which the session missed: in order, the last is where the instrument stands.
            onSecurityStatus(buffer, offset, length, session);
        }
        return Action.CONTINUE;
    }

    private static boolean isApplicationMessage(final long messageType) {
        return messageType == EXECUTION_REPORT_MSG_TYPE || messageType == ORDER_CANCEL_REJECT_MSG_TYPE
                || messageType == MD_SNAPSHOT_MSG_TYPE || messageType == MD_INCREMENTAL_MSG_TYPE
                || messageType == MD_REQUEST_REJECT_MSG_TYPE || messageType == SECURITY_STATUS_MSG_TYPE;
    }

    private void onExecutionReport(final DirectBuffer buffer, final int offset,
                                   final int length, final Session session) {
        final ArtioMarketConnector connector = connectorByLong.apply(session.id());
        if (connector == null) {
            LOG.warn("Inbound ExecutionReport for unknown session.id={}; dropping", session.id());
            return;
        }
        try {
            asciiBuffer.wrap(buffer);
            // Artio decoders keep optional-field flags across decode calls
            // unless reset, so a stale OrigClOrdID / LastQty / Text would leak
            // from the previous report.
            erDecoder.reset();
            erDecoder.decode(asciiBuffer, offset, length);
            final ExecutionReportEvent event = toEvent(erDecoder, connector, prices, offTick);
            connector.onExecutionReport(event);
        } catch (final RuntimeException e) {
            onDecodeFailure.run();
            LOG.error("Failed to decode/dispatch ExecutionReport on session.id={}: {} raw=[{}]",
                    session.id(), e.toString(), rawMessage(buffer, offset, length), e);
        }
    }

    /** A SecurityStatus (35=f): the instrument's trading status, for the agent (T-0088). */
    private void onSecurityStatus(final DirectBuffer buffer, final int offset, final int length,
                                  final Session session) {
        final ArtioMarketConnector connector = connectorByLong.apply(session.id());
        if (connector == null) {
            // Expected, and not a warning: a market may send every instrument's status at logon, and on the
            // first connect a session reaches its connector only once both of the agent's have logged on. Unless
            // the deployment sends no status requests, the connector asks for each again when the agent
            // subscribes (F-003 R-22).
            LOG.debug("Inbound SecurityStatus for unknown session.id={}; dropping", session.id());
            return;
        }
        try {
            asciiBuffer.wrap(buffer);
            final SecurityStatusDecoder d = securityStatusDecoder;
            d.reset();
            d.decode(asciiBuffer, offset, length);
            final int symbolLength = d.symbolLength();
            if (symbolLength == 0) {
                throw new IllegalArgumentException("missing Symbol (55)");
            }
            connector.onSecurityStatus(new TradingStatusEvent(
                    connector.kernelHandle().currentTime(),
                    extractString(d.symbol(), symbolLength),
                    d.hasSecurityTradingStatus() ? d.securityTradingStatus() : 0,
                    d.hasTradingSessionSubID()
                            ? extractString(d.tradingSessionSubID(), d.tradingSessionSubIDLength()) : null),
                    session.id(),
                    // The request it names, if any, and whether it says it was not sent unasked.
                    d.hasSecurityStatusReqID()
                            ? extractString(d.securityStatusReqID(), d.securityStatusReqIDLength()) : null,
                    d.hasUnsolicitedIndicator() && !d.unsolicitedIndicator());
        } catch (final RuntimeException e) {
            onDecodeFailure.run();
            LOG.error("Failed to decode/dispatch SecurityStatus on session.id={}: {} raw=[{}]",
                    session.id(), e.toString(), rawMessage(buffer, offset, length), e);
        }
    }

    private void onOrderCancelReject(final DirectBuffer buffer, final int offset,
                                     final int length, final Session session) {
        final ArtioMarketConnector connector = connectorByLong.apply(session.id());
        if (connector == null) {
            LOG.warn("Inbound OrderCancelReject for unknown session.id={}; dropping", session.id());
            return;
        }
        try {
            asciiBuffer.wrap(buffer);
            final OrderCancelRejectDecoder d = cancelRejectDecoder;
            d.reset();
            d.decode(asciiBuffer, offset, length);
            final int origLength = d.origClOrdIDLength();
            connector.onOrderCancelReject(
                    new ClOrdId(extractString(d.clOrdID(), d.clOrdIDLength())),
                    origLength > 0 ? new ClOrdId(extractString(d.origClOrdID(), origLength)) : null,
                    OrderCancelRejectEvent.ResponseTo.fromWire(d.cxlRejResponseTo()),
                    d.hasCxlRejReason() ? d.cxlRejReason() : OrderCancelRejectEvent.NO_REASON,
                    d.hasText() ? extractString(d.text(), d.textLength()) : null);
        } catch (final RuntimeException e) {
            onDecodeFailure.run();
            LOG.error("Failed to decode/dispatch OrderCancelReject on session.id={}: {} raw=[{}]",
                    session.id(), e.toString(), rawMessage(buffer, offset, length), e);
        }
    }

    private void onMarketData(final DirectBuffer buffer, final int offset, final int length,
                              final Session session, final boolean snapshot) {
        final ArtioMarketConnector connector = connectorByLong.apply(session.id());
        if (connector == null) {
            LOG.warn("Inbound market data for unknown session.id={}; dropping", session.id());
            return;
        }
        try {
            final MarketDataEvent event = mdDecoder.decode(
                    buffer, offset, length, snapshot, connector.kernelHandle().currentTime());
            connector.onMarketData(event);
        } catch (final RuntimeException e) {
            // The book for this instrument may now lag the market until
            // the next 35=W replaces it.
            onDecodeFailure.run();
            LOG.warn("Dropping undecodable {} on session.id={}: {}",
                    snapshot ? "MarketDataSnapshotFullRefresh" : "MarketDataIncrementalRefresh",
                    session.id(), e.toString());
        }
    }

    private void onMarketDataRequestReject(final DirectBuffer buffer, final int offset,
                                           final int length, final Session session) {
        final ArtioMarketConnector connector = connectorByLong.apply(session.id());
        try {
            asciiBuffer.wrap(buffer);
            mdRejectDecoder.reset();
            mdRejectDecoder.decode(asciiBuffer, offset, length);
            final String mdReqId = extractString(mdRejectDecoder.mDReqID(), mdRejectDecoder.mDReqIDLength());
            final String text = mdRejectDecoder.hasText()
                    ? extractString(mdRejectDecoder.text(), mdRejectDecoder.textLength()) : null;
            LOG.warn("MarketDataRequest {} rejected on session.id={}: reason={} text={}",
                    mdReqId, session.id(),
                    mdRejectDecoder.hasMDReqRejReason()
                            ? String.valueOf(mdRejectDecoder.mDReqRejReason()) : "n/a",
                    text != null ? text : "n/a");
            if (connector != null) {
                connector.onMarketDataRequestReject(mdReqId, text);
            }
        } catch (final RuntimeException e) {
            onDecodeFailure.run();
            LOG.warn("Failed to decode MarketDataRequestReject on session.id={}: {}",
                    session.id(), e.toString());
        }
    }

    @Override
    public void onTimeout(final int libraryId, final Session session) {
        LOG.debug("Artio session timeout: libraryId={} session.id={}", libraryId, session.id());
    }

    @Override
    public void onSlowStatus(final int libraryId, final Session session,
                             final boolean hasBecomeSlow) {
        LOG.debug("Artio session slow-status: libraryId={} session.id={} slow={}",
                libraryId, session.id(), hasBecomeSlow);
    }

    @Override
    public Action onDisconnect(final int libraryId, final Session session,
                               final DisconnectReason reason) {
        LOG.info("Artio session disconnect: libraryId={} session.id={} reason={}",
                libraryId, session.id(), reason);
        final ArtioMarketConnector connector = connectorByLong.apply(session.id());
        if (connector != null) {
            // Signal disconnect to the connector. The aggregate state
            // recomputation runs against the SessionSender's
            // isLoggedOn() — by the time this callback fires, Artio's
            // Session.isActive() returns false, so the connector's
            // recomputeAggregateState() will observe the constituent
            // session as down.
            connector.onSessionStateChange(roleFor(session), false);
        }
        // Drop the bootstrap's route entry so the map does not grow
        // unbounded across reconnects.
        evictBySessionId.accept(session.id());
        return Action.CONTINUE;
    }

    @Override
    public void onSessionStart(final Session session) {
        LOG.info("Artio session start: id={}", session.id());
    }

    // ---- decoder → event mapping -----------------------------------------

    private static ExecutionReportEvent toEvent(final ExecutionReportDecoder d,
                                                final ArtioMarketConnector connector,
                                                final PriceGrid prices,
                                                final PriceGrid.OffTickListener offTick) {
        final KernelHandle kernel = connector.kernelHandle();

        final String clOrdIdStr = extractString(d.clOrdID(), d.clOrdIDLength());
        final ClOrdId clOrdId = new ClOrdId(clOrdIdStr);
        final @Nullable ClOrdId origClOrdId = d.hasOrigClOrdID()
                ? new ClOrdId(extractString(d.origClOrdID(), d.origClOrdIDLength()))
                : null;
        final String instrument = extractString(d.symbol(), d.symbolLength());
        final Side side = Side.fromWire(d.side());
        final ExecType execType = ExecType.fromWire(d.execType());
        // Each is a FIX decimal, digits and a scale: 100, 100.0, and 100.00 are one quantity. A
        // fractional one fails the whole report, which is then counted and logged, not delivered.
        final long leavesQty = FixDecimals.wholeNumber(d.leavesQty(), "LeavesQty (151)");
        final long cumQty = FixDecimals.wholeNumber(d.cumQty(), "CumQty (14)");
        final long lastQty = d.hasLastQty() ? FixDecimals.wholeNumber(d.lastQty(), "LastQty (32)") : 0L;
        final long lastPriceTicks = d.hasLastPx() ? lastPriceTicks(d.lastPx(), instrument, prices, offTick) : 0L;
        final @Nullable String text = d.hasText() ? extractString(d.text(), d.textLength()) : null;

        return new ExecutionReportEvent(
                kernel.currentTime(),
                clOrdId,
                origClOrdId,
                instrument,
                side,
                execType,
                leavesQty,
                cumQty,
                lastQty,
                lastPriceTicks,
                text);
    }

    /**
     * {@code LastPx} in ticks of the instrument's tick. A report for an
     * instrument the grid does not list, such as the answer to the check
     * of order entry, may carry a price of zero, and nothing else.
     */
    private static long lastPriceTicks(final DecimalFloat lastPx, final String instrument, final PriceGrid prices,
                                       final PriceGrid.OffTickListener offTick) {
        final PriceGrid.@Nullable Tick tick = prices.tick(instrument);
        if (tick != null) {
            return tick.ticks(lastPx, "LastPx (31)", offTick);
        }
        if (!lastPx.isNaNValue() && lastPx.value() == 0L) {
            return 0L;
        }
        throw new IllegalArgumentException("no tick is known for " + instrument + ", so LastPx (31) cannot be read");
    }

    /**
     * The message as it arrived, with SOH shown as {@code |}. Built only
     * on the failure path.
     */
    private static String rawMessage(final DirectBuffer buffer, final int offset, final int length) {
        final StringBuilder raw = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            final char c = (char) (buffer.getByte(offset + i) & BYTE_MASK);
            raw.append(c == SOH ? '|' : c);
        }
        return raw.toString();
    }

    private static String extractString(final char[] chars, final int length) {
        return new String(chars, 0, length);
    }

    private static SessionRole roleFor(final Session session) {
        // SenderCompID convention from F-003: <agentId>.OE | <agentId>.MD.
        // Default to ORDER_ENTRY in shared mode where the suffix is absent.
        final String compId = session.compositeKey().localCompId();
        if (compId.endsWith(SessionRole.MD_SUFFIX)) {
            return SessionRole.MARKET_DATA;
        }
        return SessionRole.ORDER_ENTRY;
    }
}
