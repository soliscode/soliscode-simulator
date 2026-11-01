package com.soliscode.simulator.connector;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Objects;
import java.util.concurrent.locks.Lock;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.simulator.agent.api.OrderType;
import com.soliscode.simulator.connector.codec.builder.MarketDataRequestEncoder;
import com.soliscode.simulator.connector.codec.builder.NewOrderSingleEncoder;
import com.soliscode.simulator.connector.codec.builder.OrderCancelReplaceRequestEncoder;
import com.soliscode.simulator.connector.codec.builder.OrderCancelRequestEncoder;
import com.soliscode.simulator.connector.codec.builder.SecurityStatusRequestEncoder;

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
    private static final PriceGrid.Tick CHECK_TICK =
            PriceGrid.Tick.of(ArtioMarketConnector.CHECK_SYMBOL, BigDecimal.ONE);

    /** Replaced by {@link #rebind} when the session is re-established after a drop. */
    private volatile Session session;
    private final String compId;
    private final Lock libraryLock;
    private final LibraryLockTimes lockTimes;
    private final VenueClock venueClock;
    private final PriceGrid prices;

    // Pre-allocated encoders. Reused across calls; reset before each populate.
    private final NewOrderSingleEncoder newOrderEncoder = new NewOrderSingleEncoder();
    private final OrderCancelRequestEncoder cancelEncoder = new OrderCancelRequestEncoder();
    private final OrderCancelReplaceRequestEncoder replaceEncoder = new OrderCancelReplaceRequestEncoder();
    private final MarketDataRequestEncoder mdRequestEncoder = new MarketDataRequestEncoder();
    private final SecurityStatusRequestEncoder statusRequestEncoder = new SecurityStatusRequestEncoder();

    /**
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
        return fixTimestamp(venueClock.at(Instant.now()));
    }

    /** A FIX {@code UTCTimestamp} to the millisecond. */
    static byte[] fixTimestamp(final Instant instant) {
        return FIX_UTC.format(instant).getBytes(StandardCharsets.US_ASCII);
    }
}
