/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.locks.Lock;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.simulator.agent.api.OrderType;
import com.soliscode.simulator.agent.api.RfqEvent;
import com.soliscode.simulator.agent.api.RfqRequest;
import com.soliscode.simulator.agent.api.Side;
import com.soliscode.simulator.connector.artiogen.PartyIDSource;
import com.soliscode.simulator.connector.artiogen.builder.MarketDataRequestEncoder;
import com.soliscode.simulator.connector.artiogen.builder.NewOrderSingleEncoder;
import com.soliscode.simulator.connector.artiogen.builder.OrderCancelReplaceRequestEncoder;
import com.soliscode.simulator.connector.artiogen.builder.OrderCancelRequestEncoder;
import com.soliscode.simulator.connector.artiogen.builder.PartiesEncoder.PartyIDsGroupEncoder;
import com.soliscode.simulator.connector.artiogen.builder.QuoteCancelEncoder;
import com.soliscode.simulator.connector.artiogen.builder.QuoteEncoder;
import com.soliscode.simulator.connector.artiogen.builder.QuoteRequestEncoder;
import com.soliscode.simulator.connector.artiogen.builder.QuoteRequestRejectEncoder;
import com.soliscode.simulator.connector.artiogen.builder.QuoteResponseEncoder;
import com.soliscode.simulator.connector.artiogen.builder.QuoteStatusRequestEncoder;
import com.soliscode.simulator.connector.artiogen.builder.SecurityStatusRequestEncoder;

import uk.co.real_logic.artio.builder.Encoder;
import uk.co.real_logic.artio.session.Session;

/**
 * Production {@link SessionSender} that wraps an Artio {@link Session}
 * and translates {@link FixOutboundMessage} values into the Artio
 * generated FIX 4.4 encoders.
 *
 * <p>Per F-003. The encoders are pre-allocated mutable flyweights;
 * each {@code send} call resets and re-populates the relevant encoder
 * before calling {@link Session#trySend(Encoder)}.
 *
 * <p>Threading: an Artio {@code Session} is not thread-safe, and every
 * session of a {@code FixLibrary} publishes through the one outbound
 * publication that library owns — as do the heartbeats and other
 * session traffic Artio sends from inside {@code FixLibrary.poll}. So
 * every call this class makes on the session is made holding the
 * library lock supplied at construction, the same lock {@link
 * ArtioConnectorBootstrap} holds around each poll. Without it, a send
 * from an agent's drain thread interleaves with the poll thread, or
 * with another agent's send, and corrupts the publication's shared
 * encoder (T-0025). The lock also covers this sender's own encoders.
 *
 * <p>Prices: an order's limit price, a whole number of ticks, is sent
 * as venues take it, a decimal in the instrument's price unit, from the
 * {@link PriceGrid} supplied at construction (T-0086). An order for an
 * instrument the grid does not list is refused with a {@link
 * PriceGrid.UnpricedException}, and nothing is sent.
 *
 * <p>Note on {@code transactTime}: FIX 4.4 expects the UTC timestamp
 * formatted as {@code YYYYMMDD-HH:MM:SS.sss}. It is the JVM's wall clock
 * at encode time read on the market's clock ({@link VenueClock}), so that
 * a market whose clock is set to another time of day (T-0080), or runs
 * faster than the machine's (T-0081), sees orders stamped in its own
 * time; for a market on the machine's time the two are the same.
 */
public final class ArtioSessionSender implements SessionSender {

    /** FIX UTCTimestamp format, milliseconds precision. */
    private static final DateTimeFormatter FIX_UTC =
            DateTimeFormatter.ofPattern("yyyyMMdd-HH:mm:ss.SSS").withZone(ZoneOffset.UTC);

    private static final Logger LOG = LoggerFactory.getLogger(ArtioSessionSender.class);
    /** FIX {@code QuoteType} 1, Tradeable. */
    private static final int QUOTE_TYPE_TRADEABLE = 1;
    /** FIX {@code QuoteType} 3, Counter: a re-quote answering a counter (T-0121). */
    private static final int QUOTE_TYPE_COUNTER = 3;
    /** FIX {@code QuoteCancelType} 1, Cancel for Symbol: the quote named. */
    private static final int QUOTE_CANCEL_FOR_SYMBOL = 1;
    /** FIX {@code QuoteRequestRejectReason} 10, Pass. */
    private static final int QUOTE_REQUEST_REJECT_PASS = 10;
    /** FIX {@code PartyRole} 35, Liquidity Provider: a dealer asked to quote (T-0122). */
    private static final int PARTY_ROLE_LIQUIDITY_PROVIDER = 35;
    /** FIX {@code SubscriptionRequestType} 0, Snapshot. */
    private static final char SNAPSHOT_REQUEST = '0';
    private static final PriceGrid.Tick CHECK_TICK =
            PriceGrid.Tick.of(ArtioMarketConnector.CHECK_SYMBOL, BigDecimal.ONE);

    /** Replaced by {@link #rebind} when the session is re-established after a drop. */
    private volatile Session session;
    private final String compId;
    private final Lock libraryLock;
    private final LibraryLockTimes lockTimes;
    private final VenueClock venueClock;
    private final PriceGrid prices;
    private final WireProtocol protocol;

    // Pre-allocated encoders. Reused across calls; reset before each populate.
    private final NewOrderSingleEncoder newOrderEncoder = new NewOrderSingleEncoder();
    private final OrderCancelRequestEncoder cancelEncoder = new OrderCancelRequestEncoder();
    private final OrderCancelReplaceRequestEncoder replaceEncoder = new OrderCancelReplaceRequestEncoder();
    private final MarketDataRequestEncoder mdRequestEncoder = new MarketDataRequestEncoder();
    private final SecurityStatusRequestEncoder statusRequestEncoder = new SecurityStatusRequestEncoder();
    private final QuoteRequestEncoder quoteRequestEncoder = new QuoteRequestEncoder();
    private final QuoteResponseEncoder quoteResponseEncoder = new QuoteResponseEncoder();
    private final QuoteEncoder quoteEncoder = new QuoteEncoder();
    private final QuoteCancelEncoder quoteCancelEncoder = new QuoteCancelEncoder();
    private final QuoteRequestRejectEncoder quoteRequestRejectEncoder = new QuoteRequestRejectEncoder();
    private final QuoteStatusRequestEncoder quoteStatusRequestEncoder = new QuoteStatusRequestEncoder();
    // A FIX 5.0 SP2 market-data session's (F-003 R-32): their header writes FIXT.1.1, which Artio takes from it.
    private final com.soliscode.simulator.connector.artiogen.fix50sp2.builder.MarketDataRequestEncoder
            mdRequestEncoder50 =
            new com.soliscode.simulator.connector.artiogen.fix50sp2.builder.MarketDataRequestEncoder();
    private final com.soliscode.simulator.connector.artiogen.fix50sp2.builder.SecurityStatusRequestEncoder
            statusRequestEncoder50 =
            new com.soliscode.simulator.connector.artiogen.fix50sp2.builder.SecurityStatusRequestEncoder();

    /**
     * A sender on one Artio session, holding the library's lock for each use of it.
     *
     * @param sessionArg     the Artio session to send on
     * @param compIdArg      the session's {@code SenderCompID}
     * @param libraryLockArg the lock serialising all use of the
     *                       session's {@code FixLibrary}, including its
     *                       poll; must be reentrant, because the poll
     *                       invokes handlers that may send
     */
    public ArtioSessionSender(final Session sessionArg, final String compIdArg, final Lock libraryLockArg) {
        this(sessionArg, compIdArg, libraryLockArg, new LibraryLockTimes(), VenueClock.MACHINE, PriceGrid.NONE);
    }

    /**
     * As the three-argument constructor, counting each send's wait for
     * the lock and its time holding it in {@code lockTimesArg} (T-0062),
     * stamping orders in the market's time as {@code venueClockArg}
     * reads it (T-0080, T-0081), and pricing them on {@code pricesArg}'s
     * ticks (T-0086).
     */
    ArtioSessionSender(final Session sessionArg, final String compIdArg, final Lock libraryLockArg,
                       final LibraryLockTimes lockTimesArg, final VenueClock venueClockArg,
                       final PriceGrid pricesArg) {
        this(sessionArg, compIdArg, libraryLockArg, lockTimesArg, venueClockArg, pricesArg, WireProtocol.FIX_4_4);
    }

    ArtioSessionSender(final Session sessionArg, final String compIdArg, final Lock libraryLockArg,
                       final LibraryLockTimes lockTimesArg, final VenueClock venueClockArg,
                       final PriceGrid pricesArg, final WireProtocol protocolArg) {
        this.protocol = Objects.requireNonNull(protocolArg, "protocol");
        this.session = Objects.requireNonNull(sessionArg, "session");
        this.compId = Objects.requireNonNull(compIdArg, "compId");
        this.libraryLock = Objects.requireNonNull(libraryLockArg, "libraryLock");
        this.lockTimes = Objects.requireNonNull(lockTimesArg, "lockTimes");
        this.venueClock = Objects.requireNonNull(venueClockArg, "venueClock");
        this.prices = Objects.requireNonNull(pricesArg, "prices");
    }

    @Override
    public boolean send(final FixOutboundMessage message) {
        Objects.requireNonNull(message, "message");
        final long result;
        final long asked = System.nanoTime();
        long got = asked;
        libraryLock.lock();
        try {
            got = System.nanoTime();
            result = session.trySend(encode(message));
        } finally {
            libraryLock.unlock();
            lockTimes.send(got - asked, System.nanoTime() - got);
        }
        if (result < 0) {
            // Artio's negative return codes signal back-pressure or session
            // not-LoggedOn. Treat both as "not accepted" — the caller throws
            // ConnectorNotReadyException.
            LOG.debug("Artio Session.trySend returned {} on {} for compId={}",
                    result, message.getClass().getSimpleName(), compId);
            return false;
        }
        return true;
    }

    /**
     * Point this sender at the session that replaces a dropped one.
     * Called by {@link ArtioConnectorBootstrap} after a successful
     * re-logon.
     */
    void rebind(final Session replacement) {
        Objects.requireNonNull(replacement, "replacement");
        libraryLock.lock();
        try {
            this.session = replacement;
        } finally {
            libraryLock.unlock();
        }
    }

    private Encoder encode(final FixOutboundMessage message) {
        return protocol == WireProtocol.FIX_5_0_SP2 ? encodeFix50Sp2(message) : encodeFix44(message);
    }

    /**
     * A message on a FIX 5.0 SP2 market-data session (F-003 R-32): only
     * what a market-data session sends, as on FIX 4.4, with no {@code
     * ApplVerID} (1128), the Logon's default applying.
     */
    private Encoder encodeFix50Sp2(final FixOutboundMessage message) {
        return switch (message) {
            case FixOutboundMessage.MarketDataRequest m -> {
                populateMarketDataRequest(mdRequestEncoder50, m);
                yield mdRequestEncoder50;
            }
            case FixOutboundMessage.SecurityStatusRequest s -> {
                populateSecurityStatusRequest(statusRequestEncoder50, s);
                yield statusRequestEncoder50;
            }
            default -> throw new IllegalStateException("a FIX 5.0 SP2 market-data session sends no "
                    + message.getClass().getSimpleName() + " (" + compId + ")");
        };
    }

    private Encoder encodeFix44(final FixOutboundMessage message) {
        return switch (message) {
            case FixOutboundMessage.NewOrder n -> {
                populateNewOrder(newOrderEncoder, n, nowFixTimestamp(), prices);
                yield newOrderEncoder;
            }
            case FixOutboundMessage.OrderCancel c -> {
                populateCancel(cancelEncoder, c, nowFixTimestamp());
                yield cancelEncoder;
            }
            case FixOutboundMessage.OrderCancelReplaceRequest r -> {
                populateCancelReplace(replaceEncoder, r, nowFixTimestamp(), prices);
                yield replaceEncoder;
            }
            case FixOutboundMessage.MarketDataRequest m -> {
                populateMarketDataRequest(mdRequestEncoder, m);
                yield mdRequestEncoder;
            }
            case FixOutboundMessage.SecurityStatusRequest s -> {
                populateSecurityStatusRequest(statusRequestEncoder, s);
                yield statusRequestEncoder;
            }
            case FixOutboundMessage.QuoteRequest q -> {
                populateQuoteRequest(quoteRequestEncoder, q, venueNow());
                yield quoteRequestEncoder;
            }
            case FixOutboundMessage.QuoteResponse r -> {
                populateQuoteResponse(quoteResponseEncoder, r, nowFixTimestamp(), prices);
                yield quoteResponseEncoder;
            }
            case FixOutboundMessage.Quote q -> {
                populateQuote(quoteEncoder, q, venueNow(), prices);
                yield quoteEncoder;
            }
            case FixOutboundMessage.QuoteCancel c -> {
                populateQuoteCancel(quoteCancelEncoder, c);
                yield quoteCancelEncoder;
            }
            case FixOutboundMessage.QuoteRequestReject r -> {
                populateQuoteRequestReject(quoteRequestRejectEncoder, r, nowFixTimestamp());
                yield quoteRequestRejectEncoder;
            }
            case FixOutboundMessage.QuoteStatusRequest s -> {
                populateQuoteStatusRequest(quoteStatusRequestEncoder, s);
                yield quoteStatusRequestEncoder;
            }
        };
    }

    /** The {@code MsgSeqNum} of the last message sent on the session, for a reconnect that continues it (T-0082). */
    int lastSentMsgSeqNum() {
        libraryLock.lock();
        try {
            return session.lastSentMsgSeqNum();
        } finally {
            libraryLock.unlock();
        }
    }

    /** Whether Artio has asked the market to resend messages and not yet had them all (T-0082). */
    boolean isAwaitingResend() {
        libraryLock.lock();
        try {
            return session.awaitingResend();
        } finally {
            libraryLock.unlock();
        }
    }

    @Override
    public boolean isLoggedOn() {
        libraryLock.lock();
        try {
            return session.isActive();
        } finally {
            libraryLock.unlock();
        }
    }

    @Override
    public boolean isConnected() {
        libraryLock.lock();
        try {
            return session.isConnected();
        } finally {
            libraryLock.unlock();
        }
    }

    @Override
    public void logout() {
        libraryLock.lock();
        try {
            if (!session.isActive()) {
                return;
            }
            // A negative position means the Logout was not written. Nothing will answer it,
            // so the session is closed the blunt way.
            if (session.startLogout() < 0L && session.isConnected()) {
                session.requestDisconnect();
            }
        } finally {
            libraryLock.unlock();
        }
    }

    @Override
    public void requestDisconnect() {
        libraryLock.lock();
        try {
            if (session.isConnected()) {
                session.requestDisconnect();
            }
        } finally {
            libraryLock.unlock();
        }
    }

    @Override
    public String compId() {
        return compId;
    }

    /** The Artio id of the session this sender sends on now. */
    long sessionId() {
        return session.id();
    }

    /** The protocol the session speaks (F-003 R-32). */
    WireProtocol protocol() {
        return protocol;
    }

    /**
     * The {@code BeginString} (8) the session it sends on now speaks, as
     * Artio has it from the session's dictionary: {@code FIXT.1.1} for a
     * FIX 5.0 SP2 session. For tests and diagnostics.
     *
     * @return the session's {@code BeginString}
     */
    public String beginString() {
        libraryLock.lock();
        try {
            return session.beginString();
        } finally {
            libraryLock.unlock();
        }
    }

    // ---- Encoders (package-private static for unit-testability) -----------

    static void populateNewOrder(final NewOrderSingleEncoder encoder,
                                 final FixOutboundMessage.NewOrder n,
                                 final byte[] transactTime,
                                 final PriceGrid prices) {
        encoder.reset();
        encoder.clOrdID(n.clOrdId().value())
                .side(n.side().wireValue())
                .ordType(n.type().wireValue())
                .timeInForce(n.tif().wireValue())
                .transactTime(transactTime);

        encoder.instrument().symbol(n.instrument());
        // OrderQty is integer; scale 0 (no fractional shares in v1).
        encoder.orderQtyData().orderQty(n.quantity(), 0);

        if (n.type() != OrderType.MARKET) {
            // The decimal price, as venues take it: the ticks times the instrument's tick, exactly.
            final PriceGrid.Tick tick = tickOf(prices, n.instrument());
            encoder.price(tick.priceDigits(n.limitPriceTicks()), tick.scale());
        }

        final String account = n.account();
        if (account != null) {
            encoder.account(account);
        }
    }

    static void populateCancel(final OrderCancelRequestEncoder encoder,
                               final FixOutboundMessage.OrderCancel c,
                               final byte[] transactTime) {
        encoder.reset();
        encoder.clOrdID(c.clOrdId().value())
                .origClOrdID(c.origClOrdId().value())
                .side(c.side().wireValue())
                .transactTime(transactTime);

        encoder.instrument().symbol(c.instrument());
        encoder.orderQtyData().orderQty(c.quantity(), 0);
    }

    static void populateCancelReplace(final OrderCancelReplaceRequestEncoder encoder,
                                      final FixOutboundMessage.OrderCancelReplaceRequest r,
                                      final byte[] transactTime,
                                      final PriceGrid prices) {
        encoder.reset();
        encoder.clOrdID(r.clOrdId().value())
                .origClOrdID(r.origClOrdId().value())
                .side(r.side().wireValue())
                .ordType(r.type().wireValue())
                .transactTime(transactTime);

        encoder.instrument().symbol(r.instrument());
        // OrderQty restates the total order quantity, not the remainder.
        encoder.orderQtyData().orderQty(r.quantity(), 0);

        if (r.type() != OrderType.MARKET) {
            final PriceGrid.Tick tick = tickOf(prices, r.instrument());
            encoder.price(tick.priceDigits(r.limitPriceTicks()), tick.scale());
        }
    }

    /**
     * A request for quotes: a {@code NoRelatedSym} entry for each line, in
     * order, each with its time, as FIX 4.4 places it (T-0087); a list has
     * two or more (T-0119, F-003 R-26). The encoder writes each entry's
     * {@code Symbol} first, the group's delimiter. A line with a window
     * carries {@code ExpireTime}, {@code now} plus the window (T-0129, F-003
     * R-31).
     */
    static void populateQuoteRequest(final QuoteRequestEncoder encoder, final FixOutboundMessage.QuoteRequest q,
                                     final Instant now) {
        final byte[] transactTime = fixTimestamp(now);
        encoder.reset();
        encoder.quoteReqID(q.request().value());
        final int count = q.lines().size();
        QuoteRequestEncoder.RelatedSymGroupEncoder entry = encoder.relatedSymGroup(count);
        for (int i = 0; i < count; i++) {
            final RfqRequest line = q.lines().get(i);
            entry.instrument().symbol(line.instrument());
            final Side side = line.side();
            if (side != null) {
                // A two-way request has no Side (T-0124, F-003 R-28).
                entry.side(side.wireValue());
            }
            entry.orderQtyData().orderQty(line.quantity(), 0);
            if (line.windowNanos() > 0L) {
                entry.expireTime(fixTimestampAfter(now, line.windowNanos()));
            }
            entry.transactTime(transactTime);
            final List<String> dealers = line.dealers();
            if (!dealers.isEmpty()) {
                // The dealers asked (T-0122, F-003 R-27): FIX 4.4's Parties inside the entry.
                PartyIDsGroupEncoder party = entry.parties().partyIDsGroup(dealers.size());
                for (int k = 0; k < dealers.size(); k++) {
                    // PartyIDSource Proprietary/Custom code: the market's own id for a firm.
                    party.partyID(dealers.get(k)).partyIDSource(PartyIDSource.PROPRIETARY_CUSTOM_CODE)
                            .partyRole(PARTY_ROLE_LIQUIDITY_PROVIDER);
                    if (k + 1 < dealers.size()) {
                        party = party.next();
                    }
                }
            }
            if (i + 1 < count) {
                entry = entry.next();
            }
        }
    }

    /** An acceptance or a pass (T-0087), with no price; as the four-argument form otherwise. */
    static void populateQuoteResponse(final QuoteResponseEncoder encoder, final FixOutboundMessage.QuoteResponse r,
                                      final byte[] transactTime) {
        populateQuoteResponse(encoder, r, transactTime, PriceGrid.NONE);
    }

    /**
     * An acceptance, a pass or a counter (T-0087, T-0121), naming a quote;
     * no {@code QuoteReqID}, as FIX 4.4 has none. {@code Price} (44) is
     * written when the answer has one, on the instrument's tick, which the
     * grid is asked for only then (F-003 R-29).
     */
    static void populateQuoteResponse(final QuoteResponseEncoder encoder, final FixOutboundMessage.QuoteResponse r,
                                      final byte[] transactTime, final PriceGrid prices) {
        final PriceGrid.@Nullable Tick tick = r.priceTicks() == RfqEvent.NO_PRICE ? null
                : prices.require(r.instrument());
        encoder.reset();
        encoder.quoteRespID(r.quoteRespId())
                .quoteID(r.quote().value())
                .quoteRespType(r.responseType())
                .transactTime(transactTime);
        encoder.instrument().symbol(r.instrument());
        final Side side = r.side();
        if (side != null) {
            encoder.side(side.wireValue());
            encoder.orderQtyData().orderQty(r.quantity(), 0);
        }
        if (tick != null) {
            encoder.price(tick.priceDigits(r.priceTicks()), tick.scale());
        }
    }

    /**
     * A dealer's firm quote (T-0087): an offer to a buyer, a bid to a
     * seller, or both on a two-way quote (T-0124, F-003 R-28), each with
     * the size. A quote with a life carries {@code ValidUntilTime}, {@code
     * now} plus the life (T-0129, F-003 R-31).
     */
    static void populateQuote(final QuoteEncoder encoder, final FixOutboundMessage.Quote q, final Instant now,
                              final PriceGrid prices) {
        final PriceGrid.Tick tick = prices.require(q.instrument());
        final byte[] transactTime = fixTimestamp(now);
        encoder.reset();
        encoder.quoteReqID(q.request().value())
                .quoteID(q.quote().value())
                .quoteType(q.counter() == null ? QUOTE_TYPE_TRADEABLE : QUOTE_TYPE_COUNTER)
                .transactTime(transactTime);
        final String counter = q.counter();
        if (counter != null) {
            // A re-quote answering a counter names it (T-0121, F-003 R-29).
            encoder.quoteRespID(counter);
        }
        encoder.instrument().symbol(q.instrument());
        if (q.bidPriceTicks() != RfqEvent.NO_PRICE) {
            encoder.bidPx(tick.priceDigits(q.bidPriceTicks()), tick.scale()).bidSize(q.quantity(), 0);
        }
        if (q.offerPriceTicks() != RfqEvent.NO_PRICE) {
            encoder.offerPx(tick.priceDigits(q.offerPriceTicks()), tick.scale()).offerSize(q.quantity(), 0);
        }
        if (q.lifeNanos() > 0L) {
            encoder.validUntilTime(fixTimestampAfter(now, q.lifeNanos()));
        }
    }

    /**
     * A dealer's withdrawal of one quote (T-0087): {@code QuoteCancelType}
     * 1, Cancel for Symbol, naming the symbol in one {@code
     * NoQuoteEntries} entry as FIX 4.4 has it, and the quote by its id.
     */
    static void populateQuoteCancel(final QuoteCancelEncoder encoder, final FixOutboundMessage.QuoteCancel c) {
        encoder.reset();
        encoder.quoteReqID(c.request().value())
                .quoteID(c.quote().value())
                .quoteCancelType(QUOTE_CANCEL_FOR_SYMBOL);
        encoder.quoteEntriesGroup(1).instrument().symbol(c.instrument());
    }

    /** A dealer declining an invitation (T-0087): reason 10, Pass, and the instrument, which FIX 4.4 requires. */
    static void populateQuoteRequestReject(final QuoteRequestRejectEncoder encoder,
                                           final FixOutboundMessage.QuoteRequestReject r,
                                           final byte[] transactTime) {
        encoder.reset();
        encoder.quoteReqID(r.request().value())
                .quoteRequestRejectReason(QUOTE_REQUEST_REJECT_PASS)
                .transactTime(transactTime);
        encoder.relatedSymGroup(1).instrument().symbol(r.instrument());
    }

    /**
     * A request for where everything of the session's in one instrument
     * stands (T-0131, F-003 R-24): {@code QuoteStatusReqID}, the
     * instrument, which FIX 4.4 requires, and {@code
     * SubscriptionRequestType} 0, Snapshot. No {@code QuoteID}: it asks
     * about every request and quote of the session's there.
     */
    static void populateQuoteStatusRequest(final QuoteStatusRequestEncoder encoder,
                                           final FixOutboundMessage.QuoteStatusRequest s) {
        encoder.reset();
        encoder.quoteStatusReqID(s.statusRequest().value())
                .subscriptionRequestType(SNAPSHOT_REQUEST);
        encoder.instrument().symbol(s.instrument());
    }

    /**
     * The instrument's tick. The order-entry check's symbol, which no
     * market lists, is priced at a tick of one.
     */
    private static PriceGrid.Tick tickOf(final PriceGrid prices, final String symbol) {
        return ArtioMarketConnector.CHECK_SYMBOL.equals(symbol) ? CHECK_TICK : prices.require(symbol);
    }

    /**
     * A request for one instrument's trading status (T-0088): where it
     * stands and every change after ({@code 263=1}), or where it stands
     * only ({@code 263=0}).
     */
    static void populateSecurityStatusRequest(final SecurityStatusRequestEncoder encoder,
                                              final FixOutboundMessage.SecurityStatusRequest s) {
        encoder.reset();
        encoder.securityStatusReqID(s.securityStatusReqId())
                .subscriptionRequestType(subscriptionTypeWire(s.subscriptionType()));
        encoder.instrument().symbol(s.instrument());
    }

    /** {@link #populateSecurityStatusRequest} in FIX 5.0 SP2: the same fields (F-003 R-32). */
    static void populateSecurityStatusRequest(
            final com.soliscode.simulator.connector.artiogen.fix50sp2.builder.SecurityStatusRequestEncoder encoder,
            final FixOutboundMessage.SecurityStatusRequest s) {
        encoder.reset();
        encoder.securityStatusReqID(s.securityStatusReqId())
                .subscriptionRequestType(subscriptionTypeWire(s.subscriptionType()));
        encoder.instrument().symbol(s.instrument());
    }

    /**
     * {@link #populateMarketDataRequest} in FIX 5.0 SP2: the same fields,
     * the entry types in the {@code MDReqGrp} component and the
     * instruments in {@code InstrmtMDReqGrp} (F-003 R-32).
     */
    static void populateMarketDataRequest(
            final com.soliscode.simulator.connector.artiogen.fix50sp2.builder.MarketDataRequestEncoder encoder,
            final FixOutboundMessage.MarketDataRequest m) {
        encoder.reset();
        encoder.mDReqID(m.mdReqId())
                .subscriptionRequestType(subscriptionTypeWire(m.subscriptionType()))
                .marketDepth(m.depth())
                .mDUpdateType(m.incremental() ? 1 : 0);
        final int entryCount = m.includeTrades() ? 3 : 2;
        var entry = encoder.mDReqGrp().mDEntryTypesGroup(entryCount).mDEntryType('0');  // BID
        entry = entry.next().mDEntryType('1');                                          // OFFER
        if (m.includeTrades()) {
            entry.next().mDEntryType('2');                                              // TRADE
        }
        final int symbolCount = m.instruments().size();
        var related = encoder.instrmtMDReqGrp().relatedSymGroup(symbolCount);
        for (int i = 0; i < symbolCount; i++) {
            related.instrument().symbol(m.instruments().get(i));
            if (i + 1 < symbolCount) {
                related = related.next();
            }
        }
    }

    static void populateMarketDataRequest(final MarketDataRequestEncoder encoder,
                                          final FixOutboundMessage.MarketDataRequest m) {
        encoder.reset();
        encoder.mDReqID(m.mdReqId())
                .subscriptionRequestType(subscriptionTypeWire(m.subscriptionType()))
                .marketDepth(m.depth())
                .mDUpdateType(m.incremental() ? 1 : 0);

        // FIX MDEntryTypes group: BID (0), OFFER (1), TRADE (2 — when
        // includeTrades). v1 always requests BID + OFFER; TRADE is added
        // when the agent's subscription opts in.
        //
        // Artio group-encoder convention: mDEntryTypesGroup(N) returns
        // the *first* entry; call next() to advance to subsequent
        // entries.
        final int entryCount = m.includeTrades() ? 3 : 2;
        var entry = encoder.mDEntryTypesGroup(entryCount).mDEntryType('0');  // BID
        entry = entry.next().mDEntryType('1');                               // OFFER
        if (m.includeTrades()) {
            entry.next().mDEntryType('2');                                   // TRADE
        }

        // Related-symbols group. Each entry exposes an InstrumentEncoder
        // via instrument() that carries the symbol setter.
        final int symbolCount = m.instruments().size();
        var related = encoder.relatedSymGroup(symbolCount);
        for (int i = 0; i < symbolCount; i++) {
            related.instrument().symbol(m.instruments().get(i));
            if (i + 1 < symbolCount) {
                related = related.next();
            }
        }
    }

    private static char subscriptionTypeWire(final FixOutboundMessage.SubscriptionType t) {
        return switch (t) {
            case SNAPSHOT -> '0';
            case SUBSCRIBE -> '1';
            case UNSUBSCRIBE -> '2';
        };
    }

    private byte[] nowFixTimestamp() {
        return fixTimestamp(venueNow());
    }

    /** The market's time now, to the millisecond, as {@code TransactTime} is written. */
    private Instant venueNow() {
        return venueClock.at(Instant.now()).truncatedTo(ChronoUnit.MILLIS);
    }

    /**
     * {@code at} plus {@code nanos}, the duration truncated to the
     * millisecond, as a FIX {@code UTCTimestamp}: a window's {@code
     * ExpireTime} or a quote's {@code ValidUntilTime} (T-0129, F-003 R-31),
     * so that it less the message's {@code TransactTime} is the duration to
     * the millisecond.
     */
    static byte[] fixTimestampAfter(final Instant at, final long nanos) {
        return fixTimestamp(at.plusMillis(nanos / 1_000_000L));
    }

    /** A FIX {@code UTCTimestamp} to the millisecond. */
    static byte[] fixTimestamp(final Instant instant) {
        return FIX_UTC.format(instant).getBytes(StandardCharsets.US_ASCII);
    }
}
