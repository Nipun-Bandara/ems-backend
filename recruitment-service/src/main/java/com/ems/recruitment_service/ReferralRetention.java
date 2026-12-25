package com.ems.recruitment_service;

import java.time.Duration;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Off unless ems.recruitment.retention.enabled=true, because the period needs an owner-approved
 * policy. When on, decided referrals older than the period lose candidate name, email, CV and
 * HR notes; the referral, its status history and the vacancy link remain.
 */
@Component
public class ReferralRetention {
    private static final Logger log = LoggerFactory.getLogger(ReferralRetention.class);

    private final JdbcTemplate jdbc;
    private final boolean enabled;
    private final Duration period;

    public ReferralRetention(
            JdbcTemplate jdbc,
            @Value("${ems.recruitment.retention.enabled:false}") boolean enabled,
            @Value("${ems.recruitment.retention.days:365}") long days) {
        if (days < 1) throw new IllegalArgumentException("ems.recruitment.retention.days must be at least 1");
        this.jdbc = jdbc;
        this.enabled = enabled;
        this.period = Duration.ofDays(days);
    }

    @Scheduled(
            initialDelayString = "${ems.recruitment.retention.poll-ms:3600000}",
            fixedDelayString = "${ems.recruitment.retention.poll-ms:3600000}")
    public void scheduled() {
        if (!enabled) return;
        int count = anonymize(period);
        if (count > 0) log.info("Anonymized {} decided referrals past retention", count);
    }

    @Transactional
    public int anonymize(Duration olderThan) {
        var ids = jdbc.queryForList(
                "SELECT id FROM referral WHERE anonymized_at IS NULL AND decided_at < now() - make_interval(secs => ?)"
                        + " ORDER BY decided_at LIMIT 500 FOR UPDATE SKIP LOCKED",
                UUID.class,
                (double) olderThan.toSeconds());
        for (UUID id : ids) {
            // Detached CVs are deleted from storage by ReferralCleanup.
            jdbc.update(
                    "UPDATE referral_cv SET deleted=true,finalized=false WHERE id=(SELECT cv_id FROM referral WHERE id=?)",
                    id);
            jdbc.update(
                    "UPDATE referral SET candidate_name=NULL,candidate_email=NULL,"
                            + "candidate_email_normalized='anonymized:'||id::text,cv_id=NULL,anonymized_at=now()"
                            + " WHERE id=?",
                    id);
            jdbc.update("UPDATE referral_history SET note=NULL WHERE referral_id=?", id);
        }
        return ids.size();
    }
}
