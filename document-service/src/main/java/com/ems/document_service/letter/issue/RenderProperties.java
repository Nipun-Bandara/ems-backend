package com.ems.document_service.letter.issue;

import java.time.Duration;
import java.time.ZoneId;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/** {@code ems.letters.render.*}: the PDF render worker and what the letter shows. */
@ConfigurationProperties("ems.letters.render")
public record RenderProperties(
        @DefaultValue("true") boolean workerEnabled,
        @DefaultValue("2s") Duration pollInterval,
        /** How long one attempt may hold a job before another worker may take it over. */
        @DefaultValue("2m") Duration lease,
        /** Hard limit for rendering, storing and reading back one PDF. */
        @DefaultValue("45s") Duration timeout,
        @DefaultValue("3") int maxAttempts,
        @DefaultValue("15s") Duration retryBackoff,
        /** Printed as the letterhead; empty = no letterhead line. */
        @DefaultValue("") String organisationName,
        /** Time zone of the letter date. Empty = the server's zone. */
        @DefaultValue("") String zone,
        /** Lifetime of HR preview URLs (issued letters use ems.documents.download-url-ttl). */
        @DefaultValue("5m") Duration previewUrlTtl) {

    public RenderProperties {
        if (maxAttempts < 1 || maxAttempts > 10) throw new IllegalArgumentException("max-attempts must be 1-10");
        if (timeout.compareTo(lease) >= 0) throw new IllegalArgumentException("timeout must be shorter than lease");
        if (previewUrlTtl.isNegative() || previewUrlTtl.isZero() || previewUrlTtl.compareTo(Duration.ofMinutes(15)) > 0)
            throw new IllegalArgumentException("preview-url-ttl must be within (0, 15m]");
        if (organisationName.length() > 150) throw new IllegalArgumentException("organisation-name is too long");
        if (!zone.isBlank()) ZoneId.of(zone);
    }

    public ZoneId zoneId() {
        return zone.isBlank() ? ZoneId.systemDefault() : ZoneId.of(zone);
    }
}
