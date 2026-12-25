package com.ems.recruitment_service;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

public final class Models {
    private Models() {}

    public enum Status {
        DRAFT,
        OPEN,
        CLOSED
    }

    public enum EmploymentType {
        FULL_TIME,
        PART_TIME,
        CONTRACT,
        INTERN,
        TEMPORARY
    }

    /** Plain text only: line breaks and tabs are allowed, other control characters are not. */
    static final String TEXT = "[^\\p{Cntrl}]*";

    static final String MULTILINE_TEXT = "[^\\x00-\\x08\\x0B\\x0C\\x0E-\\x1F\\x7F]*";

    /**
     * Create and edit body. Only title and description are mandatory for a draft; the rest,
     * including whether openings and closingDate are sensible, is enforced at publish time.
     * version is ignored on create and required on edit.
     */
    public record VacancyInput(
            @Min(0) Long version,

            @NotBlank @Size(max = 200) @Pattern(regexp = TEXT)
            String title,

            @NotBlank @Size(max = 10000) @Pattern(regexp = MULTILINE_TEXT)
            String description,

            @Positive Long departmentId,
            @Size(max = 200) @Pattern(regexp = TEXT) String location,
            EmploymentType employmentType,
            Integer openings,
            LocalDate closingDate) {}

    public record Transition(@NotNull @Min(0) Long version) {}

    public record Vacancy(
            UUID id,
            String title,
            Long departmentId,
            String departmentName,
            String description,
            String location,
            EmploymentType employmentType,
            Integer openings,
            LocalDate closingDate,
            Status status,
            boolean expired,
            boolean acceptingReferrals,
            long version,
            long createdByUserId,
            long updatedByUserId,
            Instant createdAt,
            Instant updatedAt) {}

    public record VacancyPage(List<Vacancy> items, boolean hasNext, boolean hasPrevious) {}

    public record Department(
            @NotNull @Positive Long departmentId,
            @NotBlank @Size(max = 255) String name) {}

    /** A complete list of departments as org-service reported them at asOf. */
    public record DepartmentSnapshot(
            @NotNull Instant asOf,
            @NotNull @Size(max = 5000) List<@NotNull @Valid Department> departments) {}
}
