package com.ems.recruitment_service;

import com.ems.common.storage.StorageService;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Removes CV objects nothing refers to: expired unfinished uploads, removed CVs, CVs detached
 * by retention, and finished uploads never submitted within a day. Waits until the upload URL
 * has expired, so an outstanding PUT cannot recreate an object after its row is gone.
 */
@Component
@EnableScheduling
public class ReferralCleanup {
    static final String ORPHAN = "c.expires_at < now() - interval '10 minutes'"
            + " AND (c.deleted OR NOT c.finalized OR c.created_at < now() - interval '1 day')"
            + " AND NOT EXISTS (SELECT 1 FROM referral r WHERE r.cv_id=c.id)";

    private static final Logger log = LoggerFactory.getLogger(ReferralCleanup.class);

    private final JdbcTemplate jdbc;
    private final ObjectProvider<StorageService> storage;
    private final TransactionTemplate transaction;

    public ReferralCleanup(JdbcTemplate jdbc, ObjectProvider<StorageService> storage, TransactionTemplate transaction) {
        this.jdbc = jdbc;
        this.storage = storage;
        this.transaction = transaction;
    }

    @Scheduled(
            initialDelayString = "${ems.recruitment.cv-cleanup-ms:60000}",
            fixedDelayString = "${ems.recruitment.cv-cleanup-ms:60000}")
    public void cleanup() {
        var s = storage.getIfAvailable();
        if (s == null) return;
        var ids = jdbc.queryForList(
                "SELECT c.id FROM referral_cv c WHERE " + ORPHAN + " ORDER BY c.expires_at LIMIT 100", UUID.class);
        for (var id : ids) {
            try {
                transaction.executeWithoutResult(tx -> {
                    // Submission holds this row FOR UPDATE, so a CV being attached is skipped.
                    var keys = jdbc.queryForList(
                            "SELECT c.object_key FROM referral_cv c WHERE c.id=? AND " + ORPHAN
                                    + " FOR UPDATE SKIP LOCKED",
                            String.class,
                            id);
                    if (!keys.isEmpty()) {
                        s.delete(ReferralService.BUCKET, keys.getFirst());
                        jdbc.update("DELETE FROM referral_cv WHERE id=?", id);
                    }
                });
            } catch (RuntimeException failure) {
                log.warn("CV cleanup failed for upload {}; will retry", id);
            }
        }
    }
}
