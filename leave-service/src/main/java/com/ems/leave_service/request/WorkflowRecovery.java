package com.ems.leave_service.request;

import com.ems.common.observability.TraceContextCarrier;
import com.ems.common.web.CorrelationIdFilter;
import java.util.Map;
import org.slf4j.MDC;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "ems.leave.workflow.recovery-enabled", havingValue = "true", matchIfMissing = true)
public class WorkflowRecovery {
    private final LeaveWorkflowService workflows;
    private final TraceContextCarrier traceContext;

    public WorkflowRecovery(LeaveWorkflowService workflows, TraceContextCarrier traceContext) {
        this.workflows = workflows;
        this.traceContext = traceContext;
    }

    @Scheduled(fixedDelayString = "${ems.leave.workflow.poll-ms:1000}")
    public void recover() {
        for (var w : workflows.due()) {
            // Advance in the context of the request that started the workflow, so the events
            // this step publishes stay in its trace and keep its correlation id
            // (docs/observability.md). The scheduler thread has neither of its own.
            var origin = workflows.origin(w.id());
            if (origin.correlationId() != null) {
                MDC.put(CorrelationIdFilter.CORRELATION_ID_MDC_KEY, origin.correlationId());
            }
            try {
                traceContext.continueFrom(origin.traceParent(), "leave workflow recovery", tags(w, origin), () -> {
                    try {
                        workflows.advance(w.id(), w.stepId());
                    } catch (RuntimeException e) {
                        workflows.failed(w.id(), w.stepId());
                    }
                    return null;
                });
            } finally {
                MDC.remove(CorrelationIdFilter.CORRELATION_ID_MDC_KEY);
            }
        }
    }

    private static Map<String, String> tags(WorkflowModels.Workflow w, LeaveWorkflowService.Origin origin) {
        Map<String, String> tags = new java.util.HashMap<>();
        tags.put("ems.workflow.state", w.state());
        tags.put("ems.workflow.attempt", String.valueOf(w.attempts() + 1));
        if (origin.correlationId() != null) {
            tags.put("ems.correlation_id", origin.correlationId());
        }
        return tags;
    }
}
