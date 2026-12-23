package com.stocks.strategy.api;

import com.stocks.contracts.Personal;
import com.stocks.strategy.Backtest;
import com.stocks.strategy.Backtest.Result;
import com.stocks.strategy.Backtest.Round;
import com.stocks.strategy.Bar;
import com.stocks.strategy.Landscape;
import com.stocks.strategy.Rule;
import com.stocks.strategy.Rule.BadRule;
import com.stocks.strategy.live.Exchange;
import com.stocks.strategy.past.PastPrices;
import com.stocks.strategy.past.PastPrices.NoPrices;
import com.stocks.strategy.past.PastPrices.Period;
import com.stocks.strategy.past.Tickers;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * Nothing is stored here, every answer is computed from the question. POST and not GET, because the question has a body.
 */
@RestController
@RequestMapping("/api/backtests")
class BacktestController {

    private static final long LEAST = 10_000_00;     // ₹10,000
    private static final long MOST = 1_00_00_000_00L; // ₹1 crore: more would empty the order book of the backtest

    private final PastPrices past;
    private final Exchange exchange;
    private final Tickers tickers;

    BacktestController(PastPrices past, Exchange exchange, Tickers tickers) {
        this.past = past;
        this.exchange = exchange;
        this.tickers = tickers;
    }

    record BacktestRequest(@NotBlank String symbol, @NotNull Period period, @NotNull Rule rule,
                           @Min(LEAST) @Max(MOST) long budgetPaise) {
    }

    record LandscapeRequest(@NotBlank String symbol, @NotNull Period period, @NotNull Landscape.Kind rule,
                            @Min(LEAST) @Max(MOST) long budgetPaise) {
    }

    /** Arrays instead of 1,200 objects with the same five names: a third of the size. */
    record Course(long[] time, long[] price, long[] worth, long[] held) {
    }

    /** @param from seconds since 1970. @param gain of the rule, as a fraction. @param heldGain of doing nothing */
    record Part(long from, long to, double gain, double heldGain) {
    }

    /** @param parts the first 70% of the time, then the rest: did it also work when it was no longer "the past"? */
    record BacktestView(Course course, List<Round> rounds, double gain, double heldGain, double worst, long costsPaise,
                        List<Part> parts) {
    }

    @PostMapping
    BacktestView run(@Valid @RequestBody BacktestRequest r) {
        r.rule().check();
        List<Bar> bars = bars(r.symbol(), r.period());
        long budget = r.budgetPaise();
        Result result = Backtest.run(r.rule(), bars, budget);
        int split = bars.size() * 7 / 10;
        int end = bars.size() - 1;
        long[] worth = result.worth();
        long[] held = result.held();
        return new BacktestView(
                new Course(bars.stream().mapToLong(Bar::time).toArray(), bars.stream().mapToLong(Bar::close).toArray(), worth, held),
                result.rounds(), result.gain(budget), result.heldGain(budget), result.worst(), result.costs(),
                List.of(new Part(bars.getFirst().time(), bars.get(split).time(), grew(budget, worth[split]), grew(budget, held[split])),
                        new Part(bars.get(split).time(), bars.get(end).time(), grew(worth[split], worth[end]), grew(held[split], held[end]))));
    }

    @PostMapping("/landscape")
    Landscape.View landscape(@Valid @RequestBody LandscapeRequest r) {
        return Landscape.of(r.rule(), bars(r.symbol(), r.period()), r.budgetPaise());
    }

    private List<Bar> bars(String symbol, Period period) {
        Exchange.Listed listed = exchange.find(symbol).orElseThrow(() -> new BadRule("There is no market called " + symbol + "."));
        // Your copy of TCS has the real TCS's past: the copy is new, the company isn't.
        String share = Personal.base(listed.symbol());
        String ticker = listed.source() != null ? listed.source() : tickers.tickers().get(share);
        List<Bar> bars = ticker == null ? List.of() : past.of(ticker, period);
        if (bars.size() < 30) throw new NoPrices("There are no past prices for " + share + ".", null);
        return bars;
    }

    private static double grew(long from, long to) {
        return (double) to / from - 1;
    }
}
