package com.ems.common.outbox;

import java.util.Collection;
import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface OutboxRepository extends JpaRepository<OutboxEvent, UUID> {

    /**
     * Takes a batch of events that are due to be published and locks them for the calling
     * transaction, so two poller instances never publish the same row.
     *
     * <p>{@code SKIP LOCKED} is what makes that cheap: a second poller passes over the rows
     * the first one holds and picks up the next ones instead of blocking behind them. The
     * lock lives as long as the transaction, so it is released — and the row freed for
     * another attempt — even if the instance holding it dies mid-publish.
     *
     * <p>Rows that have exhausted {@code maxAttempts} are left alone rather than deleted;
     * they are the record of what could not be delivered.
     */
    @Query(value = """
                    SELECT * FROM outbox_event
                    WHERE sent_at IS NULL
                      AND attempts < :maxAttempts
                      AND next_attempt_at <= now()
                    ORDER BY created_at, id
                    LIMIT :batchSize
                    FOR UPDATE SKIP LOCKED
                    """, nativeQuery = true)
    List<OutboxEvent> claimDue(@Param("maxAttempts") int maxAttempts, @Param("batchSize") int batchSize);

    /**
     * Makes the given events due now, for {@link OutboxPoller} once the broker is reachable
     * again: they failed only because no connection could be opened, so the backoff they
     * picked up during the outage no longer protects anything.
     *
     * <p>Only rows still pending and not exhausted are touched, and rows another instance
     * holds right now are skipped rather than waited for ({@code SKIP LOCKED}): that instance
     * is publishing them.
     */
    @Modifying(flushAutomatically = true)
    @Query(value = """
                    UPDATE outbox_event SET next_attempt_at = now()
                    WHERE id IN (
                        SELECT id FROM outbox_event
                        WHERE id IN (:ids)
                          AND sent_at IS NULL
                          AND attempts < :maxAttempts
                          AND next_attempt_at > now()
                        FOR UPDATE SKIP LOCKED)
                    """, nativeQuery = true)
    int makeDueNow(@Param("ids") Collection<UUID> ids, @Param("maxAttempts") int maxAttempts);

    /** Events still owed to the broker and still being retried. Read by {@link OutboxMetrics}. */
    @Query(
            value = "SELECT count(*) FROM outbox_event WHERE sent_at IS NULL AND attempts < :maxAttempts",
            nativeQuery = true)
    long countPending(@Param("maxAttempts") int maxAttempts);

    /**
     * Seconds since the oldest event still being retried was written, or 0 with none. Grows
     * steadily while the broker is unreachable, which is what the outbox-age alert watches.
     */
    @Query(value = """
                    SELECT COALESCE(EXTRACT(EPOCH FROM (now() - min(created_at))), 0)::float8
                    FROM outbox_event
                    WHERE sent_at IS NULL AND attempts < :maxAttempts
                    """, nativeQuery = true)
    double oldestPendingAgeSeconds(@Param("maxAttempts") int maxAttempts);

    /** Events that used up every attempt and now wait for a human. */
    @Query(
            value = "SELECT count(*) FROM outbox_event WHERE sent_at IS NULL AND attempts >= :maxAttempts",
            nativeQuery = true)
    long countExhausted(@Param("maxAttempts") int maxAttempts);
}
