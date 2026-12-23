package com.stocks.gateway;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.junit.jupiter.api.Assertions.*;

/** The real gateway in front of a fake upstream that echoes "<path> <authorization header>". */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class GatewayTest {

    private static final HttpServer UPSTREAM = startUpstream();

    @DynamicPropertySource
    static void routes(DynamicPropertyRegistry registry) {
        for (String r : new String[]{"auth", "orders", "ledger", "market", "simulator", "history", "strategies", "options", "agents"}) {
            registry.add("routes." + r, () -> "http://localhost:" + UPSTREAM.getAddress().getPort());
        }
    }

    /** Accepts tokens of the form "token-<name>", so the test needs no real keys. */
    @TestConfiguration
    static class FakeTokens {
        @Bean
        JwtDecoder jwtDecoder() {
            return token -> {
                if (!token.startsWith("token-")) throw new BadJwtException("bad signature");
                return Jwt.withTokenValue(token).header("alg", "none").subject(token.substring(6)).build();
            };
        }
    }

    @LocalServerPort int port;
    private final HttpClient http = HttpClient.newHttpClient();

    private static HttpServer startUpstream() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
            server.createContext("/", exchange -> {
                byte[] body = (exchange.getRequestURI() + " " + exchange.getRequestHeaders().getFirst("Authorization"))
                        .getBytes();
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
                exchange.close();
            });
            server.start();
            return server;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @AfterAll
    static void stop() {
        UPSTREAM.stop(0);
    }

    private HttpResponse<String> get(String path, String token) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path));
        if (token != null) request.header("Authorization", "Bearer " + token);
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void forwardsTheVerifiedTokenSoServicesCanCheckItThemselves() throws Exception {
        HttpResponse<String> r = get("/api/orders?activeIn=TCS", "token-alice");
        assertEquals(200, r.statusCode());
        assertEquals("/api/orders?activeIn=TCS Bearer token-alice", r.body());
    }

    @Test
    void protectedPathsNeedAValidToken() throws Exception {
        assertEquals(401, get("/api/orders", null).statusCode());
        assertEquals(401, get("/api/history/trades", null).statusCode());
        assertEquals(200, get("/api/history/trades", "token-alice").statusCode());
        assertEquals(401, get("/api/me/portfolio", "forged").statusCode());
        assertEquals(401, get("/api/sandbox/TCS", null).statusCode());
        assertEquals(401, get("/api/listings", null).statusCode());
        assertEquals(401, get("/api/triggers", null).statusCode());
        assertEquals(200, get("/api/triggers/7", "token-alice").statusCode());
        assertEquals(200, get("/api/listings", "token-alice").statusCode());
    }

    @Test
    void marketDataIsPublic() throws Exception {
        assertEquals(200, get("/api/market/TCS/candles", null).statusCode());
        assertEquals(200, get("/api/instruments", null).statusCode());
    }

    @Test
    void internalLedgerEndpointsHaveNoRouteEvenWithAToken() throws Exception {
        for (String path : new String[]{"/api/holds", "/api/accounts/alice", "/api/instruments/NIFTY50", "/api/reconciliation"}) {
            assertEquals(404, get(path, "token-alice").statusCode(), path);
        }
    }

    /** The strict limits guard paid model calls. Encoding a letter of the path must not reach a looser bucket. */
    @Test
    void anEncodedPathCountsAgainstTheSameLimit() throws Exception {
        for (int i = 0; i < 3; i++) assertEquals(200, post("/api/agents/research", "token-encoder").statusCode(), "the burst is 3");
        assertEquals(429, post("/api/agents/research", "token-encoder").statusCode());
        assertEquals(429, post("/api/agents/%72esearch", "token-encoder").statusCode(), "%72 is r: the same path");
        assertEquals(200, post("/api/agents/%72esearch", "token-encoder2").statusCode(), "another trader has a bucket of their own");
    }

    private HttpResponse<String> post(String path, String token) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).header("Authorization", "Bearer " + token)
                .POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void floodingIsRejectedPerTraderAndOthersAreUnaffected() throws Exception {
        int rejected = 0;
        for (int i = 0; i < 80; i++) {
            if (get("/api/orders", "token-flooder").statusCode() == 429) rejected++;
        }
        assertTrue(rejected > 0, "a burst of 40 is allowed, 80 at once is not");
        HttpResponse<String> limited = get("/api/orders", "token-flooder");
        if (limited.statusCode() == 429) assertTrue(limited.headers().firstValue("Retry-After").isPresent());
        assertEquals(200, get("/api/orders", "token-polite").statusCode());
    }
}
