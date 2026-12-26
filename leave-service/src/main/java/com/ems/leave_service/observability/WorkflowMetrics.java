package com.ems.leave_service.observability;

import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Approval-workflow (saga) health, read from leave-service's own tables at scrape time so the
 * numbers survive restarts and agree across instances. No request, employee or workflow ids
 * become labels. A failing query reports NaN rather than failing the scrape.
 *
 * <ul>
 *   <li>{@code ems_leave_workflow_timeouts_total}: workflows that hit their step deadline or
 *       retry limit and were compensated (the message {@code LeaveWorkflowService} records).
 *   <li>{@code ems_leave_workflow_overdue}: unfinished workflows already past their step
 *       deadline, i.e. timeouts about to happen.
 *   <li>{@code ems_leave_workflow_active}: unfinished workflows.
 * </ul>
 */
@Component
public class WorkflowMetrics implements MeterBinder {

    /** Must match the error LeaveWorkflowService writes when it compensates on a deadline. */
    static final String TIMEOUT_ERROR = "Required approval step exceeded its deadline or retries";

    private static final String UNFINISHED = "state NOT IN ('APPROVED','APPROVAL_FAILED','CANCELLED')";

    private final JdbcTemplate jdbc;

    public WorkflowMetrics(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void bindTo(MeterRegistry registry) {
        FunctionCounter.builder(
                        "ems.leave.workflow.timeouts",
                        this,
                        m -> m.count(
                                "SELECT count(DISTINCT workflow_id) FROM leave_workflow_audit WHERE error = ?",
                                TIMEOUT_ERROR))
                .description("Approval workflows compensated after a step deadline or retry limit")
                .register(registry);
        Gauge.builder(
                        "ems.leave.workflow.overdue",
                        this,
                        m -> m.count(
                                "SELECT count(*) FROM leave_workflow WHERE " + UNFINISHED + " AND deadline < now()"))
                .description("Unfinished approval workflows past their step deadline")
                .register(registry);
        Gauge.builder(
                        "ems.leave.workflow.active",
                        this,
                        m -> m.count("SELECT count(*) FROM leave_workflow WHERE " + UNFINISHED))
                .description("Unfinished approval workflows")
                .register(registry);
    }

    private double count(String sql, Object... args) {
        try {
            Long value = jdbc.queryForObject(sql, Long.class, args);
            return value == null ? 0 : value;
        } catch (RuntimeException ex) {
            return Double.NaN;
        }
    }
}
