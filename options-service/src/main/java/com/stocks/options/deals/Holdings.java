package com.stocks.options.deals;

import com.stocks.options.deals.Deal.Side;
import com.stocks.options.deals.DealStore.Settlement;
import com.stocks.options.market.Contract;
import com.stocks.options.market.Dealer;
import com.stocks.options.market.Economy;
import com.stocks.options.market.Spot;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.function.Function;
import java.util.stream.Collectors;

/** A trader's options, worked out from their finished deals: how many, what they cost, what they are worth now. */
@Service
public class Holdings {

    /** OPEN: can be traded. CLOSED: the last minute, waiting for expiry. EXPIRED: waiting to be paid out. PAID: done. */
    public enum State { OPEN, CLOSED, EXPIRED, PAID }

    /**
     * @param costPaise  what the units still held cost, in total (average price, like shares)
     * @param valuePaise what they are worth: the dealer's buying price now, or the payout. null if unknown right now.
     */
    public record Position(String contract, long quantity, long costPaise, Instant expiry, State state, Long valuePaise,
                           Long settlePaise) {
    }

    public record Mine(List<Position> positions, List<Deal> deals) {
    }

    /** Paid-out positions stay in the list this long, so that you can see what happened. */
    private static final Duration SHOW_PAID = Duration.ofDays(2);

    private final DealStore store;
    private final Spot spot;
    private final Clock clock;

    private final Economy economy;

    public Holdings(DealStore store, Spot spot, Clock clock, Economy economy) {
        this.economy = economy;
        this.store = store;
        this.spot = spot;
        this.clock = clock;
    }

    public Mine of(String trader) {
        Instant now = clock.instant();
        Map<String, long[]> held = new LinkedHashMap<>(); // contract -> {quantity, cost}
        for (Deal d : store.doneBy(trader)) {
            long[] h = held.computeIfAbsent(d.contract(), c -> new long[2]);
            if (d.side() == Side.BUY) {
                h[0] += d.quantity();
                h[1] += d.valuePaise();
            } else {
                h[1] -= h[0] == 0 ? 0 : Math.round((double) h[1] * d.quantity() / h[0]);
                h[0] -= d.quantity();
            }
        }
        held.values().removeIf(h -> h[0] <= 0);
        Map<String, Settlement> settled = store.settlements(List.copyOf(held.keySet())).stream()
                .collect(Collectors.toMap(Settlement::contract, Function.identity()));

        List<Position> positions = new ArrayList<>();
        held.forEach((name, h) -> {
            Contract c = Contract.parse(name);
            Settlement s = settled.get(name);
            if (s != null && s.paidAt() != null) {
                if (s.paidAt().isAfter(now.minus(SHOW_PAID))) {
                    positions.add(new Position(name, h[0], h[1], c.expiry(), State.PAID, h[0] * s.payoutPaise(), s.spotPaise()));
                }
                return;
            }
            if (!now.isBefore(c.expiry())) {
                Long value = s == null ? null : h[0] * s.payoutPaise();
                positions.add(new Position(name, h[0], h[1], c.expiry(), State.EXPIRED, value, s == null ? null : s.spotPaise()));
                return;
            }
            OptionalLong underlying = spot.last(c.underlying());
            Long value = underlying.isEmpty() ? null : h[0] * Dealer.quote(c, underlying.getAsLong(), now, economy.now(trader)).bid();
            State state = now.isBefore(c.expiry().minus(Desk.CLOSES_BEFORE)) ? State.OPEN : State.CLOSED;
            positions.add(new Position(name, h[0], h[1], c.expiry(), state, value, null));
        });
        positions.sort((a, b) -> a.expiry().compareTo(b.expiry()));
        return new Mine(positions, store.latestBy(trader, 20));
    }
}
