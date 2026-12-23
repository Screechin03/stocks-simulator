package com.stocks.simulator;

import com.stocks.simulator.MarketSimulator.Market;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.stocks.contracts.Personal;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;

import java.util.List;
import java.util.Optional;

/**
 * "Drag the price": changes what the market maker believes, nothing else. The price then moves because of real orders
 * and real trades in the engine, and it takes every player's resting orders on the way with it.
 *
 * Each trader steers only their own copies of the house stocks (see Personal). Someone else's copy answers 404, the
 * same as a market that doesn't exist; real markets can be read by all and steered by nobody.
 */
@RestController
@RequestMapping("/api/sandbox")
class SandboxController {

    private final MarketSimulator simulator;

    SandboxController(MarketSimulator simulator) {
        this.simulator = simulator;
    }

    /** Prices in paise. */
    record Target(String symbol, long price) {
    }

    record Push(long price) {
    }

    /** @param tag what the trader's copies end with, so the web app can show TCS~K3F9A2X as TCS */
    record Mine(String tag, List<String> symbols) {
    }

    /** Opens (or keeps open) the caller's own markets. The web app calls it on start and every few minutes. */
    @PostMapping("/mine")
    Mine mine(@AuthenticationPrincipal Jwt jwt) {
        return new Mine(Personal.tag(jwt.getSubject()), simulator.open(jwt.getSubject()));
    }

    /** A shared market, or the caller's own copy. Never someone else's. */
    private Optional<Market> visible(Jwt jwt, String symbol) {
        simulator.touch(jwt.getSubject());
        return simulator.find(symbol).filter(m -> m.owner() == null || m.owner().equals(jwt.getSubject()));
    }

    /** follows = a real market: its dials can't be changed. */
    record Settings(String symbol, long target, boolean follows, Dials dials) {
    }

    record Shock(double percent) {
    }

    @GetMapping("/{symbol}/dials")
    ResponseEntity<Settings> dials(@AuthenticationPrincipal Jwt jwt, @PathVariable String symbol) {
        return ResponseEntity.of(visible(jwt, symbol).map(SandboxController::settings));
    }

    /** Shared by everyone who plays, like the price. */
    @PutMapping("/{symbol}/dials")
    ResponseEntity<?> setDials(@AuthenticationPrincipal Jwt jwt, @PathVariable String symbol, @RequestBody Dials dials) {
        return change(jwt, symbol, m -> m.fair().setDials(dials));
    }

    /** -20 to 20 percent at once. */
    @PostMapping("/{symbol}/shock")
    ResponseEntity<?> shock(@AuthenticationPrincipal Jwt jwt, @PathVariable String symbol, @RequestBody Shock shock) {
        if (!(Math.abs(shock.percent()) <= 20) || shock.percent() == 0) {
            return ResponseEntity.badRequest().body(ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST,
                    "A shock is between -20 and 20 percent, and not 0."));
        }
        return change(jwt, symbol, m -> m.fair().jump(shock.percent() / 100));
    }

    /** Only your own copy changes. A shared practice share would change for everyone, so it can't be steered either. */
    private ResponseEntity<?> change(Jwt jwt, String symbol, java.util.function.Consumer<Market> change) {
        Optional<Market> market = visible(jwt, symbol);
        if (market.filter(m -> m.fair().follows()).isPresent()) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT,
                    symbol + " follows the real market. Its behaviour comes from there."));
        }
        if (market.filter(m -> m.owner() == null).isPresent()) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT,
                    symbol + " is shared. Change your own copy of it instead."));
        }
        return ResponseEntity.of(market.map(m -> {
            change.accept(m);
            return settings(m);
        }));
    }

    private static Settings settings(Market m) {
        return new Settings(m.instrument().symbol(), m.fair().target(), m.fair().follows(), m.fair().dials());
    }

    /** Dials out of range. Jackson wraps the record's own exception, so look for it among the causes. */
    @ExceptionHandler({IllegalArgumentException.class, HttpMessageNotReadableException.class})
    ResponseEntity<ProblemDetail> outOfRange(Exception e) {
        Throwable cause = e;
        while (!(cause instanceof IllegalArgumentException) && cause.getCause() != null) cause = cause.getCause();
        String detail = cause instanceof IllegalArgumentException ? cause.getMessage() : "That is not a setting I understand.";
        return ResponseEntity.badRequest().body(ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, detail));
    }

    @GetMapping
    List<Target> targets(@AuthenticationPrincipal Jwt jwt) {
        simulator.touch(jwt.getSubject());
        // The real markets and your copies. Not the practice shares themselves: the web app shows your copy as TCS.
        return simulator.all().stream().filter(m -> m.owner() == null ? m.fair().follows() : m.owner().equals(jwt.getSubject()))
                .map(SandboxController::view).toList();
    }

    @PostMapping("/{symbol}")
    ResponseEntity<?> push(@AuthenticationPrincipal Jwt jwt, @PathVariable String symbol, @RequestBody Push push) {
        ResponseEntity<?> changed = change(jwt, symbol, m -> m.fair().setTarget(push.price()));
        return changed.getStatusCode().is2xxSuccessful() ? ResponseEntity.of(simulator.find(symbol).map(SandboxController::view)) : changed;
    }

    private static Target view(Market m) {
        return new Target(m.instrument().symbol(), m.fair().target());
    }
}
