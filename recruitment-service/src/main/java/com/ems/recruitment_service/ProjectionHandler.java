package com.ems.recruitment_service;

import com.ems.common.event.EventEnvelope;
import com.ems.common.outbox.IdempotentConsumer;
import java.util.Objects;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

@Component
public class ProjectionHandler {
    private final DepartmentProjection departments;

    public ProjectionHandler(DepartmentProjection departments) {
        this.departments = departments;
    }

    @Transactional
    @IdempotentConsumer("recruitment.departments")
    public void apply(EventEnvelope<JsonNode> event) {
        Objects.requireNonNull(event.eventId());
        var at = Objects.requireNonNull(event.occurredAt());
        var payload = Objects.requireNonNull(event.payload());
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
