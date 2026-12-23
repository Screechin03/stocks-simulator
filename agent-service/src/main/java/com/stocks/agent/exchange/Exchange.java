package com.stocks.agent.exchange;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * The exchange as an agent sees it: the same public API a browser uses, through the gateway, with the user's own
 * token. So an agent is held to the user's rights and the gateway's rate limits, and every action it takes is
 * logged like any other request. It cannot reach the ledger's private endpoints, because the gateway has no route.
 */
@Component
public class Exchange {

    private final RestClient http;

    public Exchange(RestClient.Builder builder, @Value("${agents.gateway}") String gateway) {
        this.http = builder.baseUrl(gateway).build(); // timeouts: spring.http.clients.* in application.yml
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Instrument(String symbol, String name, String source) {
        /** Our own shares have no outside source: only those can be steered. */
        public boolean ours() {
            return source == null;
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Candle(long time, long open, long high, long low, long close, long volume) {
    }

    public record Dials(double volatility, double trendPerMinute, double liquidity, double spread, double activity) {
        public static final Dials NORMAL = new Dials(1, 0, 1, 1, 1);
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Settings(String symbol, long target, boolean follows, Dials dials) {
    }

    public record Economy(double rate, double fear) {
        public static final Economy NORMAL = new Economy(0.065, 1);
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Course(long[] time, long[] price, long[] worth, long[] held) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Part(long from, long to, double gain, double heldGain) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Round(long boughtAt, long buyPrice, long shares, Long soldAt, Long sellPrice, Long gain) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Backtest(Course course, List<Round> rounds, double gain, double heldGain, double worst, long costsPaise,
                           List<Part> parts) {
    }

    /** Without a login: the shared markets and the practice shares themselves. */
    public List<Instrument> instruments() {
        return http.get().uri("/api/instruments").retrieve().body(new ParameterizedTypeReference<>() {});
    }

    /** With the learner's login: the shared markets and THEIR copies of the practice shares (TCS~K3F9A2X). */
    public List<Instrument> instruments(String token) {
        return http.get().uri("/api/instruments").headers(h -> h.setBearerAuth(token)).retrieve().body(new ParameterizedTypeReference<>() {});
    }

    public List<Candle> candles(String symbol, int seconds, int limit) {
        return http.get().uri("/api/market/{s}/candles?seconds={sec}&limit={l}", symbol, seconds, limit)
                .retrieve().body(new ParameterizedTypeReference<>() {});
    }

    /** @param rule e.g. {"type":"CROSSOVER","fast":10,"slow":50} */
    public Backtest backtest(String token, String symbol, String period, Map<String, Object> rule, long budgetPaise) {
        return http.post().uri("/api/backtests").headers(h -> h.setBearerAuth(token))
                .body(Map.of("symbol", symbol, "period", period, "rule", rule, "budgetPaise", budgetPaise))
                .retrieve().body(Backtest.class);
    }

    public Settings dials(String token, String symbol) {
        return http.get().uri("/api/sandbox/{s}/dials", symbol).headers(h -> h.setBearerAuth(token)).retrieve().body(Settings.class);
    }

    public Settings setDials(String token, String symbol, Dials dials) {
        return http.put().uri("/api/sandbox/{s}/dials", symbol).headers(h -> h.setBearerAuth(token)).body(dials)
                .retrieve().body(Settings.class);
    }

    public Settings shock(String token, String symbol, double percent) {
        return http.post().uri("/api/sandbox/{s}/shock", symbol).headers(h -> h.setBearerAuth(token))
                .body(Map.of("percent", percent)).retrieve().body(Settings.class);
    }

    public Economy economy(String token) {
        return http.get().uri("/api/options/economy").headers(h -> h.setBearerAuth(token)).retrieve().body(Economy.class);
    }

    public Economy setEconomy(String token, Economy economy) {
        return http.put().uri("/api/options/economy").headers(h -> h.setBearerAuth(token)).body(economy)
                .retrieve().body(Economy.class);
    }

    // What a learner did, for checking skills. The same lists the Analytics page reads, with the learner's token.

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Order(long id, String symbol, String side, String purpose, String type, long quantity, long filledQuantity,
                        String status, Instant createdAt) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Trade(long orderId, String symbol, String side, long quantity, long pricePaise, Instant at) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record TradePage(List<Trade> trades, String next) {
    }

    /** lower, upper: prices in rupees, either may be missing. forced: set by the exchange, not by the learner. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Trigger(long id, String symbol, String side, Double lower, Double upper, boolean forced, String status, Instant updatedAt) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Deal(String contract, String side, long quantity, String status, Instant createdAt) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record MyOptions(List<Deal> deals) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Strategy(long id, String symbol, String status, Instant createdAt) {
    }

    /** The newest 50 orders: the order service keeps no longer list per trader. */
    public List<Order> orders(String token) {
        return http.get().uri("/api/orders").headers(h -> h.setBearerAuth(token)).retrieve().body(new ParameterizedTypeReference<>() {});
    }

    /** One page of trades, newest first; `before` is the previous page's `next`. */
    public TradePage trades(String token, String before, int limit) {
        return http.get().uri(b -> {
            b.path("/api/history/trades").queryParam("limit", limit);
            if (before != null) b.queryParam("before", before);
            return b.build();
        }).headers(h -> h.setBearerAuth(token)).retrieve().body(TradePage.class);
    }

    public List<Trigger> triggers(String token) {
        return http.get().uri("/api/triggers").headers(h -> h.setBearerAuth(token)).retrieve().body(new ParameterizedTypeReference<>() {});
    }

    public MyOptions myOptions(String token) {
        return http.get().uri("/api/options/mine").headers(h -> h.setBearerAuth(token)).retrieve().body(MyOptions.class);
    }

    public List<Strategy> strategies(String token) {
        return http.get().uri("/api/strategies").headers(h -> h.setBearerAuth(token)).retrieve().body(new ParameterizedTypeReference<>() {});
    }
}
