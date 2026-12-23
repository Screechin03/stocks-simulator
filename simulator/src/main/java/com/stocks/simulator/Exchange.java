package com.stocks.simulator;

import com.stocks.simulator.Ladder.Quote;
import com.stocks.simulator.Ladder.Resting;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;

import java.math.BigDecimal;
import java.net.http.HttpClient;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The bots' view of the exchange: the same public order API the web app uses, with a normal login. They have no
 * back door into the engine. The only privilege is that their starting balance is deposited through the ledger's
 * internal API.
 */
@Component
class Exchange {

    /** @param source the real index or share it follows, null for the house stocks whose price is made here */
    record Instrument(String symbol, String name, String source, long lower, long upper, long tickSize) {
    }

    private record Token(String accessToken, Instant expiresAt) {
    }

    private record OrderView(long id, String side, BigDecimal price, long quantity, long filledQuantity,
                             String status) {
    }

    private record BalanceView(String asset, long available, long held) {
    }

    private final SimulatorProperties properties;
    private final RestClient auth;
    private final RestClient orders;
    private final RestClient ledger;
    private final Map<String, Token> tokens = new ConcurrentHashMap<>();

    Exchange(SimulatorProperties properties, RestClient.Builder builder) {
        this.properties = properties;
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build());
        factory.setReadTimeout(Duration.ofSeconds(5));
        this.auth = builder.clone().requestFactory(factory).baseUrl(properties.authUrl()).build();
        this.orders = builder.clone().requestFactory(factory).baseUrl(properties.ordersUrl()).build();
        this.ledger = builder.clone().requestFactory(factory).baseUrl(properties.ledgerUrl()).build();
    }

    List<Instrument> instruments() {
        return orders.get().uri("/api/instruments").retrieve().body(new ParameterizedTypeReference<>() {
        });
    }

    /** Adds an instrument or moves its band. PUT: repeating it is harmless. */
    void list(Instrument i) {
        orders.put().uri("/api/instruments/{s}", i.symbol()).header("Authorization", bearer("bot-maker"))
                .body(Map.of("name", i.name(), "source", i.source(), "lower", i.lower(), "upper", i.upper()))
                .retrieve().toBodilessEntity();
    }

    /** The reference makes this safe to repeat on every start: the money arrives once. */
    void seed(String bot, String asset, long amount) {
        ledger.post().uri("/api/accounts/{bot}/deposits", bot)
                .body(Map.of("asset", asset, "amount", amount, "reference", "seed:" + bot + ":" + asset))
                .retrieve().toBodilessEntity();
    }

    /** asset → available + held */
    Map<String, Long> holdings(String bot) {
        List<BalanceView> balances = ledger.get().uri("/api/accounts/{bot}", bot).retrieve()
                .body(new ParameterizedTypeReference<>() {
                });
        Map<String, Long> result = new ConcurrentHashMap<>();
        balances.forEach(b -> result.put(b.asset(), b.available() + b.held()));
        return result;
    }

    List<Resting> resting(String bot, String symbol) {
        List<OrderView> active = orders.get().uri("/api/orders?activeIn={s}", symbol)
                .header("Authorization", bearer(bot)).retrieve().body(new ParameterizedTypeReference<>() {
                });
        return active.stream().filter(o -> o.price() != null)
                .map(o -> new Resting(o.id(), o.side(), o.price().movePointRight(2).longValueExact(),
                        o.quantity() - o.filledQuantity(), o.status().equals("PENDING_NEW")))
                .toList();
    }

    void placeLimit(String bot, String symbol, Quote q) {
        place(bot, Map.of("symbol", symbol, "side", q.side(), "type", "LIMIT",
                "price", BigDecimal.valueOf(q.price(), 2), "quantity", q.quantity()));
    }

    void placeMarket(String bot, String symbol, String side, long quantity) {
        place(bot, Map.of("symbol", symbol, "side", side, "type", "MARKET", "quantity", quantity));
    }

    private void place(String bot, Map<String, Object> body) {
        orders.post().uri("/api/orders").header("Authorization", bearer(bot)).body(body).retrieve().toBodilessEntity();
    }

    void cancel(String bot, long orderId) {
        try {
            orders.delete().uri("/api/orders/{id}", orderId).header("Authorization", bearer(bot))
                    .retrieve().toBodilessEntity();
        } catch (HttpClientErrorException.Conflict alreadyDone) {
            // it filled while we were deciding; the next tick sees the new situation
        }
    }

    private String bearer(String bot) {
        Token token = tokens.compute(bot, (name, current) ->
                current != null && current.expiresAt().isAfter(Instant.now().plusSeconds(60)) ? current : login(name));
        return "Bearer " + token.accessToken();
    }

    private Token login(String bot) {
        if (properties.botPassword() == null || properties.botPassword().isBlank()) {
            throw new IllegalStateException("BOT_PASSWORD is not set, so the bots can't log in. Start the exchange with ./dev.sh, which sets it.");
        }
        return auth.post().uri("/auth/login").body(Map.of("username", bot, "password", properties.botPassword()))
                .retrieve().body(Token.class);
    }
}
