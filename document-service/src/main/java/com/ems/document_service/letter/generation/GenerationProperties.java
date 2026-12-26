package com.ems.document_service.letter.generation;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * {@code ems.letters.generation.*}. The AI adapter is off unless {@code ai.enabled=true} and a
 * key is set; the key is read only from the server's environment and never leaves this service.
 */
@ConfigurationProperties("ems.letters.generation")
public record GenerationProperties(
        @DefaultValue("true") boolean workerEnabled,
        @DefaultValue("2s") Duration pollInterval,
        /** How long one attempt may hold a job before another worker may take it over. */
        @DefaultValue("3m") Duration lease,
        /** Hard limit for one generator call. */
        @DefaultValue("60s") Duration timeout,
        @DefaultValue("3") int maxAttempts,
        @DefaultValue("30s") Duration retryBackoff,
        @DefaultValue Ai ai) {

    public GenerationProperties {
        if (maxAttempts < 1 || maxAttempts > 10) throw new IllegalArgumentException("max-attempts must be 1-10");
        if (timeout.compareTo(lease) >= 0) throw new IllegalArgumentException("timeout must be shorter than lease");
    }

    public record Ai(
            @DefaultValue("false") boolean enabled,
            /** Only "anthropic" is implemented. */
            @DefaultValue("anthropic") String provider,
            /** Set per environment; checked against the provider's model list at deploy time. */
            @DefaultValue("claude-opus-5-6") String model,
            @DefaultValue("") String apiKey,
            /** Optional, for a proxy or a test stub. Empty = the provider's default endpoint. */
            @DefaultValue("") String baseUrl,
            @DefaultValue("4000") long maxTokens,
            /** Send the employee's purpose text (as untrusted data) to tailor the wording. */
            @DefaultValue("true") boolean sharePurpose,
            @DefaultValue Circuit circuit) {

        public boolean usable() {
            return enabled && apiKey != null && !apiKey.isBlank();
        }

        /**
         * Circuit breaker on provider calls ({@code ai.circuit.*}, docs/resilience.md). Only
         * failures that say the provider is unwell count: timeouts, unreachable, HTTP errors
         * (429, 5xx and other non-auth statuses).
         * While open, attempts fail at once with {@code provider_circuit_open} (retryable, so the
         * job backs off as for any other failure) instead of each waiting out {@code timeout}.
         */
        public record Circuit(
                @DefaultValue("50") float failureRateThreshold,
                @DefaultValue("10") int slidingWindowSize,
                @DefaultValue("4") int minimumCalls,
                @DefaultValue("60s") Duration openWait,
                @DefaultValue("1") int halfOpenCalls) {}

        @Override
        public String toString() {
            // Never print the key, even by accident in a log line or error.
            return "Ai[enabled=" + enabled + ", provider=" + provider + ", model=" + model + "]";
        }
    }
}
