package com.ems.document_service.employee;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.time.Instant;
import java.time.LocalDate;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

/**
 * Bootstrap for employees that predate this service's queue. Producers have no replay API, so a
 * SYSTEM_ADMIN copies each employee's current facts from the source services' own read APIs
 * (identity's user list, employee-service's profile) into this snapshot, with the source time
 * those facts were read at. Same rules as live events: each stream only moves forward, so a
 * stale snapshot can never undo a newer event, and repeating it is a no-op.
 */
@RestController
@RequestMapping("/api/documents/admin/employees")
@PreAuthorize("hasRole('SYSTEM_ADMIN')")
public class EmployeeAdminController {
    public record Snapshot(
            @NotNull Instant asOf,
            @Valid Identity identity,
            @Valid Assignment assignment,
            @Valid Profile profile) {}

    public record Identity(
            @NotBlank @Email @Size(max = 320) String email,
            @NotBlank @Size(max = 100) String username,
            @NotNull Boolean active) {}

    public record Assignment(@Positive Long departmentId) {}

    public record Profile(
            @Size(min = 1, max = 50) String firstName,
            @Size(min = 1, max = 50) String lastName,
            @Positive Long designationId,
            @PastOrPresent LocalDate joinDate,
            @Positive Long reportingManagerUserId) {}

    public record Applied(boolean identity, boolean assignment, boolean profile) {}

    private final EmployeeProjection store;

    public EmployeeAdminController(EmployeeProjection store) {
        this.store = store;
    }

    @PutMapping("/{userId}")
    @Transactional
    public Applied snapshot(@PathVariable @Positive long userId, @Valid @RequestBody Snapshot s) {
        if (s.asOf().isAfter(Instant.now().plusSeconds(60)))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "asOf cannot be in the future");
        if (s.profile() != null && Long.valueOf(userId).equals(s.profile().reportingManagerUserId()))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "An employee cannot report to themselves");
        if (s.identity() == null && s.assignment() == null && s.profile() == null)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "At least one stream is required");
        store.lockAndCreate(userId);
        boolean identity = s.identity() != null
                && store.identity(
                        userId,
                        new EmployeeProjection.Identity(
                                s.identity().email(),
                                s.identity().username(),
                                s.identity().active()),
                        s.asOf());
        boolean assignment = s.assignment() != null
                && store.assignment(userId, s.assignment().departmentId(), s.asOf());
        boolean profile = s.profile() != null
                && store.profile(
                        userId,
                        new EmployeeProjection.Profile(
                                s.profile().firstName(),
                                s.profile().lastName(),
                                s.profile().designationId(),
                                s.profile().joinDate(),
                                s.profile().reportingManagerUserId()),
                        s.asOf());
        return new Applied(identity, assignment, profile);
    }

    @GetMapping("/{userId}")
    public ResponseEntity<EmployeeProjection.Employee> get(@PathVariable @Positive long userId) {
        return store.find(userId)
                .map(ResponseEntity::ok)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Employee not in projection"));
    }
}
