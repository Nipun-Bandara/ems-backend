package com.ems.recruitment_service;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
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

    // ---- Referrals (item 38) ----

    public enum ReferralStatus {
        SUBMITTED,
        IN_REVIEW,
        ACCEPTED,
        REJECTED
    }

    static final long MAX_CV_SIZE = 10L * 1024 * 1024;

    public record CvUpload(
            @NotBlank @Size(max = 200) @Pattern(regexp = TEXT)
            String filename,

            @NotBlank @Size(max = 100) String contentType,
            @Min(1) @Max(MAX_CV_SIZE) long size) {}

    public record CvIntent(
            UUID intentId, String uploadUrl, Map<String, String> headers, long maxSize, Instant expiresAt) {}

    public record Cv(UUID id, String filename, long size) {}

    public record Download(String url, Instant expiresAt) {}

    public record ReferralInput(
            @NotNull UUID vacancyId,

            @NotBlank @Size(max = 200) @Pattern(regexp = TEXT)
            String candidateName,

            @NotBlank @Email @Size(max = 254) String candidateEmail,

            @NotNull @AssertTrue(message = "consent must be confirmed")
            Boolean consentConfirmed,

            @NotNull UUID cvId) {}

    public record ReviewInput(
            @NotNull @Min(0) Long version,
            @NotNull ReferralStatus status,

            @Size(max = 500) @Pattern(regexp = MULTILINE_TEXT)
            String note) {}

    /** What the referrer sees of the history: state and time only. */
    public record OwnerHistory(ReferralStatus status, Instant occurredAt) {}

    public record HrHistory(ReferralStatus status, long actorUserId, String note, Instant occurredAt) {}

    public record OwnerReferral(
            UUID id,
            UUID vacancyId,
            String vacancyTitle,
            String candidateName,
            String candidateEmail,
            String cvFilename,
            ReferralStatus status,
            long version,
            boolean anonymized,
            Instant createdAt,
            Instant updatedAt,
            List<OwnerHistory> history) {}

    public record HrReferral(
            UUID id,
            UUID vacancyId,
            String vacancyTitle,
            long referrerUserId,
            String candidateName,
            String candidateEmail,
            String cvFilename,
            Long cvSize,
            ReferralStatus status,
            long version,
            boolean anonymized,
            Instant createdAt,
            Instant updatedAt,
            List<HrHistory> history) {}

    public record ReferralSummary(
            UUID id,
            UUID vacancyId,
            String vacancyTitle,
            String candidateName,
            ReferralStatus status,
            Instant createdAt,
            Instant updatedAt) {}

    public record HrReferralSummary(
            UUID id,
            UUID vacancyId,
            String vacancyTitle,
            String candidateName,
            long referrerUserId,
            ReferralStatus status,
            Instant createdAt,
            Instant updatedAt) {}

    public record ReferralPage(List<ReferralSummary> items, boolean hasNext, boolean hasPrevious) {}

    public record HrReferralPage(List<HrReferralSummary> items, boolean hasNext, boolean hasPrevious) {}

    public record Referrer(
            @NotNull @Positive Long userId, @NotNull Boolean active) {}

    /** Authoritative activity for the listed users as of asOf. Users not listed are untouched. */
    public record ReferrerSnapshot(
            @NotNull Instant asOf,
            @NotNull @Size(max = 10000) List<@NotNull @Valid Referrer> referrers) {}
}
