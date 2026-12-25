package com.ems.engagement_service;

import jakarta.validation.constraints.*;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import tools.jackson.databind.annotation.JsonDeserialize;

/** Goal and todo contracts. Owners are never part of a request: they come from the gateway identity. */
public final class Personal {
    private Personal() {}

    public enum GoalStatus {
        ACTIVE,
        COMPLETED,
        ARCHIVED
    }

    public enum TodoFilter {
        OPEN,
        DONE,
        ALL
    }

    public record GoalInput(
            @NotBlank @Size(max = 200) @Pattern(regexp = Models.LINE)
            String title,

            @Size(max = 2000) @Pattern(regexp = Models.TEXT) String description,
            LocalDate targetDate,

            @JsonDeserialize(using = WholeNumber.class) @Min(0) @Max(100)
            Integer progress) {}

    public record GoalUpdate(
            @NotNull @PositiveOrZero Long version,

            @NotBlank @Size(max = 200) @Pattern(regexp = Models.LINE)
            String title,

            @Size(max = 2000) @Pattern(regexp = Models.TEXT) String description,
            LocalDate targetDate,

            @NotNull @JsonDeserialize(using = WholeNumber.class) @Min(0) @Max(100)
            Integer progress,

            @NotNull GoalStatus status) {}

    public record Goal(
            UUID id,
            String title,
            String description,
            LocalDate targetDate,
            int progress,
            GoalStatus status,
            boolean overdue,
            int openTodos,
            int doneTodos,
            long version,
            Instant createdAt,
            Instant updatedAt,
            Instant completedAt) {}

    public record GoalPage(List<Goal> items, boolean hasNext, boolean hasPrevious) {}

    public record TodoInput(
            @NotBlank @Size(max = 200) @Pattern(regexp = Models.LINE)
            String title,

            LocalDate dueDate,
            UUID goalId) {}

    public record TodoUpdate(
            @NotNull @PositiveOrZero Long version,

            @NotBlank @Size(max = 200) @Pattern(regexp = Models.LINE)
            String title,

            LocalDate dueDate,
            @NotNull Boolean completed,
            UUID goalId) {}

    public record Todo(
            UUID id,
            String title,
            LocalDate dueDate,
            boolean completed,
            boolean overdue,
            UUID goalId,
            String goalTitle,
            long version,
            Instant createdAt,
            Instant updatedAt,
            Instant completedAt) {}

    public record TodoPage(List<Todo> items, boolean hasNext, boolean hasPrevious) {}
}
