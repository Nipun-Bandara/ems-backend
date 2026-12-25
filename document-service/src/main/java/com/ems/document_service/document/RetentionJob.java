package com.ems.document_service.document;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Retention deletion. Only runs when {@code ems.documents.purge.enabled=true}; by default nothing
 * is ever deleted. Deletes archived documents whose {@code retain_until} has passed and that are
 * not on legal hold, one transaction per document.
 */
@Component
@ConditionalOnProperty(name = "ems.documents.purge.enabled", havingValue = "true")
public class RetentionJob {
    private static final Logger log = LoggerFactory.getLogger(RetentionJob.class);
    private final DocumentService documents;
    private final int batch;

    public RetentionJob(DocumentService documents, @Value("${ems.documents.purge.batch-size:50}") int batch) {
        this.documents = documents;
        this.batch = Math.max(1, Math.min(batch, 500));
    }

    @Scheduled(
            fixedDelayString = "${ems.documents.purge.interval:1h}",
            initialDelayString = "${ems.documents.purge.interval:1h}")
    public int run() {
        int deleted = 0;
        for (var id : documents.due(batch)) {
            try {
                if (documents.purgeOne(id)) deleted++;
            } catch (RuntimeException e) {
                log.warn(
                        "Retention deletion of {} failed; will retry: {}",
                        id,
                        e.getClass().getSimpleName());
            }
        }
        if (deleted > 0) log.info("Retention deleted {} documents", deleted);
        return deleted;
    }
}
