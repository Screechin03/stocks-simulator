package com.stocks.order.service;

import com.stocks.order.config.ExchangeProperties;
import com.stocks.order.domain.Instrument;
import com.stocks.order.domain.Money;
import com.stocks.order.service.OrderExceptions.OrderRejectedException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;
import com.stocks.contracts.Personal;
import java.util.Map;

/**
 * Everything that can be traded: the house stocks from application.yml plus what was listed at runtime.
 *
 * Asked for on every single order, changed almost never: so reads come from memory. The map is never modified, it is
 * REPLACED by a new one (copy-on-write). A reader sees the old map or the new one, never something in between, and
 * needs no lock. The refresh is for a second instance of this service, which learns about a listing a bit later.
 */
@Component
public class Instruments {

    private final ExchangeProperties exchange;
    private final ListingStore listings;
    private volatile Map<String, Instrument> bySymbol = Map.of();

    public Instruments(ExchangeProperties exchange, ListingStore listings) {
        this.exchange = exchange;
        this.listings = listings;
        refresh();
    }

    @Scheduled(fixedDelayString = "${exchange.refresh-ms:5000}", initialDelayString = "${exchange.refresh-ms:5000}")
    final void refresh() {
        Map<String, Instrument> all = new LinkedHashMap<>();
        listings.all().forEach(i -> all.put(i.symbol(), i));
        exchange.instruments().forEach((symbol, band) -> all.put(symbol,
                new Instrument(symbol, null, null, Money.toPaise(band.lower()), Money.toPaise(band.upper()))));
        bySymbol = Collections.unmodifiableMap(all);
    }

    public Collection<Instrument> all() {
        return bySymbol.values();
    }

    /**
     * What one trader sees: the shared real markets and their OWN copies of the practice shares (see Personal).
     * Without a login (the simulator, the strategy runner) everything stays as it was: the shares themselves.
     */
    public List<Instrument> visibleTo(String trader) {
        if (trader == null) return List.copyOf(bySymbol.values());
        return Stream.concat(
                bySymbol.values().stream().filter(i -> i.source() != null),
                bySymbol.values().stream().filter(i -> i.source() == null).map(i -> copy(i, Personal.symbol(i.symbol(), trader))))
                .toList();
    }

    /** Accepts "tcs " for TCS, and any well-formed copy of a practice share. Says nothing about who may trade it. */
    public Instrument require(String raw) {
        String symbol = raw.trim().toUpperCase(Locale.ROOT);
        Instrument found = bySymbol.get(symbol);
        if (found == null && Personal.wellFormed(symbol)) {
            Instrument share = bySymbol.get(Personal.base(symbol));
            if (share != null && share.source() == null) found = copy(share, symbol);
        }
        if (found == null) {
            throw new OrderRejectedException("unknown symbol " + symbol);
        }
        return found;
    }

    /** Someone else's copy looks exactly like a market that doesn't exist: we don't say whose it is. */
    public Instrument require(String raw, String trader) {
        Instrument found = require(raw);
        if (!Personal.mayTrade(trader, found.symbol())) {
            throw new OrderRejectedException("unknown symbol " + found.symbol());
        }
        return found;
    }

    /** A copy trades within its share's price band. */
    private static Instrument copy(Instrument share, String symbol) {
        return new Instrument(symbol, share.name(), null, share.lower(), share.upper());
    }

    /** Declares what a listing should look like. Saying the same thing twice changes nothing. */
    public void list(Instrument instrument) {
        boolean house = exchange.instruments().containsKey(instrument.symbol());
        if (house || !listings.save(instrument)) {
            throw new OrderRejectedException(instrument.symbol() + " is already listed as something else");
        }
        refresh();
    }

    /** Checks a price against tick size and band. @return paise */
    long validPrice(BigDecimal rupees, Instrument instrument) {
        long paise;
        try {
            paise = Money.toPaise(rupees);
        } catch (IllegalArgumentException e) {
            throw new OrderRejectedException(e.getMessage());
        }
        if (paise % exchange.tickSizePaise() != 0) {
            throw new OrderRejectedException("price must be a multiple of ₹"
                    + Money.toRupees(exchange.tickSizePaise()) + " (tick size)");
        }
        if (paise < instrument.lower() || paise > instrument.upper()) {
            throw new OrderRejectedException("price outside today's band ₹" + Money.toRupees(instrument.lower())
                    + " to ₹" + Money.toRupees(instrument.upper()));
        }
        return paise;
    }

    void validQuantity(long quantity) {
        if (quantity > exchange.maxQuantity()) {
            throw new OrderRejectedException("quantity " + quantity + " exceeds max " + exchange.maxQuantity());
        }
    }
}
