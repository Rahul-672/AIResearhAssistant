package com.example.researchassistant.config;

import java.io.IOException;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import io.github.bucket4j.Bandwidth;
import io.github.bucket4j.Bucket;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * Per-IP token-bucket rate limiting on /api/**.
 *
 * Every research request costs real money (LLM + search API calls), so we
 * bound spend per client: each IP gets a bucket of 5 requests refilling at
 * 5 per hour. Over-limit requests get 429 + Retry-After.
 *
 * In-memory buckets are per-instance; for multiple replicas swap to the
 * bucket4j-redis integration so all replicas share one bucket per IP.
 */
@Component
public class RateLimitFilter extends OncePerRequestFilter {

    private final Map<String, Bucket> buckets = new ConcurrentHashMap<>();
    private final int requestsPerHour;

    public RateLimitFilter(@Value("${ratelimit.requests-per-hour:5}") int requestsPerHour) {
        this.requestsPerHour = requestsPerHour;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        // Only meter the expensive research API, not static files or health checks
        return !request.getRequestURI().startsWith("/api/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        Bucket bucket = buckets.computeIfAbsent(clientIp(request), ip -> newBucket());

        if (bucket.tryConsume(1)) {
            filterChain.doFilter(request, response);
            return;
        }

        long retryAfterSeconds = Math.max(1,
                bucket.estimateAbilityToConsume(1).getNanosToWaitForRefill() / 1_000_000_000L);
        response.setStatus(429);
        response.setHeader("Retry-After", String.valueOf(retryAfterSeconds));
        response.setContentType("application/json");
        response.getWriter().write(
                "{\"error\":\"Rate limit exceeded. Try again in %d seconds.\"}"
                        .formatted(retryAfterSeconds));
    }

    private Bucket newBucket() {
        return Bucket.builder()
                .addLimit(Bandwidth.builder()
                        .capacity(requestsPerHour)
                        .refillGreedy(requestsPerHour, Duration.ofHours(1))
                        .build())
                .build();
    }

    private String clientIp(HttpServletRequest request) {
        // Behind a PaaS/proxy the real client IP is the first X-Forwarded-For entry.
        // NOTE: trustworthy only when a proxy you control sets it (Render/Railway do).
        String forwarded = request.getHeader("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) {
            return forwarded.split(",")[0].trim();
        }
        return request.getRemoteAddr();
    }
}
