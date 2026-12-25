package com.ems.recruitment_service;

import com.ems.common.event.EventEnvelope;
import com.ems.common.outbox.IdempotentConsumer;
import java.time.Instant;
import java.util.Objects;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

@Component
public class ProjectionHandler {
    private final DepartmentProjection departments;
    private final ReferrerProjection referrers;

    public ProjectionHandler(DepartmentProjection departments, ReferrerProjection referrers) {
        this.departments = departments;
        this.referrers = referrers;
    }

    @Transactional
    @IdempotentConsumer("recruitment.departments")
    public void apply(EventEnvelope<JsonNode> event) {
        Objects.requireNonNull(event.eventId());
        var at = Objects.requireNonNull(event.occurredAt());
        var payload = Objects.requireNonNull(event.payload());
        if (event.type().equals("user.verified")) {
            // Only the id and time are kept; the email in this event is not stored here.
            var user = payload.path("userId");
            if (!user.isIntegralNumber() || user.asLong() <= 0)
                throw new IllegalArgumentException("Positive userId required");
            referrers.upsert(
                    user.asLong(),
                    true,
                    Instant.parse(payload.path("verifiedAt").asString()));
            return;
        }
        var id = payload.path("departmentId");
        if (!id.isIntegralNumber() || id.asLong() <= 0)
            throw new IllegalArgumentException("Positive departmentId required");
        switch (event.type()) {
            case "department.created", "department.renamed" -> {
                String name = payload.path("departmentName").asString("");
                if (name.isBlank()) throw new IllegalArgumentException("departmentName required");
                departments.upsert(id.asLong(), name, at);
            }
            case "department.deleted" -> departments.delete(id.asLong(), at);
            default -> throw new IllegalArgumentException("Unsupported event type");
        }
    }
}
