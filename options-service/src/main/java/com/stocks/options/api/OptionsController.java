package com.stocks.options.api;

import com.stocks.options.deals.Deal;
import com.stocks.options.deals.Deal.Side;
import com.stocks.options.deals.Deal.Status;
import com.stocks.options.deals.Desk;
import com.stocks.options.deals.Holdings;
import com.stocks.options.market.Calendar;
import com.stocks.options.market.Calendar.Expiry;
import com.stocks.options.market.Contract;
import com.stocks.options.market.Dealer;
import com.stocks.options.market.Economy;
import com.stocks.options.market.Dealer.Quote;
import com.stocks.options.market.Spot;
import com.stocks.options.market.Underlyings;
import com.stocks.options.pricing.BlackScholes;
import com.stocks.options.pricing.BlackScholes.Kind;
import com.stocks.options.pricing.Surface;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.stream.IntStream;

/** Amounts in paise, per unit of the underlying. One unit = one point of the index (no lot sizes here). */
@RestController
@RequestMapping("/api/options")
class OptionsController {

    /**
     * Everything on offer, priced now. calls[e][k] is the call that expires at expiries[e] with strike strikes[k].
     *
     * @param synthetic the volatility is made up (see Surface), not taken from a real market
     */
    record Board(String underlying, long spotPaise, double rate, long closesBeforeSeconds, boolean synthetic,
                 List<Expiry> expiries, List<Long> strikes, List<List<Quote>> calls, List<List<Quote>> puts) {
    }

    /** What one unit would be worth at each price (columns) and moment (rows) until expiry. The last row is expiry. */
    record Scenarios(String contract, long spotPaise, List<Long> prices, List<Instant> times, List<List<Long>> values) {
    }

    record NewDeal(@NotBlank @Size(max = 64) String requestId, @NotBlank @Size(max = 40) String contract, @NotNull Side side,
                   long quantity, @PositiveOrZero long seenPaise) {
    }

    private static final int PRICES = 25;
    private static final double RANGE = 0.08;
    private static final int TIMES = 9;

    private final Desk desk;
    private final Holdings holdings;
    private final Spot spot;
    private final Underlyings underlyings;
    private final Clock clock;

    private final Economy economy;

    OptionsController(Desk desk, Holdings holdings, Spot spot, Underlyings underlyings, Clock clock, Economy economy) {
        this.economy = economy;
        this.desk = desk;
        this.holdings = holdings;
        this.spot = spot;
        this.underlyings = underlyings;
        this.clock = clock;
    }

    @GetMapping("/board")
    Board board(@AuthenticationPrincipal Jwt jwt, @RequestParam(defaultValue = "NIFTY50") String underlying) {
        if (!underlyings.has(underlying)) throw new Desk.Bad("there are no options on " + underlying);
        long price = spot.last(underlying).orElseThrow(() -> new Desk.NoPrice(underlying));
        Instant now = clock.instant();
        List<Expiry> expiries = Calendar.expiries(now);
        List<Long> strikes = Calendar.strikes(price, underlyings.step(underlying));
        Economy.Conditions conditions = economy.now(jwt.getSubject());
        return new Board(underlying, price, conditions.rate(), Desk.CLOSES_BEFORE.toSeconds(), true, expiries, strikes,
                grid(underlying, Kind.CALL, expiries, strikes, price, now, conditions), grid(underlying, Kind.PUT, expiries, strikes, price, now, conditions));
    }

    private static List<List<Quote>> grid(String underlying, Kind kind, List<Expiry> expiries, List<Long> strikes, long price, Instant now,
                                          Economy.Conditions conditions) {
        return expiries.stream().map(e -> strikes.stream()
                .map(k -> Dealer.quote(new Contract(underlying, e.at(), k, kind), price, now, conditions)).toList()).toList();
    }

    @GetMapping("/economy")
    Economy.Conditions economy(@AuthenticationPrincipal Jwt jwt) {
        return economy.now(jwt.getSubject());
    }

    /** Yours alone. Prices on your board change at once; deals already made keep their price. */
    @PutMapping("/economy")
    Economy.Conditions setEconomy(@AuthenticationPrincipal Jwt jwt, @RequestBody Settings settings) {
        return economy.set(jwt.getSubject(), new Economy.Conditions(settings.rate(), settings.fear())); // checked here: see ApiExceptionHandler
    }

    /** Plain numbers: checking them while reading the body would only produce a vague "failed to read request". */
    record Settings(double rate, double fear) {
    }

    @GetMapping("/quote")
    Quote quote(@AuthenticationPrincipal Jwt jwt, @RequestParam String contract) {
        return desk.quote(jwt.getSubject(), desk.contract(contract));
    }

    @GetMapping("/scenarios")
    Scenarios scenarios(@AuthenticationPrincipal Jwt jwt, @RequestParam String contract) {
        Contract c = desk.contract(contract);
        long price = spot.last(c.underlying()).orElseThrow(() -> new Desk.NoPrice(c.underlying()));
        Instant now = clock.instant();
        List<Long> prices = IntStream.range(0, PRICES)
                .mapToObj(i -> Math.round(price * (1 - RANGE + 2 * RANGE * i / (PRICES - 1)) / 5) * 5).toList();
        Duration left = Duration.between(now, c.expiry());
        List<Instant> times = IntStream.range(0, TIMES)
                .mapToObj(i -> left.isNegative() ? c.expiry() : now.plus(left.multipliedBy(i).dividedBy(TIMES - 1))).toList();
        Economy.Conditions economy = this.economy.now(jwt.getSubject());
        List<List<Long>> values = times.stream().map(t -> {
            double years = Dealer.years(t, c.expiry());
            return prices.stream().map(s -> Math.round(BlackScholes.price(c.kind(), s, c.strikePaise(), years, economy.rate(),
                    Surface.vol(s, c.strikePaise(), years, economy.fear())))).toList();
        }).toList();
        return new Scenarios(c.name(), price, prices, times, values);
    }

    /** 200 = done, 202 = the ledger hasn't answered yet (it will be finished), 422 = refused. Safe to send again. */
    @PostMapping("/deals")
    ResponseEntity<?> deal(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody NewDeal d) {
        Deal deal = desk.trade(jwt.getSubject(), new Desk.Request(d.requestId(), d.contract(), d.side(), d.quantity(), d.seenPaise()));
        if (deal.status() == Status.REFUSED) {
            ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.UNPROCESSABLE_CONTENT, capital(deal.reason()));
            problem.setProperty("deal", deal);
            return ResponseEntity.unprocessableContent().body(problem);
        }
        return ResponseEntity.status(deal.status() == Status.DONE ? HttpStatus.OK : HttpStatus.ACCEPTED).body(deal);
    }

    @GetMapping("/mine")
    Holdings.Mine mine(@AuthenticationPrincipal Jwt jwt) {
        return holdings.of(jwt.getSubject());
    }

    static String capital(String s) {
        return s == null || s.isEmpty() ? s : Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }
}
