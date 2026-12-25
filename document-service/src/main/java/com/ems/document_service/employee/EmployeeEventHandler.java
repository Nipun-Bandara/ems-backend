package com.ems.document_service.employee;

import com.ems.common.event.EventEnvelope;
import com.ems.common.outbox.IdempotentConsumer;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Objects;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

/**
 * Applies the source services' events to {@link EmployeeProjection}. Event-version handling: a
 * repeated event id is skipped by the idempotency aspect, and each stream only moves forward
 * by its source timestamp -- {@code verifiedAt}, {@code assignedAt}, and for profile snapshots
 * (which carry no timestamp of their own) the envelope's {@code occurredAt}.
 */
@Component
public class EmployeeEventHandler {
    public static final List<String> EVENTS =
            List.of("user.verified", "user.assignment.updated", "employee.profile.updated");

    private final EmployeeProjection store;

    public EmployeeEventHandler(EmployeeProjection store) {
        this.store = store;
    }

    @IdempotentConsumer("document.employee-projection")
    @Transactional
    public void apply(EventEnvelope<JsonNode> event) {
        Objects.requireNonNull(event.occurredAt(), "occurredAt is required");
        JsonNode p = Objects.requireNonNull(event.payload(), "payload is required");
        long userId = requiredId(p, "userId");
        switch (event.type()) {
            case "user.verified" -> {
                store.lockAndCreate(userId);
                store.identity(
                        userId,
                        new EmployeeProjection.Identity(
                                text(p, "email", 320, true), text(p, "username", 100, true), true),
                        instant(p, "verifiedAt"));
            }
            case "user.assignment.updated" -> {
                store.lockAndCreate(userId);
                store.assignment(userId, nullableId(p, "departmentId"), instant(p, "assignedAt"));
            }
            case "employee.profile.updated" -> {
                Long manager = nullableId(p, "reportingManagerUserId");
                if (Objects.equals(manager, userId)) throw new IllegalArgumentException("Self reporting is invalid");
                var joinDate = p.path("joinDate");
                store.lockAndCreate(userId);
                // departmentId in this snapshot can lag identity's assignment stream; never use it.
                store.profile(
                        userId,
                        new EmployeeProjection.Profile(
                                text(p, "firstName", 50, false),
                                text(p, "lastName", 50, false),
                                nullableId(p, "designationId"),
                                joinDate.isNull() || joinDate.isMissingNode()
                                        ? null
                                        : LocalDate.parse(joinDate.asString()),
                                manager),
                        event.occurredAt());
            }
            default -> throw new IllegalArgumentException("Unsupported projection event type");
        }
    }

    static long requiredId(JsonNode p, String name) {
        Long id = nullableId(p, name);
        if (id == null) throw new IllegalArgumentException(name + " is required");
        return id;
    }

    static Long nullableId(JsonNode p, String name) {
        JsonNode v = p.get(name);
        if (v == null || v.isNull()) return null;
        if (!v.isIntegralNumber() || !v.canConvertToLong() || v.asLong() <= 0)
            throw new IllegalArgumentException(name + " must be a positive integer");
        return v.asLong();
    }

    private static String text(JsonNode p, String name, int max, boolean required) {
        JsonNode v = p.get(name);
        if (v == null || v.isNull()) {
            if (required) throw new IllegalArgumentException(name + " is required");
            return null;
        }
        String s = v.asString().strip();
        if (s.isEmpty() || s.length() > max) throw new IllegalArgumentException(name + " is invalid");
        return s;
    }

    private static Instant instant(JsonNode p, String name) {
        JsonNode v = p.get(name);
        if (v == null || !v.isString()) throw new IllegalArgumentException(name + " is required");
        return Instant.parse(v.asString());
    }
}
