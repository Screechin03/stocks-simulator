package com.stocks.strategy.live;

import com.stocks.contracts.Personal;
import java.util.Locale;
import com.stocks.engine.Side;
import com.stocks.strategy.Bar;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ProblemDetail;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;

import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** The other services over HTTP. Every call has a timeout, so a hanging service can't stop the runner for good. */
@Component
class HttpExchange implements Exchange {

    private static final Set<String> STILL_TRADING = Set.of("PENDING_NEW", "OPEN", "PARTIALLY_FILLED");

    private record Order(long id, String status, long filledQuantity) {
    }

    private final RestClient orders;
    private final RestClient ledger;
    private final RestClient market;
    private final Clock clock;

    HttpExchange(RestClient.Builder builder, Clock clock, @Value("${exchange.orders}") String orders,
                 @Value("${exchange.ledger}") String ledger, @Value("${exchange.market}") String market) {
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build());
        factory.setReadTimeout(Duration.ofSeconds(4)); // longer than order-service waits for the ledger
        this.orders = builder.clone().requestFactory(factory).baseUrl(orders).build();
        this.ledger = builder.clone().requestFactory(factory).baseUrl(ledger).build();
        this.market = builder.clone().requestFactory(factory).baseUrl(market).build();
        this.clock = clock;
    }

    @Override
    public Optional<Listed> find(String symbol) {
        String wanted = symbol.trim().toUpperCase(Locale.ROOT);
        // A trader's copy of a practice share (TCS~K3F9A2X) is the share's market under another name. See Personal.
        String looked = Personal.wellFormed(wanted) ? Personal.base(wanted) : wanted;
        return Arrays.stream(orders.get().uri("/api/instruments").retrieve().body(Listed[].class))
                .filter(l -> l.symbol().equals(looked))
                .filter(l -> looked.equals(wanted) || l.source() == null) // only house stocks have copies
                .map(l -> new Listed(wanted, l.source())).findFirst();
    }

    @Override
    public List<Bar> closedBars(String symbol, int seconds, int limit) {
        Bar[] bars;
        try {
            bars = market.get().uri("/api/market/{s}/candles?seconds={n}&limit={l}", symbol, seconds, limit + 1)
                    .retrieve().body(Bar[].class);
        } catch (HttpClientErrorException.NotFound nothingTradedYet) {
            return List.of();
        }
        long now = clock.instant().getEpochSecond();
        return Arrays.stream(bars).filter(b -> b.time() + seconds <= now).toList();
    }

    @Override
    public long order(String requestId, String trader, String symbol, Side side, long quantity) {
        try {
            return orders.post().uri("/internal/orders")
                    .body(Map.of("requestId", requestId, "trader", trader, "symbol", symbol, "side", side, "quantity", quantity))
                    .retrieve().body(Order.class).id();
        } catch (HttpClientErrorException.BadRequest e) {
            ProblemDetail problem = e.getResponseBodyAs(ProblemDetail.class);
            throw new Refused(problem == null || problem.getDetail() == null ? "the order was refused" : problem.getDetail());
        }
    }

    @Override
    public Optional<Filled> outcome(String trader, long orderId) {
        Order order = orders.get().uri("/internal/orders/{trader}/{id}", trader, orderId).retrieve().body(Order.class);
        if (STILL_TRADING.contains(order.status())) return Optional.empty();
        if (order.filledQuantity() == 0) return Optional.of(new Filled(0, 0));
        Filled booked = ledger.get().uri("/api/accounts/{trader}/orders/{id}/filled", trader, orderId).retrieve().body(Filled.class);
        // Two services learn about a trade independently of each other, so one of them is always a moment behind.
        return booked.quantity() < order.filledQuantity() ? Optional.empty() : Optional.of(booked);
    }
}
