package com.stocks.order.service;

import com.stocks.contracts.OrderType;
import com.stocks.contracts.Purpose;
import com.stocks.contracts.ShortChanged;
import com.stocks.contracts.Side;
import com.stocks.order.domain.Instrument;
import com.stocks.order.domain.Money;
import com.stocks.order.domain.Trigger;
import com.stocks.order.service.OrderExceptions.OrderRejectedException;
import com.stocks.order.service.OrderExceptions.TriggerNotFoundException;
import com.stocks.order.service.OrderExceptions.TriggerOverException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.LongSummaryStatistics;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Stop-loss and target orders.
 *
 * Two steps, on purpose:
 *  1. onTrades, on the Kafka thread: mark what this trade reaches as FIRED. Only SQL, so it's quick, and it happens
 *     BEFORE the trade is acknowledged to Kafka. If we crash here the trade comes again: no price is ever missed.
 *  2. run, on a timer: place the orders of FIRED triggers. This calls the ledger over HTTP, which may be slow or
 *     down, and must not hold up the Kafka thread.
 *
 * A trigger sells your shares once, not twice, whatever crashes in between. That is what the lease and the order ID
 * are for, see TriggerStore.lease and TriggerStore.complete.
 */
@Service
public class TriggerService {

    private static final Logger log = LoggerFactory.getLogger(TriggerService.class);
    private static final int MAX_WAITING = 20;

    private final TriggerStore triggers;
    private final OrderService orders;
    private final Instruments instruments;
    private final OrderIdGenerator ids;
    private final Clock clock;
    private final Duration lease;
    /** Only to refuse a stop that is already reached. Empty after a restart until the first trade, and that's fine. */
    private final Map<String, Long> lastPrices = new ConcurrentHashMap<>();

    public TriggerService(TriggerStore triggers, OrderService orders, Instruments instruments, OrderIdGenerator ids,
                          Clock clock, @Value("${triggers.lease:5s}") Duration lease) {
        this.triggers = triggers;
        this.orders = orders;
        this.instruments = instruments;
        this.ids = ids;
        this.clock = clock;
        this.lease = lease;
    }

    /** @param lower rupees, or null. @param upper rupees, or null. */
    public Trigger create(String traderId, String rawSymbol, Side side, Purpose purpose, long quantity, BigDecimal lower, BigDecimal upper) {
        Instrument instrument = instruments.require(rawSymbol, traderId);
        OrderService.validatePurpose(marketOrder(instrument.symbol(), side, purpose, quantity));
        Prices prices = validate(instrument, quantity, lower, upper);
        if (triggers.countWaiting(traderId) >= MAX_WAITING) {
            throw new OrderRejectedException("you can have at most " + MAX_WAITING + " of these waiting");
        }
        long id = triggers.create(traderId, instrument.symbol(), side, purpose, quantity, prices.lower(), prices.upper(), clock.instant());
        return find(traderId, id);
    }

    public Trigger change(String traderId, long id, long quantity, BigDecimal lower, BigDecimal upper) {
        Prices prices = validate(instruments.require(findOwn(traderId, id).symbol()), quantity, lower, upper);
        if (!triggers.change(traderId, id, quantity, prices.lower(), prices.upper(), clock.instant())) {
            throw new TriggerOverException();
        }
        return find(traderId, id);
    }

    public void cancel(String traderId, long id) {
        findOwn(traderId, id);
        if (!triggers.cancel(traderId, id, clock.instant())) {
            throw new TriggerOverException();
        }
    }

    public List<Trigger> of(String traderId) {
        return triggers.of(traderId);
    }

    private Trigger findOwn(String traderId, long id) {
        Trigger t = find(traderId, id);
        if (t.forced()) {
            throw new OrderRejectedException("the exchange needs this one. It goes away when you buy the borrowed shares back");
        }
        return t;
    }

    private static PlaceOrderCommand marketOrder(String symbol, Side side, Purpose purpose, long quantity) {
        return new PlaceOrderCommand(symbol, side, OrderType.MARKET, null, quantity, purpose);
    }

    private Trigger find(String traderId, long id) {
        return triggers.find(traderId, id).orElseThrow(() -> new TriggerNotFoundException(id));
    }

    private record Prices(Long lower, Long upper) {
    }

    private Prices validate(Instrument instrument, long quantity, BigDecimal lower, BigDecimal upper) {
        instruments.validQuantity(quantity);
        if (lower == null && upper == null) {
            throw new OrderRejectedException("give at least one price to wait for");
        }
        Long low = lower == null ? null : instruments.validPrice(lower, instrument);
        Long high = upper == null ? null : instruments.validPrice(upper, instrument);
        if (low != null && high != null && low >= high) {
            throw new OrderRejectedException("the lower price must be below the higher one");
        }
        Long last = lastPrices.get(instrument.symbol());
        if (last != null && (low != null && low >= last || high != null && high <= last)) {
            throw new OrderRejectedException("the price is already there, at ₹" + Money.toRupees(last));
        }
        return new Prices(low, high);
    }

    /**
     * @param at when the trade happened. After a crash Kafka sends old trades again; without this check an old price
     *           would fire a trigger that was only created later.
     */
    public record Traded(long pricePaise, Instant at) {
    }

    /**
     * @param trades all in this symbol, oldest first. Nearly always none of them reaches anything, and asking the
     *               database once for the whole range is enough to know that.
     */
    public void onTrades(String symbol, List<Traded> trades) {
        lastPrices.put(symbol, trades.getLast().pricePaise());
        LongSummaryStatistics range = trades.stream().mapToLong(Traded::pricePaise).summaryStatistics();
        if (!triggers.anyReached(symbol, range.getMin(), range.getMax())) {
            return;
        }
        for (Traded t : trades) { // one by one, so that each fires at the price of the trade that really reached it
            int fired = triggers.fire(symbol, t.pricePaise(), t.at(), clock.instant());
            if (fired > 0) log.info("{} trigger(s) fired by {} at {}", fired, symbol, t.pricePaise());
        }
    }

    /** The ledger says what a trader owes and from which price on that is too dangerous. Same machinery as a stop-loss. */
    public void guard(ShortChanged position) {
        triggers.guard(position, clock.instant());
    }

    @Scheduled(fixedDelayString = "${triggers.poll-interval-ms:200}")
    public void run() {
        while (true) {
            long orderId = ids.next();
            Instant now = clock.instant();
            Optional<Trigger> next = triggers.lease(orderId, now, now.plus(lease));
            if (next.isEmpty()) {
                return;
            }
            place(next.get(), orderId);
        }
    }

    /**
     * A MARKET order: once the stop is reached you want to be out, at whatever price there is. In a fast fall that can
     * be well below the stop (slippage). Zerodha uses a limit order here: better price, but it may never fill.
     */
    private void place(Trigger t, long orderId) {
        try {
            orders.place(t.traderId(), marketOrder(t.symbol(), t.side(), t.purpose(), t.quantity()),
                    orderId, (order, command) -> triggers.complete(t.id(), order, command));
        } catch (OrderRejectedException e) {
            triggers.fail(t.id(), orderId, e.getMessage(), clock.instant()); // a "no" stays a no: don't retry
            log.info("trigger {} could not place its order: {}", t.id(), e.getMessage());
        } catch (RuntimeException e) {
            // "I don't know" (ledger down, database error). Keep it FIRED: the lease runs out and the next run retries.
            log.warn("trigger {} will be retried: {}", t.id(), e.toString());
        }
    }
}
