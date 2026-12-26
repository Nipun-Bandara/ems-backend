package com.ems.common.storage;

import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("ems.storage")
public record StorageProperties(
        String endpoint,
        String publicEndpoint,
        String region,
        String accessKey,
        String secretKey,
        boolean pathStyleAccess,
        List<String> allowedOrigins,
        @DefaultValue Http http) {

    /**
     * Bounds on every call the S3 client makes ({@code ems.storage.http.*}). A slow or silent
     * object store then costs a caller at most {@link #callTimeout} — a request thread is not
     * held for the SDK's unbounded default — and at most {@link #maxConnections} callers wait
     * on it at once; the rest give up after {@link #acquireTimeout} instead of queueing.
     *
     * <p>Retries are the SDK's standard mode (full-jitter backoff), capped at {@link #maxRetries}
     * and always inside {@link #callTimeout}. Every operation EMS issues is safe to repeat:
     * reads and deletes are idempotent and writes are create-only ({@code If-None-Match: *}),
     * so a retried write that already landed gets a 412 rather than a second object.
     */
    public record Http(
            @DefaultValue("2s") Duration connectTimeout,
            /** Longest wait for the next bytes of a response. */
            @DefaultValue("5s") Duration readTimeout,
            /** Longest wait for a free pooled connection. */
            @DefaultValue("1s") Duration acquireTimeout,
            @DefaultValue("20") int maxConnections,
            /** One attempt, from first byte sent to last byte read. */
            @DefaultValue("5s") Duration attemptTimeout,
            /** The whole call, retries and backoff included: the budget a caller can rely on. */
            @DefaultValue("10s") Duration callTimeout,
            @DefaultValue("1") int maxRetries) {

        public Http {
            if (maxConnections < 1) throw new IllegalArgumentException("ems.storage.http.max-connections must be >= 1");
            if (maxRetries < 0 || maxRetries > 3)
                throw new IllegalArgumentException("ems.storage.http.max-retries must be 0-3");
            if (attemptTimeout.compareTo(callTimeout) > 0)
                throw new IllegalArgumentException("ems.storage.http.attempt-timeout must not exceed call-timeout");
        }

        public static Http defaults() {
            return new Http(
                    Duration.ofSeconds(2),
                    Duration.ofSeconds(5),
                    Duration.ofSeconds(1),
                    20,
                    Duration.ofSeconds(5),
                    Duration.ofSeconds(10),
                    1);
        }
    }

    public StorageProperties {
        if (http == null) http = Http.defaults();
    }
}
