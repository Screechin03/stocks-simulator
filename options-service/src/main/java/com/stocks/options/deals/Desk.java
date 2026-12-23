package com.stocks.options.deals;

import com.stocks.options.deals.Deal.Side;
import com.stocks.options.deals.Deal.Status;
import com.stocks.options.market.Contract;
import com.stocks.options.market.Dealer;
import com.stocks.options.market.Economy;
import com.stocks.options.market.Dealer.Quote;
import com.stocks.options.market.Spot;
import com.stocks.options.market.Underlyings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClientException;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

/**
 * Where you trade options with the exchange. One deal, three steps, and every step can be repeated:
 *
 *  1. price it now and compare with the price you saw. Off by more than 1%? Then you get the new price to look at.
 *  2. write the deal down as PENDING. The request ID makes a double click one deal.
 *  3. ask the ledger to swap the money and the option, with the deal's ID as reference. Then DONE, or REFUSED.
 *
 * If step 3 gets no answer (timeout, ledger down), the deal stays PENDING and the Sweeper asks again with the same
 * reference: the ledger does it at most once. No distributed transaction, just a record of intent and a safe repeat.
 */
@Service
public class Desk {

    private static final Logger log = LoggerFactory.getLogger(Desk.class);
    /** Trading stops a minute before expiry: the price would jump around faster than anybody can decide. */
    public static final Duration CLOSES_BEFORE = Duration.ofMinutes(1);
    static final double TOLERANCE = 0.01;
    static final long MOST = 10_000;

    public record Request(String requestId, String contract, Side side, long quantity, long seenPaise) {
    }

    /** Wrong input. */
    public static class Bad extends RuntimeException {
        public Bad(String message) {
            super(message);
        }
    }

    /** The price moved while you looked. Here is the new one. */
    public static class Moved extends RuntimeException {
        private final Quote quote;

        Moved(Quote quote) {
            super("the price has changed. Have a look at the new one");
            this.quote = quote;
        }

        public Quote quote() {
            return quote;
        }
    }

    public static class NoPrice extends RuntimeException {
        public NoPrice(String underlying) {
            super("no recent price for " + underlying + ", so nothing can be priced. Try again in a moment");
        }
    }

    private final DealStore store;
    private final Ledger ledger;
    private final Spot spot;
    private final Underlyings underlyings;
    private final Clock clock;

    private final Economy economy;

    public Desk(DealStore store, Ledger ledger, Spot spot, Underlyings underlyings, Clock clock, Economy economy) {
        this.economy = economy;
        this.store = store;
        this.ledger = ledger;
        this.spot = spot;
        this.underlyings = underlyings;
        this.clock = clock;
    }

    public Contract contract(String name) {
        Contract c;
        try {
            c = Contract.parse(name);
        } catch (IllegalArgumentException e) {
            throw new Bad(e.getMessage());
        }
        if (!underlyings.has(c.underlying())) {
            throw new Bad("there are no options on " + c.underlying());
        }
        return c;
    }

    /** Priced in the trader's own economy. */
    public Quote quote(String trader, Contract c) {
        long price = spot.last(c.underlying()).orElseThrow(() -> new NoPrice(c.underlying()));
        return Dealer.quote(c, price, clock.instant(), economy.now(trader));
    }

    public Deal trade(String trader, Request r) {
        var before = store.find(trader, r.requestId());
        if (before.isPresent()) {
            return before.get(); // asked again: answer the same, do nothing twice
        }
        Contract c = contract(r.contract());
        Instant now = clock.instant();
        if (!now.isBefore(c.expiry().minus(CLOSES_BEFORE))) {
            throw new Bad("trading in this one has stopped: it expires at " + c.expiry() + ", and is paid out then");
        }
        if (r.quantity() < 1 || r.quantity() > MOST) {
            throw new Bad("between 1 and " + MOST + " at a time");
        }
        long underlying = spot.last(c.underlying()).orElseThrow(() -> new NoPrice(c.underlying()));
        Quote q = Dealer.quote(c, underlying, now, economy.now(trader));
        long price = r.side() == Side.BUY ? q.ask() : q.bid();
        if (r.side() == Side.SELL && price == 0) {
            throw new Bad("the dealer pays nothing for it now. Keep it: it may still be worth something at expiry");
        }
        boolean worse = r.side() == Side.BUY ? price > r.seenPaise() * (1 + TOLERANCE) : price < r.seenPaise() * (1 - TOLERANCE);
        if (worse) {
            throw new Moved(q);
        }
        Deal deal = store.open(trader, r.requestId(), c, r.side(), r.quantity(), price, underlying, now);
        return deal.status() == Status.PENDING ? finish(deal) : deal;
    }

    /** Step 3, also for the Sweeper. */
    public Deal finish(Deal d) {
        String reference = "option-deal:" + d.id();
        try {
            if (d.side() == Side.BUY) {
                ledger.exchange(reference, d.trader(), "INR", d.valuePaise(), d.contract(), d.quantity());
            } else {
                ledger.exchange(reference, d.trader(), d.contract(), d.quantity(), "INR", d.valuePaise());
            }
            store.finish(d.id(), Status.DONE, null, clock.instant());
        } catch (Ledger.Refused e) {
            store.finish(d.id(), Status.REFUSED, e.getMessage(), clock.instant());
        } catch (RestClientException unknown) {
            // Did it happen or not? We can't know. The deal stays PENDING and is asked again later, same reference.
            log.warn("deal {} is waiting for the ledger: {}", d.id(), unknown.getMessage());
        }
        return store.get(d.id());
    }
}
