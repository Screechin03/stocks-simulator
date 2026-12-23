package com.stocks.strategy.api;

import com.stocks.contracts.Personal;
import com.stocks.strategy.Rule;
import com.stocks.strategy.Rule.BadRule;
import com.stocks.strategy.live.Exchange;
import com.stocks.strategy.live.LiveStore;
import com.stocks.strategy.live.LiveStrategy;
import com.stocks.strategy.live.LiveStrategy.Decision;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Set;

@RestController
@RequestMapping("/api/strategies")
class LiveController {

    private static final int MAX_RUNNING = 5;
    private static final Set<Integer> LENGTHS = Set.of(5, 30, 120);

    private final LiveStore store;
    private final Exchange exchange;
    private final Clock clock;

    LiveController(LiveStore store, Exchange exchange, Clock clock) {
        this.store = store;
        this.exchange = exchange;
        this.clock = clock;
    }

    record StartRequest(@NotBlank String symbol, @NotNull Rule rule, int seconds,
                        @Min(10_000_00) @Max(1_00_00_000_00L) long budgetPaise) {
    }

    record View(long id, String symbol, Rule rule, int seconds, long budgetPaise, long cashPaise, long quantity,
                LiveStrategy.Status status, String reason, Instant createdAt, List<Decision> decisions) {
    }

    @GetMapping
    List<View> mine(@AuthenticationPrincipal Jwt jwt) {
        return store.of(jwt.getSubject()).stream().map(this::view).toList();
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    View start(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody StartRequest r) {
        r.rule().check();
        if (!LENGTHS.contains(r.seconds())) throw new BadRule("a bar must last 5, 30 or 120 seconds");
        String symbol = exchange.find(r.symbol())
                .filter(l -> Personal.mayTrade(jwt.getSubject(), l.symbol())) // someone else's copy doesn't exist for you
                .orElseThrow(() -> new BadRule("There is no market called " + Personal.base(r.symbol()) + ".")).symbol();
        if (store.countRunning(jwt.getSubject()) >= MAX_RUNNING) {
            throw new BadRule("At most " + MAX_RUNNING + " can run at the same time. Stop one first.");
        }
        long id = store.create(jwt.getSubject(), symbol, r.rule(), r.seconds(), r.budgetPaise(), clock.instant());
        return view(store.find(id).orElseThrow());
    }

    /** The shares it holds stay with the trader. Selling them without being asked would be a surprise. */
    @DeleteMapping("/{id}")
    ResponseEntity<Void> stop(@AuthenticationPrincipal Jwt jwt, @PathVariable long id) {
        boolean stopped = store.stop(jwt.getSubject(), id, clock.instant());
        return ResponseEntity.status(stopped ? HttpStatus.NO_CONTENT : HttpStatus.NOT_FOUND).build();
    }

    private View view(LiveStrategy s) {
        return new View(s.id(), s.symbol(), s.rule(), s.seconds(), s.budget(), s.cash(), s.quantity(), s.status(),
                s.reason(), s.createdAt(), store.decisions(s.id()));
    }
}
