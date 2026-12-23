package com.stocks.order.service;

import com.stocks.contracts.OrderCommand;
import com.stocks.contracts.OrderCommand.CancelOrder;
import com.stocks.contracts.OrderCommand.NewOrder;
import com.stocks.contracts.OrderType;
import com.stocks.contracts.Purpose;
import com.stocks.contracts.Side;
import com.stocks.order.domain.Instrument;
import com.stocks.order.domain.OrderRecord;
import com.stocks.order.metrics.OrderJourney;
import com.stocks.order.metrics.OrderJourney.Stage;
import com.stocks.order.ledger.LedgerClient;
import com.stocks.order.ledger.LedgerClient.HoldOutcome;
import com.stocks.order.ledger.LedgerClient.HoldRequest;
import com.stocks.order.service.OrderExceptions.OrderNotCancellableException;
import com.stocks.order.service.OrderExceptions.OrderNotFoundException;
import com.stocks.order.service.OrderExceptions.OrderRejectedException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.function.BiConsumer;

/**
 * Business rules for orders. Knows nothing about HTTP, Kafka or SQL: it talks to OrderStore and LedgerClient
 * interfaces. All dependencies arrive through the constructor, which is what makes it unit-testable with fakes.
 *
 * Deliberately NOT @Transactional. place() calls the ledger over HTTP, and a database transaction must never stay
 * open across a network call: it would hold a pooled connection (and possibly row locks) for as long as the
 * remote service takes. The short transaction lives inside OrderStore.insertWithCommand instead.
 */
@Service
public class OrderService {

    private static final Logger log = LoggerFactory.getLogger(OrderService.class);

    private final Instruments instruments;
    private final OrderStore store;
    private final LedgerClient ledger;
    private final OrderIdGenerator ids;
    private final Clock clock;
    private final OrderJourney journey;

    public OrderService(Instruments instruments, OrderStore store, LedgerClient ledger,
                        OrderIdGenerator ids, Clock clock, OrderJourney journey) {
        this.instruments = instruments;
        this.store = store;
        this.ledger = ledger;
        this.ids = ids;
        this.clock = clock;
        this.journey = journey;
    }

    /**
     * 1. validate   2. reserve funds in the ledger   3. save order + outbox row in ONE transaction
     * A tiny SAGA: a multi-service operation without a distributed transaction, where each step has an undo.
     *
     * Every way this can go wrong after step 2 started (ledger timeout, database error, this process dying) leaves
     * the hold INTENT behind, and HoldSweeper releases the hold. So there is no undo code in here at all.
     */
    public OrderRecord place(String traderId, PlaceOrderCommand cmd) {
        return place(traderId, cmd, ids.next(), store::insertWithCommand);
    }

    /**
     * @param orderId chosen by the caller, so a trigger can write down which order it is about to place
     * @param save    step 3. A trigger saves a little more in the same transaction.
     */
    OrderRecord place(String traderId, PlaceOrderCommand cmd, long orderId, BiConsumer<OrderRecord, OrderCommand> save) {
        Instrument instrument = instruments.require(cmd.symbol(), traderId);
        String symbol = instrument.symbol();
        instruments.validQuantity(cmd.quantity());
        validatePurpose(cmd);
        long pricePaise = validatePrice(cmd, instrument);

        OrderRecord order = OrderRecord.newOrder(orderId, traderId, symbol, cmd.side(), cmd.purpose(), cmd.type(),
                pricePaise, cmd.quantity(), clock.instant());

        // Step 2: reserve BEFORE the order can reach the engine. The engine never checks balances.
        long holdPrice = switch (cmd.purpose()) {
            case NORMAL -> cmd.side() == Side.SELL ? 0
                    : cmd.type() == OrderType.MARKET ? instrument.upper() // worst case a market buy can pay
                    : pricePaise;
            case SHORT -> instrument.upper();  // the deposit is a part of the price, and a sell can trade higher than its limit
            case COVER -> 0;                   // paid from the security that is locked already
        };
        long asked = System.nanoTime();
        store.beginHold(order.id());
        HoldOutcome hold = ledger.placeHold(new HoldRequest(order.id(), traderId, symbol, cmd.side(),
                cmd.purpose(), cmd.quantity(), holdPrice));
        if (hold != HoldOutcome.HELD) {
            store.forgetHold(order.id());
            throw new OrderRejectedException(switch (hold) {
                case OWNS_SHARES -> "sell the shares you own first";
                case NOTHING_TO_BUY_BACK -> "you haven't borrowed that many shares, or they are being bought back already";
                default -> cmd.side() == Side.BUY || cmd.purpose() == Purpose.SHORT ? "insufficient funds" : "insufficient shares";
            });
        }

        long reserved = System.nanoTime();

        // Step 3: order + its outbox message, atomically.
        save.accept(order,
                new NewOrder(order.id(), symbol, cmd.side(), cmd.type(), pricePaise, cmd.quantity()));
        journey.took(Stage.RESERVE, reserved - asked);
        journey.took(Stage.SAVE, System.nanoTime() - reserved);
        journey.accepted();

        log.info("accepted order {} {} {} {} x{} @{} for {}", order.id(), cmd.side(), cmd.type(), symbol,
                cmd.quantity(), pricePaise, traderId);
        return order;
    }

    public OrderRecord get(String traderId, long orderId) {
        return store.findById(orderId)
                .filter(o -> o.traderId().equals(traderId)) // someone else's order looks exactly like a missing one
                .orElseThrow(() -> new OrderNotFoundException(orderId));
    }

    public List<OrderRecord> recent(String traderId) {
        return store.findRecent(traderId);
    }

    public List<OrderRecord> active(String traderId, String symbol) {
        return store.findActive(traderId, instruments.require(symbol).symbol());
    }

    public List<OrderRecord> aliveBetween(String traderId, String symbol, Instant from, Instant to) {
        return store.findAliveBetween(traderId, instruments.require(symbol).symbol(), from, to);
    }

    /** Queues a cancel for the engine. The result arrives asynchronously as a CANCELLED event. */
    public OrderRecord requestCancel(String traderId, long orderId) {
        OrderRecord order = get(traderId, orderId);
        if (!order.isActive()) {
            throw new OrderNotCancellableException(orderId, order.status());
        }
        store.appendCommand(new CancelOrder(orderId, order.symbol()));
        return order;
    }

    static void validatePurpose(PlaceOrderCommand cmd) {
        boolean fits = switch (cmd.purpose()) {
            case NORMAL -> true;
            case SHORT -> cmd.side() == Side.SELL;
            // At any price, so that it's over in a moment. Waiting in the book, it would keep the forced buy-back away.
            case COVER -> cmd.side() == Side.BUY && cmd.type() == OrderType.MARKET;
        };
        if (!fits) {
            throw new OrderRejectedException("borrowed shares are sold (SHORT), or bought back at the market price (COVER)");
        }
    }

    private long validatePrice(PlaceOrderCommand cmd, Instrument instrument) {
        if (cmd.type() == OrderType.MARKET) {
            if (cmd.price() != null) {
                throw new OrderRejectedException("market orders must not have a price");
            }
            return 0;
        }
        if (cmd.price() == null) {
            throw new OrderRejectedException("limit orders need a price");
        }
        return instruments.validPrice(cmd.price(), instrument);
    }
}
