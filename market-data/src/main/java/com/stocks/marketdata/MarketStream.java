package com.stocks.marketdata;

import com.stocks.contracts.Personal;
import java.util.stream.Collectors;
import com.stocks.marketdata.SymbolMarket.Quote;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;
import org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator;
import org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator.OverflowStrategy;
import org.springframework.web.socket.handler.TextWebSocketHandler;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Pushes one frame per interval to every connected browser.
 *
 * CONFLATION: if 500 trades happen between two frames, the client gets ONE message with the latest state. What we
 * drop are intermediate prices nobody could have seen.
 *
 * WHOSE MARKETS: each trader has their own copies of the practice shares (TCS~K3F9A2X, see Personal). A browser
 * connects with ?mine=K3F9A2X and gets the shared markets plus its own copies, not everybody's. The tag is not a secret
 * (it is computed from the name); it only keeps every browser from receiving every trader's markets.
 *
 * SLOW CLIENTS: each session has a small send buffer. If a phone on bad wifi can't keep up, its oldest frames are
 * dropped; it never slows down the others, and never fills our memory.
 */
@Component
class MarketStream extends TextWebSocketHandler {

    private static final Logger log = LoggerFactory.getLogger(MarketStream.class);

    private final Markets markets;
    private final JsonMapper json;
    private record Watcher(WebSocketSession session, String tag) {
    }

    private final Map<String, Watcher> sessions = new ConcurrentHashMap<>();

    MarketStream(Markets markets, JsonMapper json) {
        this.markets = markets;
        this.json = json;
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession raw) {
        WebSocketSession session = new ConcurrentWebSocketSessionDecorator(raw, 2_000, 256 * 1024, OverflowStrategy.DROP);
        Watcher watcher = new Watcher(session, tag(raw));
        send(watcher, frame(markets.all().stream().map(SymbolMarket::snapshot).filter(q -> shows(watcher.tag(), q)).toList()));
        sessions.put(raw.getId(), watcher);
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        sessions.remove(session.getId());
    }

    @Scheduled(fixedRateString = "${market.frame-interval-ms}")
    void broadcast() {
        List<Quote> changes = markets.all().stream().map(SymbolMarket::takeChanges).filter(Objects::nonNull).toList();
        if (changes.isEmpty() || sessions.isEmpty()) {
            return;
        }
        // Serialised once per tag, not once per browser: most browsers with a tag are one trader's tabs.
        Map<String, List<Watcher>> byTag = sessions.values().stream().collect(Collectors.groupingBy(Watcher::tag));
        byTag.forEach((tag, watchers) -> {
            List<Quote> theirs = changes.stream().filter(q -> shows(tag, q)).toList();
            if (theirs.isEmpty()) return;
            TextMessage frame = frame(theirs);
            watchers.forEach(w -> send(w, frame));
        });
    }

    /**
     * Shared markets for all; a copy only for the browser that asked for that tag. And a browser with copies doesn't
     * get the practice share they were copied from: it shows your TCS~K3F9A2X as TCS, and two TCS would collide.
     */
    private boolean shows(String tag, Quote q) {
        if (Personal.isPersonal(q.symbol())) return q.symbol().endsWith(Personal.MARK + tag);
        return tag.isEmpty() || markets.find(q.symbol() + Personal.MARK + tag).isEmpty();
    }

    /** ?mine=K3F9A2X, or "" for none: then only the shared markets. */
    private static String tag(WebSocketSession session) {
        String query = session.getUri() == null ? null : session.getUri().getQuery();
        if (query == null) return "";
        for (String part : query.split("&")) {
            if (part.startsWith("mine=") && part.substring(5).matches("[A-Z0-9]{7}")) return part.substring(5);
        }
        return "";
    }

    private TextMessage frame(List<Quote> quotes) {
        return new TextMessage(json.writeValueAsString(Map.of("quotes", quotes)));
    }

    private void send(Watcher watcher, TextMessage frame) {
        WebSocketSession session = watcher.session();
        try {
            session.sendMessage(frame);
        } catch (Exception e) {
            log.debug("dropping session {}: {}", session.getId(), e.getMessage());
            sessions.remove(session.getId());
        }
    }

    @Configuration
    @EnableWebSocket
    static class Config implements WebSocketConfigurer {

        private final MarketStream stream;

        Config(MarketStream stream) {
            this.stream = stream;
        }

        /** Any origin, because only the gateway can reach us, and the gateway checks the browser's origin. */
        @Override
        public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
            registry.addHandler(stream, "/ws/market").setAllowedOriginPatterns("*");
        }
    }
}
