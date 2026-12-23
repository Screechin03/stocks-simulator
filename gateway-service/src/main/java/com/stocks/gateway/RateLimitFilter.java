package com.stocks.gateway;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.UrlPathHelper;

import java.io.IOException;
import java.security.Principal;
import java.time.Duration;
import java.util.List;

/**
 * One token bucket per (rule, client). A client is the trader if logged in, otherwise the IP address.
 *
 * A filter BEAN runs after Spring Security's filter chain, so the trader is already known here.
 *
 * Limitation: buckets live in this process. Two gateway instances would allow twice the rate; then the buckets have
 * to move to something shared, usually Redis with a Lua script that does "refill + take" atomically.
 */
@Component
public class RateLimitFilter extends OncePerRequestFilter {

    record Rule(String path, double burst, double perSecond) {
    }

    private record Key(Rule rule, String client) {
    }

    private final List<Rule> rules;
    private final Cache<Key, TokenBucket> buckets = Caffeine.newBuilder()
            .expireAfterAccess(Duration.ofMinutes(10)) // or an attacker with many IPs fills our memory
            .maximumSize(100_000)
            .build();

    public RateLimitFilter(Environment env) {
        this.rules = Binder.get(env).bind("rate-limits", Bindable.listOf(Rule.class)).get();
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        // The DECODED path, as the services will see it. getRequestURI() is raw: "/api/agents/%72esearch" doesn't start
        // with "/api/agents/research", yet the agent service decodes it and runs research. Matching the raw path let
        // anyone skip the strict limits by encoding one letter.
        String path = UrlPathHelper.defaultInstance.getPathWithinApplication(request);
        Rule rule = rules.stream().filter(r -> path.startsWith(r.path())).findFirst().orElse(null);
        if (rule != null) {
            Principal trader = request.getUserPrincipal();
            String client = trader != null ? "trader:" + trader.getName() : "ip:" + request.getRemoteAddr();
            long now = System.nanoTime();
            long retryAfter = buckets.get(new Key(rule, client),
                    k -> new TokenBucket(rule.burst(), rule.perSecond(), now)).tryTake(now);
            if (retryAfter > 0) {
                response.setStatus(429);
                response.setHeader("Retry-After", Long.toString(retryAfter));
                response.setContentType("application/problem+json");
                response.getWriter().write("""
                        {"title":"Too many requests","status":429,"detail":"Slow down. Try again in %d s."}"""
                        .formatted(retryAfter));
                return;
            }
        }
        chain.doFilter(request, response);
    }
}
