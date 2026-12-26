package com.ems.document_service.observability;

import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Durable job health for letter drafting (item 46) and PDF rendering (item 47), read from the
 * job tables at scrape time. The only label is {@code job}, one of two fixed values; request,
 * job and employee ids never become labels. A failing query reports NaN.
 *
 * <ul>
 *   <li>{@code ems_document_job_failures_total{job}}: jobs that ran out of attempts.
 *   <li>{@code ems_document_job_backlog{job}}: jobs queued or running.
 *   <li>{@code ems_document_job_oldest_queued_age_seconds{job}}: how long the oldest job that is
 *       due has been waiting for a worker — grows when workers are stopped or stuck.
 * </ul>
 */
@Component
public class JobMetrics implements MeterBinder {

    /** Metric label to table. Table names are constants, never input. */
    private static final Map<String, String> JOBS =
            Map.of("letter_generation", "letter_generation_job", "letter_render", "letter_render");

    private final JdbcTemplate jdbc;

    public JobMetrics(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void bindTo(MeterRegistry registry) {
        JOBS.forEach((job, table) -> {
            FunctionCounter.builder(
                            "ems.document.job.failures",
                            this,
                            m -> m.number("SELECT count(*) FROM " + table + " WHERE status = 'FAILED'"))
                    .description("Document jobs that failed after their last attempt")
                    .tag("job", job)
                    .register(registry);
            Gauge.builder(
                            "ems.document.job.backlog",
                            this,
                            m -> m.number("SELECT count(*) FROM " + table + " WHERE status IN ('QUEUED','RUNNING')"))
                    .description("Document jobs queued or running")
                    .tag("job", job)
                    .register(registry);
            Gauge.builder(
                            "ems.document.job.oldest.queued.age",
                            this,
                            m -> m.number(
                                    "SELECT COALESCE(EXTRACT(EPOCH FROM (now() - min(next_attempt_at))), 0)::float8 FROM "
                                            + table + " WHERE status = 'QUEUED' AND next_attempt_at <= now()"))
                    .description("Wait of the oldest due, unclaimed document job")
                    .baseUnit("seconds")
                    .tag("job", job)
                    .register(registry);
        });
    }

    private double number(String sql) {
        try {
            Number value = jdbc.queryForObject(sql, Number.class);
            return value == null ? 0 : value.doubleValue();
        } catch (RuntimeException ex) {
            return Double.NaN;
        }
    }
}
