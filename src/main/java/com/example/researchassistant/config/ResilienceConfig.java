package com.example.researchassistant.config;

import java.time.Duration;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.client.RestClientException;

import io.github.resilience4j.core.IntervalFunction;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryConfig;
import io.github.resilience4j.retry.RetryRegistry;

/**
 * Retry policy for LLM calls. Free-tier providers throttle per MINUTE
 * (HTTP 429), so short retries land inside the same quota window and fail
 * again. Backoff must be long enough to reach the next window:
 * ~5s → ~15s (with jitter), 3 attempts total.
 */
@Configuration
public class ResilienceConfig {

    @Bean
    public Retry llmRetry() {
        RetryConfig config = RetryConfig.custom()
                .maxAttempts(3)
                .intervalFunction(IntervalFunction.ofExponentialRandomBackoff(
                        Duration.ofSeconds(5), 3.0, 0.3))
                // Transient transport/provider errors are retryable;
                // our own IllegalArgumentException etc. are not.
                .retryExceptions(RestClientException.class, RuntimeException.class)
                .ignoreExceptions(IllegalArgumentException.class)
                .build();
        return RetryRegistry.of(config).retry("llm");
    }
}
