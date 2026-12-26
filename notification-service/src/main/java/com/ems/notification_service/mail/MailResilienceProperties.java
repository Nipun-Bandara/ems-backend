package com.ems.notification_service.mail;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * {@code ems.mail.resilience.*}: the circuit breaker and bulkhead in front of the SMTP relay
 * (see {@link GuardedMailSender} and docs/resilience.md). The per-call timeouts are JavaMail's,
 * under {@code spring.mail.properties.mail.smtp.*}.
 */
@ConfigurationProperties("ems.mail.resilience")
public record MailResilienceProperties(
        /** Percentage of failed sends, over the window, that opens the breaker. */
        @DefaultValue("50") float failureRateThreshold,
        /** Sends the window holds; the rate is judged over the last this-many. */
        @DefaultValue("10") int slidingWindowSize,
        /** Fewest sends in the window before the rate is judged at all. */
        @DefaultValue("5") int minimumCalls,
        /** How long an open breaker refuses sends before letting a few through to test. */
        @DefaultValue("30s") Duration openWait,
        /** Trial sends allowed while half open. */
        @DefaultValue("2") int halfOpenCalls,
        /** Sends in flight at once, across listener and poller threads. */
        @DefaultValue("4") int maxConcurrent,
        /** How long a send waits for a free slot before giving up. */
        @DefaultValue("500ms") Duration maxWait) {

    public static MailResilienceProperties defaults() {
        return new MailResilienceProperties(50, 10, 5, Duration.ofSeconds(30), 2, 4, Duration.ofMillis(500));
    }
}
