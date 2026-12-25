package com.ems.engagement_service;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import tools.jackson.databind.annotation.JsonDeserialize;

/** Contract for the one-time, user-triggered import of browser-local goals and todos. */
public final class LegacyImport {
    private LegacyImport() {}

    static final String LOCAL_ID = "^[A-Za-z0-9._:-]{1,100}$";

    public record GoalRecord(
            @NotNull @Pattern(regexp = LOCAL_ID) String localId,

            @NotBlank @Size(max = 200) @Pattern(regexp = Models.LINE)
            String title,

            @Size(max = 2000) @Pattern(regexp = Models.TEXT) String description,
            LocalDate targetDate,

            @JsonDeserialize(using = WholeNumber.class) @Min(0) @Max(100)
            Integer progress,

            Personal.GoalStatus status) {}

    public record TodoRecord(
            @NotNull @Pattern(regexp = LOCAL_ID) String localId,

            @NotBlank @Size(max = 200) @Pattern(regexp = Models.LINE)
            String title,

            LocalDate dueDate,
            Boolean completed,
            @Pattern(regexp = LOCAL_ID) String goalLocalId) {}

    public record Request(
            @NotNull UUID importId,
            @NotNull @Size(max = 200) List<@NotNull @Valid GoalRecord> goals,
            @NotNull @Size(max = 500) List<@NotNull @Valid TodoRecord> todos) {}

    /** created=false means the record was already imported earlier and was left untouched. */
    public record Mapping(String localId, UUID id, boolean created) {}

    public record Result(UUID importId, List<Mapping> goals, List<Mapping> todos, int created, int skipped) {}
}
