/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.LongConsumer;
import java.util.function.LongFunction;

import org.agrona.DirectBuffer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.simulator.agent.api.BusinessRejectEvent;
import com.soliscode.simulator.agent.api.ClOrdId;
import com.soliscode.simulator.agent.api.ExecType;
import com.soliscode.simulator.agent.api.ExecutionReportEvent;
import com.soliscode.simulator.agent.api.KernelHandle;
import com.soliscode.simulator.agent.api.MarketDataEvent;
import com.soliscode.simulator.agent.api.OrderCancelRejectEvent;
import com.soliscode.simulator.agent.api.QuoteEvent;
import com.soliscode.simulator.agent.api.QuoteId;
import com.soliscode.simulator.agent.api.QuoteReqId;
import com.soliscode.simulator.agent.api.QuoteRequestEvent;
import com.soliscode.simulator.agent.api.QuoteRequestRejectEvent;
import com.soliscode.simulator.agent.api.QuoteResponseEvent;
import com.soliscode.simulator.agent.api.QuoteStatusEvent;
import com.soliscode.simulator.agent.api.QuoteStatusReqId;
import com.soliscode.simulator.agent.api.RfqEvent;
import com.soliscode.simulator.agent.api.Side;
import com.soliscode.simulator.agent.api.TradingStatusEvent;
import com.soliscode.simulator.connector.artiogen.OrdType;
import com.soliscode.simulator.connector.artiogen.decoder.BusinessMessageRejectDecoder;
import com.soliscode.simulator.connector.artiogen.decoder.ExecutionReportDecoder;
import com.soliscode.simulator.connector.artiogen.decoder.HeaderDecoder;
import com.soliscode.simulator.connector.artiogen.decoder.MarketDataIncrementalRefreshDecoder;
import com.soliscode.simulator.connector.artiogen.decoder.MarketDataRequestRejectDecoder;
import com.soliscode.simulator.connector.artiogen.decoder.MarketDataSnapshotFullRefreshDecoder;
import com.soliscode.simulator.connector.artiogen.decoder.OrderCancelRejectDecoder;
import com.soliscode.simulator.connector.artiogen.decoder.PartiesDecoder.PartyIDsGroupDecoder;
import com.soliscode.simulator.connector.artiogen.decoder.QuoteDecoder;
import com.soliscode.simulator.connector.artiogen.decoder.QuoteRequestDecoder;
import com.soliscode.simulator.connector.artiogen.decoder.QuoteRequestRejectDecoder;
import com.soliscode.simulator.connector.artiogen.decoder.QuoteResponseDecoder;
import com.soliscode.simulator.connector.artiogen.decoder.QuoteStatusReportDecoder;
import com.soliscode.simulator.connector.artiogen.decoder.SecurityStatusDecoder;
import com.soliscode.simulator.connector.artiogen.fix50sp2.decoder.LogonDecoder;

import io.aeron.logbuffer.ControlledFragmentHandler.Action;
import uk.co.real_logic.artio.dictionary.generation.CodecUtil;
import uk.co.real_logic.artio.fields.DecimalFloat;
import uk.co.real_logic.artio.fields.UtcTimestampDecoder;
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
    /** FIX {@code QuoteType} 1, Tradeable. */
    private static final int QUOTE_TYPE_TRADEABLE = 1;
    /** FIX {@code QuoteType} 3, Counter: a re-quote answering a counter, tradeable (T-0121). */
    private static final int QUOTE_TYPE_COUNTER = 3;
    /** FIX {@code PartyRole} 35, Liquidity Provider: the dealer of a quote (T-0122). */
    private static final int PARTY_ROLE_LIQUIDITY_PROVIDER = 35;
    /** FIX {@code OrdType} D, Previously Quoted: an RFQ report (T-0087). */
    private static final char PREVIOUSLY_QUOTED = OrdType.PREVIOUSLY_QUOTED.representation();
    private static final UtcTimestampDecoder TIMESTAMPS = new UtcTimestampDecoder(false);
    /** What Artio's decoders hold for an int field the message did not carry. */
    private static final int MISSING_INT = CodecUtil.MISSING_INT;

    private static final char SOH = '\u0001';
    private static final int BYTE_MASK = 0xFF;
    private static final long EXECUTION_REPORT_MSG_TYPE = ExecutionReportDecoder.MESSAGE_TYPE;
    private static final long ORDER_CANCEL_REJECT_MSG_TYPE = OrderCancelRejectDecoder.MESSAGE_TYPE;
    private static final long MD_SNAPSHOT_MSG_TYPE = MarketDataSnapshotFullRefreshDecoder.MESSAGE_TYPE;
    private static final long MD_INCREMENTAL_MSG_TYPE = MarketDataIncrementalRefreshDecoder.MESSAGE_TYPE;
    private static final long MD_REQUEST_REJECT_MSG_TYPE = MarketDataRequestRejectDecoder.MESSAGE_TYPE;
    private static final long SECURITY_STATUS_MSG_TYPE = SecurityStatusDecoder.MESSAGE_TYPE;
    private static final long LOGON_MSG_TYPE_50 = LogonDecoder.MESSAGE_TYPE;
    /** FIX 5.0 SP2's {@code ApplVerID} (1128): the one version a FIX 5.0 SP2 session reads (F-003 R-32). */
    private static final String FIX_50_SP2_APPL_VER_ID = "9";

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
    private final QuoteRequestDecoder quoteRequestDecoder = new QuoteRequestDecoder();
    private final QuoteDecoder quoteDecoder = new QuoteDecoder();
    private final QuoteStatusReportDecoder quoteStatusDecoder = new QuoteStatusReportDecoder();
    private final QuoteRequestRejectDecoder quoteRequestRejectDecoder = new QuoteRequestRejectDecoder();
    private final QuoteResponseDecoder quoteResponseDecoder = new QuoteResponseDecoder();
    private final BusinessMessageRejectDecoder businessRejectDecoder = new BusinessMessageRejectDecoder();
    private final InboundMarketDataDecoder mdDecoder;
    /** The protocol the session speaks (F-003 R-32): which decoders read it. */
    private final WireProtocol protocol;
    // A FIX 5.0 SP2 market-data session's decoders (F-003 R-32).
    private final com.soliscode.simulator.connector.artiogen.fix50sp2.decoder.HeaderDecoder
            headerDecoder50 =
            new com.soliscode.simulator.connector.artiogen.fix50sp2.decoder.HeaderDecoder();
    private final com.soliscode.simulator.connector.artiogen.fix50sp2.decoder.MarketDataRequestRejectDecoder
            mdRejectDecoder50 =
            new com.soliscode.simulator.connector.artiogen.fix50sp2.decoder.MarketDataRequestRejectDecoder();
    private final com.soliscode.simulator.connector.artiogen.fix50sp2.decoder.SecurityStatusDecoder
            securityStatusDecoder50 =
            new com.soliscode.simulator.connector.artiogen.fix50sp2.decoder.SecurityStatusDecoder();
    private final com.soliscode.simulator.connector.artiogen.fix50sp2.decoder.BusinessMessageRejectDecoder
            businessRejectDecoder50 =
            new com.soliscode.simulator.connector.artiogen.fix50sp2.decoder.BusinessMessageRejectDecoder();
    private final LogonDecoder logonDecoder50 = new LogonDecoder();
    /**
     * Whether the market's latest Logon on this FIX 5.0 SP2 session said
     * {@code DefaultApplVerID} 9 (F-003 R-32): until one has, nothing is
     * read. Poll-thread confined, as the handler is.
     */
    private boolean acceptedVersion;
    private final PriceGrid prices;
    private final VenueClock venueClock;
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
     * @param venueClockArg the market's clock against this machine's, by
     *        which an invitation's {@code ExpireTime} becomes the time left
     *        of its window (T-0129, F-003 R-31)
     * @param protocolArg the protocol the session speaks, whose decoders
     *        read it (F-003 R-32)
     */
    ArtioInboundSessionHandler(
            final LongFunction<@Nullable ArtioMarketConnector> connectorByLongArg,
            final LongConsumer evictBySessionIdArg,
            final Runnable onDecodeFailureArg,
            final InboundSequence sequenceArg,
            final Runnable onDuplicateArg,
            final PriceGrid pricesArg,
            final PriceGrid.OffTickListener offTickArg,
            final VenueClock venueClockArg,
            final WireProtocol protocolArg) {
        this.protocol = Objects.requireNonNull(protocolArg, "protocol");
        this.connectorByLong = connectorByLongArg;
        this.evictBySessionId = evictBySessionIdArg;
        this.onDecodeFailure = onDecodeFailureArg;
        this.sequence = sequenceArg;
        this.onDuplicate = onDuplicateArg;
        this.prices = pricesArg;
        this.offTick = offTickArg;
        this.venueClock = Objects.requireNonNull(venueClockArg, "venueClock");
        this.mdDecoder = new InboundMarketDataDecoder(pricesArg, offTickArg);
    }

    /** As the nine-argument form, for a FIX 4.4 session. */
    ArtioInboundSessionHandler(
            final LongFunction<@Nullable ArtioMarketConnector> connectorByLongArg,
            final LongConsumer evictBySessionIdArg,
            final Runnable onDecodeFailureArg,
            final InboundSequence sequenceArg,
            final Runnable onDuplicateArg,
            final PriceGrid pricesArg,
            final PriceGrid.OffTickListener offTickArg,
            final VenueClock venueClockArg) {
        this(connectorByLongArg, evictBySessionIdArg, onDecodeFailureArg, sequenceArg, onDuplicateArg, pricesArg,
                offTickArg, venueClockArg, WireProtocol.FIX_4_4);
    }

    /** As the eight-argument form, for a market on the machine's clock. */
    ArtioInboundSessionHandler(
            final LongFunction<@Nullable ArtioMarketConnector> connectorByLongArg,
            final LongConsumer evictBySessionIdArg,
            final Runnable onDecodeFailureArg,
            final InboundSequence sequenceArg,
            final Runnable onDuplicateArg,
            final PriceGrid pricesArg,
            final PriceGrid.OffTickListener offTickArg) {
        this(connectorByLongArg, evictBySessionIdArg, onDecodeFailureArg, sequenceArg, onDuplicateArg, pricesArg,
                offTickArg, VenueClock.MACHINE);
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
        if (protocol == WireProtocol.FIX_5_0_SP2 && messageType == LOGON_MSG_TYPE_50) {
            onFixtLogon(buffer, offset, length, session);
            return Action.CONTINUE;
        }
        if (!isApplicationMessage(messageType)) {
            // Session messages are Artio's, and their numbers interleave with a resend's.
            return Action.CONTINUE;
        }
        if (!messageInfo.isValid()) {
            // Artio refused it, or asked for it again because of a gap before it.
            return Action.CONTINUE;
        }
        if (protocol == WireProtocol.FIX_5_0_SP2) {
            onFix50Sp2Message(buffer, offset, length, session, messageType);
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
        dispatchFix44(messageType, possDup, buffer, offset, length, session);
        return Action.CONTINUE;
    }

    /**
     * A FIX 4.4 application message taken in, to its handler by type; resent market data is dropped
     * ({@code possDup}).
     */
    private void dispatchFix44(final long messageType, final boolean possDup, final DirectBuffer buffer,
                               final int offset, final int length, final Session session) {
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
        } else {
            // An RFQ message or a business reject (T-0087, R-23): isApplicationMessage admits nothing else.
            onRfqMessage(messageType, buffer, offset, length, session);
        }
    }

    /**
     * An application message on a FIX 5.0 SP2 market-data session (F-003
     * R-32), read by FIX 5.0 SP2's decoders into the events FIX 4.4's give,
     * by the same rules. Order-entry and RFQ messages, which such a
     * session is never sent and this family has no decoder for, are
     * counted as decode failures; {@link #isApplicationMessage} has already
     * passed over every other type.
     */
    private void onFix50Sp2Message(final DirectBuffer buffer, final int offset, final int length,
                                   final Session session, final long messageType) {
        if (!isFix50Sp2Message(messageType)) {
            onDecodeFailure.run();
            LOG.warn("Dropping a message a FIX 5.0 SP2 market-data session does not take on session.id={}: raw=[{}]",
                    session.id(), rawMessage(buffer, offset, length));
            return;
        }
        if (!acceptedVersion) {
            onDecodeFailure.run();
            LOG.warn("Dropping a message on FIX 5.0 SP2 session.id={}: the market's Logon did not say "
                    + "DefaultApplVerID (1137) 9", session.id());
            return;
        }
        asciiBuffer.wrap(buffer);
        headerDecoder50.reset();
        headerDecoder50.decode(asciiBuffer, offset, length);
        if (headerDecoder50.hasApplVerID()
                && !FIX_50_SP2_APPL_VER_ID.equals(extractString(headerDecoder50.applVerID(),
                        headerDecoder50.applVerIDLength()))) {
            onDecodeFailure.run();
            LOG.warn("Dropping a message on FIX 5.0 SP2 session.id={} in another version, ApplVerID (1128) {}: "
                    + "raw=[{}]", session.id(), headerDecoder50.applVerIDAsString(),
                    rawMessage(buffer, offset, length));
            return;
        }
        final boolean possDup = headerDecoder50.hasPossDupFlag() && headerDecoder50.possDupFlag();
        if (!sequence.take(headerDecoder50.msgSeqNum(), possDup)) {
            onDuplicate.run();
            return;
        }
        dispatchFix50Sp2(messageType, possDup, buffer, offset, length, session);
    }

    /** Whether a FIX 5.0 SP2 market-data session reads this type: market data and business rejects. */
    private static boolean isFix50Sp2Message(final long messageType) {
        return messageType == MD_SNAPSHOT_MSG_TYPE || messageType == MD_INCREMENTAL_MSG_TYPE
                || messageType == MD_REQUEST_REJECT_MSG_TYPE || messageType == SECURITY_STATUS_MSG_TYPE
                || messageType == BusinessMessageRejectDecoder.MESSAGE_TYPE;
    }

    /**
     * A FIX 5.0 SP2 message taken in, to its handler by type; resent market data is dropped ({@code possDup}).
     */
    private void dispatchFix50Sp2(final long messageType, final boolean possDup, final DirectBuffer buffer,
                                  final int offset, final int length, final Session session) {
        if (messageType == MD_SNAPSHOT_MSG_TYPE || messageType == MD_INCREMENTAL_MSG_TYPE) {
            if (!possDup) {
                onMarketData(buffer, offset, length, session, messageType == MD_SNAPSHOT_MSG_TYPE);
            }
        } else if (messageType == MD_REQUEST_REJECT_MSG_TYPE) {
            onMarketDataRequestReject(buffer, offset, length, session);
        } else if (messageType == SECURITY_STATUS_MSG_TYPE) {
            onSecurityStatus(buffer, offset, length, session);
        } else {
            onBusinessReject50(buffer, offset, length, session);
        }
    }

    /**
     * The market's Logon on a FIX 5.0 SP2 session: its {@code
     * DefaultApplVerID} (1137) says the version of every message of the
     * logon without an {@code ApplVerID} of its own (F-003 R-32).
     */
    private void onFixtLogon(final DirectBuffer buffer, final int offset, final int length, final Session session) {
        asciiBuffer.wrap(buffer);
        logonDecoder50.reset();
        logonDecoder50.decode(asciiBuffer, offset, length);
        final String version = logonDecoder50.defaultApplVerIDLength() > 0
                ? extractString(logonDecoder50.defaultApplVerID(), logonDecoder50.defaultApplVerIDLength()) : "";
        acceptedVersion = FIX_50_SP2_APPL_VER_ID.equals(version);
        if (!acceptedVersion) {
            LOG.error("The market's Logon on FIX 5.0 SP2 session.id={} says DefaultApplVerID (1137) '{}', not 9: "
                    + "nothing it sends on this logon is read", session.id(), version);
        }
    }

    /** A business reject on a FIX 5.0 SP2 session, as {@link #onRfqMessage} delivers FIX 4.4's. */
    private void onBusinessReject50(final DirectBuffer buffer, final int offset, final int length,
                                    final Session session) {
        final ArtioMarketConnector connector = connectorByLong.apply(session.id());
        if (connector == null) {
            LOG.warn("Inbound BusinessMessageReject for unknown session.id={}; dropping", session.id());
            return;
        }
        try {
            final var d = businessRejectDecoder50;
            d.reset();
            d.decode(asciiBuffer, offset, length);
            final String refMsgType = required(d.refMsgType(), d.refMsgTypeLength(), "RefMsgType (372)");
            final @Nullable String refId = d.hasBusinessRejectRefID() && d.businessRejectRefIDLength() > 0
                    ? extractString(d.businessRejectRefID(), d.businessRejectRefIDLength()) : null;
            final @Nullable String text = d.hasText() ? extractString(d.text(), d.textLength()) : null;
            if (d.businessRejectReason() == MISSING_INT) {
                throw new IllegalArgumentException("BusinessRejectReason (380) missing");
            }
            connector.onBusinessReject(new BusinessRejectEvent(connector.kernelHandle().currentTime(), refMsgType,
                    refId, d.businessRejectReason(), text));
        } catch (final RuntimeException e) {
            onDecodeFailure.run();
            LOG.error("Failed to decode/dispatch BusinessMessageReject on session.id={}: {} raw=[{}]",
                    session.id(), e.toString(), rawMessage(buffer, offset, length), e);
        }
    }

    private static boolean isApplicationMessage(final long messageType) {
        return messageType == EXECUTION_REPORT_MSG_TYPE || messageType == ORDER_CANCEL_REJECT_MSG_TYPE
                || messageType == MD_SNAPSHOT_MSG_TYPE || messageType == MD_INCREMENTAL_MSG_TYPE
                || messageType == MD_REQUEST_REJECT_MSG_TYPE || messageType == SECURITY_STATUS_MSG_TYPE
                || isRfqMessage(messageType);
    }

    private static boolean isRfqMessage(final long messageType) {
        return messageType == QuoteRequestDecoder.MESSAGE_TYPE || messageType == QuoteDecoder.MESSAGE_TYPE
                || messageType == QuoteStatusReportDecoder.MESSAGE_TYPE
                || messageType == QuoteRequestRejectDecoder.MESSAGE_TYPE
                || messageType == QuoteResponseDecoder.MESSAGE_TYPE
                || messageType == BusinessMessageRejectDecoder.MESSAGE_TYPE;
    }

    /**
     * An RFQ message (35=R, S, AI, AG, AJ) or a business reject (35=j),
     * for the agent (T-0087, F-003 R-23). Each decoder is reset first, as
     * Artio's keep their optional fields' flags across decodes. A message
     * without what the agent needs to place it throws, and is counted and
     * logged as the other inbound messages are.
     */
    private void onRfqMessage(final long messageType, final DirectBuffer buffer, final int offset, final int length,
                              final Session session) {
        final ArtioMarketConnector connector = connectorByLong.apply(session.id());
        if (connector == null) {
            LOG.warn("Inbound RFQ message for unknown session.id={}; dropping", session.id());
            return;
        }
        try {
            asciiBuffer.wrap(buffer);
            final long now = connector.kernelHandle().currentTime();
            if (messageType == BusinessMessageRejectDecoder.MESSAGE_TYPE) {
                businessRejectDecoder.reset();
                businessRejectDecoder.decode(asciiBuffer, offset, length);
                connector.onBusinessReject(toBusinessReject(businessRejectDecoder, now));
                return;
            }
            final RfqEvent event;
            if (messageType == QuoteRequestDecoder.MESSAGE_TYPE) {
                quoteRequestDecoder.reset();
                quoteRequestDecoder.decode(asciiBuffer, offset, length);
                // One event a line, in order, and none if any line is malformed (T-0119, F-003 R-26).
                final Instant venueNow = venueClock.at(Instant.now());
                for (final QuoteRequestEvent line : toQuoteRequests(quoteRequestDecoder, now, venueNow)) {
                    connector.onRfq(line);
                }
                return;
            } else if (messageType == QuoteDecoder.MESSAGE_TYPE) {
                quoteDecoder.reset();
                quoteDecoder.decode(asciiBuffer, offset, length);
                event = toQuote(quoteDecoder, now);
            } else if (messageType == QuoteStatusReportDecoder.MESSAGE_TYPE) {
                quoteStatusDecoder.reset();
                quoteStatusDecoder.decode(asciiBuffer, offset, length);
                event = toQuoteStatus(quoteStatusDecoder, now);
            } else if (messageType == QuoteRequestRejectDecoder.MESSAGE_TYPE) {
                quoteRequestRejectDecoder.reset();
                quoteRequestRejectDecoder.decode(asciiBuffer, offset, length);
                event = toQuoteRequestReject(quoteRequestRejectDecoder, now);
            } else {
                quoteResponseDecoder.reset();
                quoteResponseDecoder.decode(asciiBuffer, offset, length);
                event = toQuoteResponse(quoteResponseDecoder, now);
            }
            connector.onRfq(event);
        } catch (final RuntimeException e) {
            onDecodeFailure.run();
            LOG.error("Failed to decode/dispatch RFQ message on session.id={}: {} raw=[{}]",
                    session.id(), e.toString(), rawMessage(buffer, offset, length), e);
        }
    }

    /**
     * An invitation, one event for each {@code NoRelatedSym} entry, in
     * order (T-0119, F-003 R-26). A line's {@code list} is the {@code
     * QuoteReqID} where the message has two entries or more. {@code
     * RFQReqID} (644) is not read: FIX 4.4's id of an {@code RFQRequest}
     * subscription, not of a list. A malformed entry throws before any is
     * returned. An entry's {@code ExpireTime} is also given as the time left
     * of it at {@code venueNow}, the market's clock as the message is read
     * (T-0129, F-003 R-31).
     */
    static List<QuoteRequestEvent> toQuoteRequests(final QuoteRequestDecoder d, final long now,
                                                   final Instant venueNow) {
        final QuoteReqId request = new QuoteReqId(required(d.quoteReqID(), d.quoteReqIDLength(), "QuoteReqID (131)"));
        QuoteRequestDecoder.@Nullable RelatedSymGroupDecoder entry = d.relatedSymGroup();
        // A list is a message of several entries (146 above 1). The group is walked by its count: Artio reuses its
        // group decoders, so next() after the last entry of this message may return one left from an earlier one,
        // and the first entry is there, reset, whether or not this message has the group.
        final int count = d.hasNoRelatedSymGroupCounter() ? d.noRelatedSymGroupCounter() : 0;
        if (entry == null || count < 1) {
            throw new IllegalArgumentException("no NoRelatedSym (146) entry");
        }
        final @Nullable String list = count > 1 ? request.value() : null;
        final List<QuoteRequestEvent> lines = new ArrayList<>(Math.max(1, count));
        for (int k = 0; k < count; k++) {
            if (entry == null) {
                throw new IllegalArgumentException("fewer entries than NoRelatedSym (146) declares: " + k + " of "
                        + count);
            }
            final String instrument = required(entry.symbol(), entry.symbolLength(), "Symbol (55)");
            final @Nullable Side side = entry.hasSide() ? Side.fromWire(entry.side()) : null;
            final long quantity = entry.hasOrderQty()
                    ? FixDecimals.wholeNumber(entry.orderQty(), "OrderQty (38)") : 0L;
            final boolean tradeable = !entry.hasQuoteType() || entry.quoteType() == QUOTE_TYPE_TRADEABLE;
            final @Nullable Instant expireTime = entry.hasExpireTime()
                    ? timestamp(entry.expireTime(), entry.expireTimeLength()) : null;
            final long window = expireTime == null ? RfqEvent.NO_WINDOW
                    : Math.max(0L, Duration.between(venueNow, expireTime).toNanos());
            lines.add(new QuoteRequestEvent(now, request, instrument, side, quantity, tradeable, expireTime, list,
                    window));
            entry = entry.next();
        }
        return lines;
    }

    private QuoteEvent toQuote(final QuoteDecoder d, final long now) {
        final QuoteId quote = new QuoteId(required(d.quoteID(), d.quoteIDLength(), "QuoteID (117)"));
        if (!d.hasQuoteReqID()) {
            throw new IllegalArgumentException("QuoteReqID (131) missing: nothing else names the request");
        }
        final QuoteReqId request = new QuoteReqId(required(d.quoteReqID(), d.quoteReqIDLength(), "QuoteReqID (131)"));
        final String instrument = required(d.symbol(), d.symbolLength(), "Symbol (55)");
        if (!d.hasBidPx() && !d.hasOfferPx()) {
            throw new IllegalArgumentException("neither BidPx (132) nor OfferPx (133)");
        }
        final long bid = d.hasBidPx() ? priceTicks(d.bidPx(), instrument, "BidPx (132)") : RfqEvent.NO_PRICE;
        final long offer = d.hasOfferPx() ? priceTicks(d.offerPx(), instrument, "OfferPx (133)") : RfqEvent.NO_PRICE;
        final long bidSize = d.hasBidSize() ? FixDecimals.wholeNumber(d.bidSize(), "BidSize (134)") : 0L;
        final long offerSize = d.hasOfferSize() ? FixDecimals.wholeNumber(d.offerSize(), "OfferSize (135)") : 0L;
        final boolean tradeable = !d.hasQuoteType() || isTradeable(d.quoteType());
        final @Nullable Instant validUntil = validUntilOf(d);
        final @Nullable String counter = counterOf(d);
        return new QuoteEvent(now, request, quote, instrument, bid, bidSize, offer, offerSize, tradeable, validUntil,
                dealerOf(d), counter);
    }

    /** A quote's {@code ValidUntilTime} (62), or null if it has none or it cannot be read. */
    private static @Nullable Instant validUntilOf(final QuoteDecoder d) {
        return d.hasValidUntilTime() ? timestamp(d.validUntilTime(), d.validUntilTimeLength()) : null;
    }

    /** A re-quote names the requester's counter it answers (T-0121, F-003 R-29): its {@code QuoteRespID}, or null. */
    private static @Nullable String counterOf(final QuoteDecoder d) {
        return d.hasQuoteRespID() && d.quoteRespIDLength() > 0
                ? extractString(d.quoteRespID(), d.quoteRespIDLength()) : null;
    }

    /**
     * The dealer the market names on a quote (T-0122, F-003 R-27): the
     * {@code PartyID} of the first {@code Parties} entry with {@code
     * PartyRole} 35, or null. The group is walked by its count: Artio
     * reuses the group's decoders, so {@code next()} past the last entry
     * may read an earlier message's.
     */
    private static @Nullable String dealerOf(final QuoteDecoder d) {
        if (!d.hasNoPartyIDsGroupCounter()) {
            return null;
        }
        PartyIDsGroupDecoder party = d.partyIDsGroup();
        for (int k = 0; k < d.noPartyIDsGroupCounter() && party != null; k++) {
            if (party.hasPartyRole() && party.partyRole() == PARTY_ROLE_LIQUIDITY_PROVIDER && party.hasPartyID()
                    && party.partyIDLength() > 0) {
                return extractString(party.partyID(), party.partyIDLength());
            }
            party = party.next();
        }
        return null;
    }

    private QuoteStatusEvent toQuoteStatus(final QuoteStatusReportDecoder d, final long now) {
        if (!d.hasQuoteStatus()) {
            throw new IllegalArgumentException("QuoteStatus (297) missing");
        }
        // 117 is required by FIX 4.4; the market project's venue leaves it off for a whole request, read leniently.
        final @Nullable QuoteId quote = d.quoteIDLength() > 0 ? new QuoteId(extractString(d.quoteID(),
                d.quoteIDLength())) : null;
        final @Nullable QuoteReqId request = quoteReqIdOf(d);
        final @Nullable String instrument = d.symbolLength() > 0 ? extractString(d.symbol(), d.symbolLength()) : null;
        final @Nullable String text = d.hasText() ? extractString(d.text(), d.textLength()) : null;
        final int code = d.quoteStatus();
        // T-0131 (F-003 R-24): an answer to the agent's QuoteStatusRequest carries 649, and may show a quote,
        // with its prices, type and life, as a 35=S would. Prices need the instrument to be put on its tick.
        final @Nullable QuoteStatusReqId statusRequest = statusRequestOf(d);
        // They are read leniently (R-24, "Malformed"): one that cannot be read is taken as absent and logged, and
        // the report is still delivered, so a venue that adds them to a report the agent relies on is still heard.
        final long bid = lenientBid(d, instrument);
        final long offer = lenientOffer(d, instrument);
        final long bidSize = d.hasBidSize() ? lenientSize(d.bidSize(), "BidSize (134)") : 0L;
        final long offerSize = d.hasOfferSize() ? lenientSize(d.offerSize(), "OfferSize (135)") : 0L;
        final boolean tradeable = !d.hasQuoteType() || isTradeable(d.quoteType());
        final @Nullable Instant validUntil = lenientValidUntil(d);
        // The counter a report is about (T-0121, F-003 R-29).
        final @Nullable String responseId = responseIdOf(d);
        return new QuoteStatusEvent(now, request, quote, instrument, QuoteStatusEvent.Status.fromWire(code), code,
                text, statusRequest, bid, bidSize, offer, offerSize, tradeable, validUntil, responseId);
    }

    /** A status report's {@code QuoteReqID} (131), or null if it has none. */
    private static @Nullable QuoteReqId quoteReqIdOf(final QuoteStatusReportDecoder d) {
        return d.hasQuoteReqID() && d.quoteReqIDLength() > 0
                ? new QuoteReqId(extractString(d.quoteReqID(), d.quoteReqIDLength())) : null;
    }

    /** A status report's {@code QuoteStatusReqID} (649), or null if it answers no request of the agent's. */
    private static @Nullable QuoteStatusReqId statusRequestOf(final QuoteStatusReportDecoder d) {
        return d.hasQuoteStatusReqID() && d.quoteStatusReqIDLength() > 0
                ? new QuoteStatusReqId(extractString(d.quoteStatusReqID(), d.quoteStatusReqIDLength())) : null;
    }

    /** A status report's {@code BidPx} (132), read leniently; none without an instrument to put it on its tick. */
    private long lenientBid(final QuoteStatusReportDecoder d, final @Nullable String instrument) {
        return instrument != null && d.hasBidPx()
                ? lenientPrice(d.bidPx(), instrument, "BidPx (132)") : RfqEvent.NO_PRICE;
    }

    /** A status report's {@code OfferPx} (133), read leniently; none without an instrument to put it on its tick. */
    private long lenientOffer(final QuoteStatusReportDecoder d, final @Nullable String instrument) {
        return instrument != null && d.hasOfferPx()
                ? lenientPrice(d.offerPx(), instrument, "OfferPx (133)") : RfqEvent.NO_PRICE;
    }

    /** A status report's {@code ValidUntilTime} (62); one that cannot be read is taken as absent, and logged. */
    private static @Nullable Instant lenientValidUntil(final QuoteStatusReportDecoder d) {
        @Nullable Instant validUntil = null;
        if (d.hasValidUntilTime()) {
            validUntil = timestamp(d.validUntilTime(), d.validUntilTimeLength());
            if (validUntil == null) {
                LOG.warn("QuoteStatusReport: ValidUntilTime (62) cannot be read; taken as absent");
            }
        }
        return validUntil;
    }

    /** The {@code QuoteRespID} of the counter a status report is about, or null. */
    private static @Nullable String responseIdOf(final QuoteStatusReportDecoder d) {
        return d.hasQuoteRespID() && d.quoteRespIDLength() > 0
                ? extractString(d.quoteRespID(), d.quoteRespIDLength()) : null;
    }

    private static QuoteRequestRejectEvent toQuoteRequestReject(final QuoteRequestRejectDecoder d, final long now) {
        final QuoteReqId request = new QuoteReqId(required(d.quoteReqID(), d.quoteReqIDLength(), "QuoteReqID (131)"));
        // Every line it names, in order (T-0119): a list's refusal may name several, or all.
        QuoteRequestRejectDecoder.@Nullable RelatedSymGroupDecoder entry =
                d.hasNoRelatedSymGroupCounter() ? d.relatedSymGroup() : null;
        final List<String> instruments = new ArrayList<>(1);
        // By its count, as Artio reuses its group decoders (toQuoteRequests).
        final int count = entry == null ? 0 : d.noRelatedSymGroupCounter();
        for (int k = 0; k < count && entry != null; k++) {
            if (entry.symbolLength() > 0) {
                instruments.add(extractString(entry.symbol(), entry.symbolLength()));
            }
            entry = entry.next();
        }
        final @Nullable String text = d.hasText() ? extractString(d.text(), d.textLength()) : null;
        final int reason = d.quoteRequestRejectReason() == MISSING_INT ? 0 : d.quoteRequestRejectReason();
        return new QuoteRequestRejectEvent(now, request, instruments, reason, text);
    }

    private QuoteResponseEvent toQuoteResponse(final QuoteResponseDecoder d, final long now) {
        // 131, which the market project's venue also writes here, is not FIX 4.4's QuoteResponse field (R-23).
        final @Nullable QuoteId quote = d.hasQuoteID() && d.quoteIDLength() > 0
                ? new QuoteId(extractString(d.quoteID(), d.quoteIDLength())) : null;
        final @Nullable String instrument = d.symbolLength() > 0 ? extractString(d.symbol(), d.symbolLength()) : null;
        final long price = priceOf(d, instrument);
        final @Nullable String text = d.hasText() ? extractString(d.text(), d.textLength()) : null;
        final int code = d.quoteRespType();
        if (code == MISSING_INT) {
            throw new IllegalArgumentException("QuoteRespType (694) missing");
        }
        // A counter's side, size and id (T-0121, F-003 R-29), read leniently: each is optional in FIX 4.4.
        final @Nullable Side side = lenientSide(d);
        long quantity = 0L;
        if (d.hasOrderQty()) {
            quantity = lenientSize(d.orderQty(), "OrderQty (38)");
        }
        final @Nullable String responseId = d.quoteRespIDLength() > 0
                ? extractString(d.quoteRespID(), d.quoteRespIDLength()) : null;
        return new QuoteResponseEvent(now, quote, instrument, QuoteResponseEvent.ResponseType.fromWire(code), code,
                price, text, side, quantity, responseId);
    }

    /** A response's {@code Price} (44) on its instrument's tick; none without an instrument whose tick is known. */
    private long priceOf(final QuoteResponseDecoder d, final @Nullable String instrument) {
        return d.hasPrice() && instrument != null && prices.tick(instrument) != null
                ? priceTicks(d.price(), instrument, "Price (44)") : RfqEvent.NO_PRICE;
    }

    /** A counter's {@code Side} (54), or null if it has none or one that is not buy or sell, which is logged. */
    private static @Nullable Side lenientSide(final QuoteResponseDecoder d) {
        @Nullable Side side = null;
        if (d.hasSide()) {
            if (d.side() == Side.BUY.wireValue()) {
                side = Side.BUY;
            } else if (d.side() == Side.SELL.wireValue()) {
                side = Side.SELL;
            } else {
                LOG.warn("QuoteResponse: Side (54) {} is not buy or sell; taken as absent", d.side());
            }
        }
        return side;
    }

    /** {@code QuoteType} 1, Tradeable, or 3, Counter, which FIX 4.4 has as a tradeable counter quote (T-0121). */
    private static boolean isTradeable(final int quoteType) {
        return quoteType == QUOTE_TYPE_TRADEABLE || quoteType == QUOTE_TYPE_COUNTER;
    }

    private static BusinessRejectEvent toBusinessReject(final BusinessMessageRejectDecoder d, final long now) {
        final String refMsgType = required(d.refMsgType(), d.refMsgTypeLength(), "RefMsgType (372)");
        final @Nullable String refId = d.hasBusinessRejectRefID() && d.businessRejectRefIDLength() > 0
                ? extractString(d.businessRejectRefID(), d.businessRejectRefIDLength()) : null;
        final @Nullable String text = d.hasText() ? extractString(d.text(), d.textLength()) : null;
        if (d.businessRejectReason() == MISSING_INT) {
            throw new IllegalArgumentException("BusinessRejectReason (380) missing");
        }
        return new BusinessRejectEvent(now, refMsgType, refId, d.businessRejectReason(), text);
    }

    /** A price on the instrument's tick (R-21); an instrument without one cannot be read. */
    private long priceTicks(final DecimalFloat price, final String instrument, final String field) {
        final PriceGrid.@Nullable Tick tick = prices.tick(instrument);
        if (tick == null) {
            throw new IllegalArgumentException("no tick is known for " + instrument + ", so " + field
                    + " cannot be read");
        }
        return tick.ticks(price, field, offTick);
    }

    /** A price on a QuoteStatusReport (T-0131): one that cannot be read is absent, and logged. */
    private long lenientPrice(final DecimalFloat price, final String instrument, final String field) {
        try {
            return priceTicks(price, instrument, field);
        } catch (final RuntimeException e) {
            LOG.warn("QuoteStatusReport: {} cannot be read ({}); taken as absent", field, e.getMessage());
            return RfqEvent.NO_PRICE;
        }
    }

    /**
     * A size on a QuoteStatusReport (T-0131) or a QuoteResponse (T-0121):
     * one that cannot be read is absent (0), and logged.
     */
    private static long lenientSize(final DecimalFloat size, final String field) {
        try {
            return FixDecimals.wholeNumber(size, field);
        } catch (final RuntimeException e) {
            LOG.warn("QuoteStatusReport: {} cannot be read ({}); taken as absent", field, e.getMessage());
            return 0L;
        }
    }

    private static String required(final char[] chars, final int length, final String field) {
        if (length <= 0) {
            throw new IllegalArgumentException(field + " missing");
        }
        return extractString(chars, length);
    }

    /** A UTCTimestamp, on the market's clock; one that cannot be read is passed on as none, as it is information. */
    private static @Nullable Instant timestamp(final byte[] value, final int length) {
        try {
            final long nanos = TIMESTAMPS.decodeNanos(value, length);
            return Instant.ofEpochSecond(0L, nanos);
        } catch (final RuntimeException e) {
            LOG.debug("Unreadable timestamp on an RFQ message: {}", e.toString());
            return null;
        }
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
            if (protocol == WireProtocol.FIX_5_0_SP2) {
                // The same fields in FIX 5.0 SP2 (F-003 R-32).
                final var d = securityStatusDecoder50;
                d.reset();
                d.decode(asciiBuffer, offset, length);
                // Symbol is optional in FIX 5.0 SP2's codecs, whose accessor throws when it is absent.
                onSecurityStatus(connector, session, d.hasSymbol() ? d.symbol() : new char[0],
                        d.hasSymbol() ? d.symbolLength() : 0,
                        d.hasSecurityTradingStatus() ? d.securityTradingStatus() : 0,
                        d.hasTradingSessionSubID()
                                ? extractString(d.tradingSessionSubID(), d.tradingSessionSubIDLength()) : null,
                        d.hasSecurityStatusReqID()
                                ? extractString(d.securityStatusReqID(), d.securityStatusReqIDLength()) : null,
                        d.hasUnsolicitedIndicator() && !d.unsolicitedIndicator());
            } else {
                final SecurityStatusDecoder d = securityStatusDecoder;
                d.reset();
                d.decode(asciiBuffer, offset, length);
                onSecurityStatus(connector, session, d.symbol(), d.symbolLength(),
                        d.hasSecurityTradingStatus() ? d.securityTradingStatus() : 0,
                        d.hasTradingSessionSubID()
                                ? extractString(d.tradingSessionSubID(), d.tradingSessionSubIDLength()) : null,
                        d.hasSecurityStatusReqID()
                                ? extractString(d.securityStatusReqID(), d.securityStatusReqIDLength()) : null,
                        d.hasUnsolicitedIndicator() && !d.unsolicitedIndicator());
            }
        } catch (final RuntimeException e) {
            onDecodeFailure.run();
            LOG.error("Failed to decode/dispatch SecurityStatus on session.id={}: {} raw=[{}]",
                    session.id(), e.toString(), rawMessage(buffer, offset, length), e);
        }
    }

    /** A status read, whichever protocol it came by, to the connector. */
    private static void onSecurityStatus(final ArtioMarketConnector connector, final Session session,
                                         final char[] symbol, final int symbolLength, final int tradingStatus,
                                         final @Nullable String tradingSessionSubId,
                                         final @Nullable String requestId, final boolean solicited) {
        if (symbolLength == 0) {
            throw new IllegalArgumentException("missing Symbol (55)");
        }
        connector.onSecurityStatus(new TradingStatusEvent(
                connector.kernelHandle().currentTime(),
                extractString(symbol, symbolLength),
                tradingStatus,
                tradingSessionSubId),
                session.id(),
                // The request it names, if any, and whether it says it was not sent unasked.
                requestId,
                solicited);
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
                    buffer, offset, length, snapshot, connector.kernelHandle().currentTime(), protocol);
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
            final String mdReqId;
            final @Nullable String text;
            final String reason;
            if (protocol == WireProtocol.FIX_5_0_SP2) {
                // The same fields in FIX 5.0 SP2 (F-003 R-32).
                final var d = mdRejectDecoder50;
                d.reset();
                d.decode(asciiBuffer, offset, length);
                mdReqId = extractString(d.mDReqID(), d.mDReqIDLength());
                text = d.hasText() ? extractString(d.text(), d.textLength()) : null;
                reason = d.hasMDReqRejReason() ? String.valueOf(d.mDReqRejReason()) : "n/a";
            } else {
                mdRejectDecoder.reset();
                mdRejectDecoder.decode(asciiBuffer, offset, length);
                mdReqId = extractString(mdRejectDecoder.mDReqID(), mdRejectDecoder.mDReqIDLength());
                text = mdRejectDecoder.hasText()
                        ? extractString(mdRejectDecoder.text(), mdRejectDecoder.textLength()) : null;
                reason = mdRejectDecoder.hasMDReqRejReason()
                        ? String.valueOf(mdRejectDecoder.mDReqRejReason()) : "n/a";
            }
            LOG.warn("MarketDataRequest {} rejected on session.id={}: reason={} text={}",
                    mdReqId, session.id(), reason, text != null ? text : "n/a");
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
        final boolean previouslyQuoted = d.hasOrdType() && d.ordType() == PREVIOUSLY_QUOTED;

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
                text,
                previouslyQuoted);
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
