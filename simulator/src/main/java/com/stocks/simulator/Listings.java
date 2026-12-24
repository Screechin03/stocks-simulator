package com.stocks.simulator;

import com.stocks.simulator.Exchange.Instrument;
import com.stocks.simulator.PriceSource.SourceUnavailable;
import com.stocks.simulator.PriceSource.Unsuitable;
import com.stocks.simulator.Reference.Now;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Real indices and shares that are traded here: adds them, and keeps asking what they cost.
 * Which ones exist is stored in the order service. This class only remembers prices, so it can restart any time.
 */
@Component
class Listings {

    private static final Logger log = LoggerFactory.getLogger(Listings.class);
    private static final double BAND = 0.20;          // like NSE: at most 20% away
    private static final long MIN_PRICE = 1_000;      // ₹10: below that one tick would already be a big move
    private static final Map<String, String> NICE_NAMES = Map.of("^NSEI", "NIFTY50", "^BSESN", "SENSEX",
            "^NSEBANK", "BANKNIFTY", "^GSPC", "SP500", "^DJI", "DOWJONES", "^IXIC", "NASDAQ", "^NDX", "NASDAQ100",
            "^FTSE", "FTSE100", "^N225", "NIKKEI225", "^GDAXI", "DAX");

    /** One followed instrument. */
    private static final class Followed {
        final Instrument instrument;
        volatile Reference reference;
        volatile Instant askAgain = Instant.EPOCH;
        volatile int failures;

        Followed(Instrument instrument) {
            this.instrument = instrument;
        }
    }

    record Status(String symbol, String name, Reference.State state, long price, long previousClose, Instant at) {
    }

    static class NotPossible extends RuntimeException {
        NotPossible(String message) {
            super(message);
        }
    }

    private final PriceSource source;
    private final Exchange exchange;
    private final Clock clock = Clock.systemUTC();
    private final Duration pollOpen;
    private final Duration pollClosed;
    private final int replaySpeed;
    private final int max;
    private final List<String> defaults;
    private final Map<String, Followed> bySymbol = new ConcurrentHashMap<>();

    Listings(PriceSource source, Exchange exchange, @Value("${feed.poll-open}") Duration pollOpen,
             @Value("${feed.poll-closed}") Duration pollClosed, @Value("${feed.replay-speed}") int replaySpeed,
             @Value("${feed.max}") int max, @Value("${feed.defaults:}") List<String> defaults) {
        this.defaults = defaults;
        this.source = source;
        this.exchange = exchange;
        this.pollOpen = pollOpen;
        this.pollClosed = pollClosed;
        this.replaySpeed = replaySpeed;
        this.max = max;
    }

    /** One at a time: two people who paste the same link in the same second should both get the same listing. */
    synchronized Status add(String link) {
        String ticker = Link.ticker(link).orElseThrow(() -> new NotPossible(
                "That isn't a link we can read. Paste one from Yahoo Finance, TradingView, Google Finance, NSE, Kite or Groww, or type a name like NIFTY 50."));
        Reference reference;
        try {
            reference = source.look(ticker).orElseThrow(() -> new NotPossible("Yahoo Finance doesn't know " + ticker + "."));
        } catch (Unsuitable e) {
            throw new NotPossible(e.getMessage());
        }
        if (reference.price() < MIN_PRICE) {
            throw new NotPossible(reference.name() + " costs less than ₹10. That is too little to practise with here.");
        }
        List<Instrument> known = exchange.instruments();
        Optional<Instrument> already = known.stream().filter(i -> ticker.equals(i.source())).findFirst();
        if (already.isEmpty() && known.stream().filter(i -> i.source() != null).count() >= max) {
            throw new NotPossible("There are already " + max + " real markets here, and that is the limit.");
        }
        String symbol = already.map(Instrument::symbol).orElseGet(() -> symbolFor(ticker));
        Instrument instrument = banded(symbol, reference);
        try {
            exchange.list(instrument);
        } catch (HttpClientErrorException.BadRequest taken) {
            throw new NotPossible(symbol + " is already the name of something else here.");
        }
        Followed f = new Followed(instrument);
        remember(f, reference);
        bySymbol.put(symbol, f);
        log.info("following {} as {}", ticker, symbol);
        return status(f);
    }

    static String symbolFor(String ticker) {
        String plain = NICE_NAMES.getOrDefault(ticker, ticker.replaceAll("[^A-Z0-9.]", ""));
        return plain.length() > 16 ? plain.substring(0, 16) : plain;
    }

    private static Instrument banded(String symbol, Reference r) {
        return new Instrument(symbol, r.name(), r.ticker(), tick(r.price() * (1 - BAND)), tick(r.price() * (1 + BAND)), 5);
    }

    private static long tick(double price) {
        return Math.round(price / 5) * 5;
    }

    /**
     * The real markets every exchange starts with (feed.defaults), so a brand-new server has NIFTY 50 for the options
     * desk and something real next to the practice shares. Tried every few minutes until each one is listed: the
     * price source may not answer at the first try. Once listed, a market stays (there is no removing one yet).
     */
    @Scheduled(initialDelayString = "${feed.defaults-first-try:20s}", fixedDelayString = "${feed.defaults-retry:5m}")
    void followDefaults() {
        if (defaults.isEmpty()) return;
        List<String> listed;
        try {
            listed = exchange.instruments().stream().map(Instrument::source).filter(java.util.Objects::nonNull).toList();
        } catch (RuntimeException e) {
            return; // the exchange isn't up yet: next time
        }
        for (String ticker : defaults) {
            if (listed.contains(ticker)) continue;
            try {
                add(ticker);
            } catch (RuntimeException e) {
                log.info("can't follow {} yet: {}", ticker, e.getMessage());
            }
        }
    }

    /** Tells us what is listed, e.g. after a restart. */
    void sync(Collection<Instrument> instruments) {
        for (Instrument i : instruments) {
            if (i.source() != null) bySymbol.computeIfAbsent(i.symbol(), s -> new Followed(i));
        }
    }

    /** Empty until we have heard from the source at least once: then nobody should quote a price. */
    Optional<Now> priceOf(String symbol) {
        return Optional.ofNullable(bySymbol.get(symbol)).map(f -> f.reference).map(r -> r.at(clock.instant(), replaySpeed));
    }

    List<Status> all() {
        return bySymbol.values().stream().filter(f -> f.reference != null).map(this::status).toList();
    }

    private Status status(Followed f) {
        Now now = f.reference.at(clock.instant(), replaySpeed);
        return new Status(f.instrument.symbol(), f.reference.name(), now.state(), now.price(), f.reference.previousClose(), now.at());
    }

    @Scheduled(fixedDelayString = "${feed.tick-ms:1000}")
    void refresh() {
        Instant now = clock.instant();
        for (Followed f : bySymbol.values()) {
            if (f.askAgain.isAfter(now)) continue;
            try {
                Reference fresh = source.look(f.instrument.source())
                        .orElseThrow(() -> new SourceUnavailable(f.instrument.source() + " has disappeared", null));
                remember(f, fresh);
                keepBandAround(f, fresh);
            } catch (RuntimeException e) {
                // Keep the last price, ask less and less often. Hammering a free service is how you get blocked.
                f.failures = Math.min(f.failures + 1, 6);
                f.askAgain = now.plus(pollOpen.multipliedBy(1L << f.failures));
                log.warn("no fresh price for {}: {}", f.instrument.symbol(), e.getMessage());
            }
        }
    }

    private void remember(Followed f, Reference r) {
        f.reference = r;
        f.failures = 0;
        Instant now = clock.instant();
        Instant next = now.plus(r.openAt(now) ? pollOpen : pollClosed);
        f.askAgain = !r.openAt(now) && r.opens().isAfter(now) && r.opens().isBefore(next) ? r.opens() : next;
    }

    /** An index drifts over the weeks. Before it gets near the edge of its price band, the band moves along. */
    private void keepBandAround(Followed f, Reference r) {
        double middle = (f.instrument.lower() + f.instrument.upper()) / 2.0;
        if (Math.abs(r.price() / middle - 1) < 0.08) return;
        Instrument moved = banded(f.instrument.symbol(), r);
        exchange.list(moved);
        Followed next = new Followed(moved);
        remember(next, r);
        bySymbol.put(moved.symbol(), next);
        log.info("moved the price band of {}", moved.symbol());
    }
}
