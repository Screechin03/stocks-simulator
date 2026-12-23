package com.stocks.order.api;

import com.stocks.order.config.ExchangeProperties;
import com.stocks.order.domain.Instrument;
import com.stocks.order.service.Instruments;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** What can be traded, and within which limits. Prices in paise. */
@RestController
public class InstrumentController {

    private final Instruments instruments;
    private final ExchangeProperties exchange;

    public InstrumentController(Instruments instruments, ExchangeProperties exchange) {
        this.instruments = instruments;
        this.exchange = exchange;
    }

    public record InstrumentResponse(String symbol, String name, String source, long lower, long upper, long tickSize) {
    }

    public record Listing(@NotBlank @Size(max = 80) String name, @NotBlank @Size(max = 32) String source,
                          @Positive long lower, @Positive long upper) {
    }

    /** Public. With a login it shows that trader's own copies of the practice shares instead of the shares themselves. */
    @GetMapping("/api/instruments")
    public List<InstrumentResponse> instruments(@AuthenticationPrincipal Jwt jwt) {
        return instruments.visibleTo(jwt == null ? null : jwt.getSubject()).stream()
                .map(i -> new InstrumentResponse(i.symbol(), i.name(), i.source(), i.lower(), i.upper(), exchange.tickSizePaise()))
                .toList();
    }

    /**
     * Adds an instrument, or moves its price band. Internal: the gateway has no route for it. And because "can't be
     * reached" is only one lock, there is a second one: only the listing agent's token is accepted.
     */
    @PutMapping("/api/instruments/{symbol}")
    public ResponseEntity<Void> list(@AuthenticationPrincipal Jwt jwt,
                                     @PathVariable @Pattern(regexp = "[A-Z0-9.]{1,16}") String symbol,
                                     @Valid @RequestBody Listing l) {
        if (!jwt.getSubject().equals(exchange.listingAgent())) {
            return ResponseEntity.status(403).build();
        }
        instruments.list(new Instrument(symbol, l.name(), l.source(), l.lower(), l.upper()));
        return ResponseEntity.noContent().build();
    }
}
