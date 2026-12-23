package com.stocks.order.service;

import com.stocks.contracts.OrderCommand.CancelOrder;
import com.stocks.contracts.OrderCommand.NewOrder;
import com.stocks.contracts.OrderType;
import com.stocks.contracts.Side;
import com.stocks.contracts.Personal;
import com.stocks.order.config.ExchangeProperties;
import com.stocks.order.config.ExchangeProperties.PriceBand;
import com.stocks.order.domain.OrderRecord;
import com.stocks.order.domain.OrderStatus;
import com.stocks.order.ledger.LedgerClient;
import com.stocks.order.service.OrderExceptions.OrderNotCancellableException;
import com.stocks.order.service.OrderExceptions.OrderNotFoundException;
import com.stocks.order.service.OrderExceptions.OrderRejectedException;
import com.stocks.order.metrics.OrderJourney;
import com.stocks.order.support.InMemoryOrderStore;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A plain unit test: NO Spring, NO MySQL, NO Kafka, NO ledger. Hand-written fakes for each dependency.
 * Only possible because OrderService receives everything through its constructor.
 */
class OrderServiceTest {

    /** Fake ledger: records holds and releases; can be told to say "insufficient funds". */
    static class FakeLedger implements LedgerClient {
        final List<HoldRequest> holds = new ArrayList<>();
        final List<Long> released = new ArrayList<>();
        boolean broke;
        boolean timesOut;

        @Override
        public HoldOutcome placeHold(HoldRequest request) {
            if (broke) return HoldOutcome.INSUFFICIENT_FUNDS;
            holds.add(request);
            if (timesOut) throw new LedgerUnavailableException("read timed out", null);
            return HoldOutcome.HELD;
        }

        @Override
        public void releaseHold(long orderId) {
            released.add(orderId);
        }
    }

    static class NoListings implements ListingStore {
        @Override public List<com.stocks.order.domain.Instrument> all() { return List.of(); }
        @Override public boolean save(com.stocks.order.domain.Instrument i) { return false; }
    }

    private static final Instant NOW = Instant.parse("2026-12-11T09:15:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    private InMemoryOrderStore store;
    private FakeLedger ledger;
    private OrderService service;

    @BeforeEach
    void setUp() {
        store = new InMemoryOrderStore();
        ledger = new FakeLedger();
        ExchangeProperties props = new ExchangeProperties(Map.of(
                "RELIANCE", new PriceBand(new BigDecimal("2000.00"), new BigDecimal("3000.00")),
                "TCS", new PriceBand(new BigDecimal("3000.00"), new BigDecimal("4000.00"))), 5, 1_000, "bot-maker");
        service = new OrderService(new Instruments(props, new NoListings()), store, ledger, new OrderIdGenerator(CLOCK, store), CLOCK,
                new OrderJourney(CLOCK, new SimpleMeterRegistry()));
    }

    private static PlaceOrderCommand limit(Side side, String symbol, String price, long qty) {
        return new PlaceOrderCommand(symbol, side, OrderType.LIMIT, new BigDecimal(price), qty);
    }

    @Test
    void validOrderReservesFundsThenSavesOrderAndCommandTogether() {
        OrderRecord o = service.place("alice", limit(Side.BUY, "reliance", "2500.50", 10));

        assertEquals(OrderStatus.PENDING_NEW, o.status());
        assertEquals("RELIANCE", o.symbol(), "symbol is normalised to upper case");
        assertEquals(new LedgerClient.HoldRequest(o.id(), "alice", "RELIANCE", Side.BUY, 10, 250_050), ledger.holds.getFirst(),
                "a limit buy reserves quantity × limit price");
        assertEquals(List.of(new NewOrder(o.id(), "RELIANCE", Side.BUY, OrderType.LIMIT, 250_050, 10)), store.outbox);
    }

    @Test
    void marketBuyReservesAtTheUpperPriceBand() {
        service.place("alice", new PlaceOrderCommand("RELIANCE", Side.BUY, OrderType.MARKET, null, 3));

        assertEquals(300_000, ledger.holds.getFirst().holdPricePaise(),
                "₹3000 upper band: the most a market buy could ever pay per share");
    }

    @Test
    void sellReservesSharesNotCash() {
        service.place("alice", limit(Side.SELL, "TCS", "3500", 7));

        assertEquals(Side.SELL, ledger.holds.getFirst().side());
        assertEquals(0, ledger.holds.getFirst().holdPricePaise());
    }

    @Test
    void insufficientFundsRejectsAndNothingIsSaved() {
        ledger.broke = true;

        OrderRejectedException e = assertThrows(OrderRejectedException.class,
                () -> service.place("alice", limit(Side.BUY, "RELIANCE", "2500", 1)));

        assertEquals("insufficient funds", e.getMessage());
        assertTrue(store.outbox.isEmpty(), "the engine must never see an unfunded order");
        assertTrue(store.intents.isEmpty(), "nothing was held, so there is nothing to clean up");
    }

    /** The ledger DID hold the money; only its reply got lost. */
    @Test
    void ifTheLedgerTimesOutTheHoldIsReleasedLater() {
        ledger.timesOut = true;

        assertThrows(LedgerClient.LedgerUnavailableException.class,
                () -> service.place("alice", limit(Side.BUY, "RELIANCE", "2500", 1)));
        assertTrue(store.outbox.isEmpty());

        sweeper().sweep();
        assertEquals(List.of(ledger.holds.getFirst().orderId()), ledger.released);
        assertTrue(store.intents.isEmpty());
    }

    private HoldSweeper sweeper() {
        return new HoldSweeper(store, ledger, CLOCK, java.time.Duration.ofSeconds(10));
    }

    @Test
    void ifSavingFailsAfterTheHoldTheHoldIsReleased() {
        store.failWrites = true;

        assertThrows(IllegalStateException.class, () -> service.place("alice", limit(Side.BUY, "RELIANCE", "2500", 1)));

        assertEquals(1, ledger.holds.size());
        sweeper().sweep();
        assertEquals(List.of(ledger.holds.getFirst().orderId()), ledger.released,
                "compensation: money reserved for an order that doesn't exist must be given back");
    }

    @Test
    void eachTraderTradesTheirOwnCopyOfAPracticeShareAndNobodyElses() {
        String alices = Personal.symbol("RELIANCE", "alice");
        OrderRecord o = service.place("alice", limit(Side.BUY, alices.toLowerCase(), "2500", 1));
        assertEquals(alices, o.symbol(), "its own book, within the share's band");
        assertThrows(OrderRejectedException.class, () -> service.place("bob", limit(Side.BUY, alices, "2500", 1)),
                "someone else's copy looks like a market that doesn't exist");
        assertEquals(alices, service.place("bot-maker", limit(Side.SELL, alices, "2500", 1)).symbol(), "the bots make the market");
        assertThrows(OrderRejectedException.class, () -> service.place("alice", limit(Side.BUY, alices, "1999.95", 1)), "the band still holds");
    }

    @Test
    void businessRulesRejectBadOrdersBeforeTouchingTheLedger() {
        assertThrows(OrderRejectedException.class, () -> service.place("a", limit(Side.BUY, "NOPE", "2500", 1)));
        assertThrows(OrderRejectedException.class, () -> service.place("a", limit(Side.BUY, "RELIANCE", "2500.03", 1)),
                "not a multiple of the ₹0.05 tick");
        assertThrows(OrderRejectedException.class, () -> service.place("a", limit(Side.BUY, "RELIANCE", "2500.001", 1)));
        assertThrows(OrderRejectedException.class, () -> service.place("a", limit(Side.BUY, "RELIANCE", "1999.95", 1)),
                "below the lower band");
        assertThrows(OrderRejectedException.class, () -> service.place("a", limit(Side.BUY, "RELIANCE", "3000.05", 1)),
                "above the upper band");
        assertThrows(OrderRejectedException.class, () -> service.place("a", limit(Side.BUY, "RELIANCE", "2500", 1_001)));
        assertThrows(OrderRejectedException.class, () -> service.place("a",
                new PlaceOrderCommand("RELIANCE", Side.BUY, OrderType.LIMIT, null, 1)));
        assertThrows(OrderRejectedException.class, () -> service.place("a",
                new PlaceOrderCommand("RELIANCE", Side.BUY, OrderType.MARKET, new BigDecimal("2500"), 1)));

        assertTrue(ledger.holds.isEmpty(), "invalid orders must not reserve anything");
    }

    @Test
    void idsAreTimestampsThatNeverRepeat() {
        OrderIdGenerator ids = new OrderIdGenerator(CLOCK, store);
        long micros = NOW.toEpochMilli() * 1_000;
        assertEquals(micros, ids.next());
        assertEquals(micros + 1, ids.next(), "same microsecond: one more");
    }

    @Test
    void idsKeepIncreasingWhenTheClockWasSetBackBeforeARestart() {
        long before = service.place("alice", limit(Side.BUY, "RELIANCE", "2500", 1)).id();
        Clock wrong = Clock.offset(CLOCK, java.time.Duration.ofDays(-1));
        assertTrue(new OrderIdGenerator(wrong, store).next() > before);
    }

    @Test
    void tradersCannotSeeOrCancelEachOthersOrders() {
        long id = service.place("alice", limit(Side.BUY, "RELIANCE", "2500", 1)).id();

        assertThrows(OrderNotFoundException.class, () -> service.get("bob", id));
        assertThrows(OrderNotFoundException.class, () -> service.requestCancel("bob", id));
    }

    @Test
    void cancelIsQueuedOnlyForActiveOrders() {
        long id = service.place("alice", limit(Side.BUY, "RELIANCE", "2500", 1)).id();

        service.requestCancel("alice", id);
        assertEquals(new CancelOrder(id, "RELIANCE"), store.outbox.getLast());

        store.update(Map.of(id, o -> o.applyTrade(0, 1, NOW))); // now FILLED
        assertThrows(OrderNotCancellableException.class, () -> service.requestCancel("alice", id));
    }
}
