package com.ems.recruitment_service;

import static com.ems.recruitment_service.Models.*;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.net.URI;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/recruitment")
public class VacancyController {
    private static final String ADMINISTRATOR = "hasAnyRole('HR_MANAGER', 'SYSTEM_ADMIN')";
    private static final Set<String> ADMINISTRATOR_ROLES = Set.of("ROLE_HR_MANAGER", "ROLE_SYSTEM_ADMIN");

    private final VacancyService vacancies;
    private final DepartmentProjection departments;

    public VacancyController(VacancyService vacancies, DepartmentProjection departments) {
        this.vacancies = vacancies;
        this.departments = departments;
    }

    private static boolean administrator(Authentication actor) {
        return actor.getAuthorities().stream().anyMatch(a -> ADMINISTRATOR_ROLES.contains(a.getAuthority()));
    }

    private static long user(Authentication actor) {
        return Long.parseLong(actor.getName());
    }

    @GetMapping("/vacancies")
    public VacancyPage list(
            Authentication actor,
            @RequestParam(defaultValue = "false") boolean published,
            @RequestParam(required = false) Status status,
            @RequestParam(required = false) @Positive Long departmentId,
            @RequestParam(required = false) EmploymentType employmentType,
            @RequestParam(required = false) @Size(max = 100) @Pattern(regexp = Models.TEXT) String q,
            @RequestParam(defaultValue = "0") @Min(0) @Max(100000) int page,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int limit) {
        return vacancies.list(administrator(actor), published, status, departmentId, employmentType, q, page, limit);
    }

    @GetMapping("/vacancies/{id}")
    public Vacancy get(Authentication actor, @PathVariable UUID id) {
        return vacancies.get(id, administrator(actor));
    }

    @PostMapping("/vacancies")
    @PreAuthorize(ADMINISTRATOR)
    public ResponseEntity<Vacancy> create(Authentication actor, @Valid @RequestBody VacancyInput input) {
        var created = vacancies.create(user(actor), input);
        return ResponseEntity.created(URI.create("/api/recruitment/vacancies/" + created.id()))
                .body(created);
    }

    @PutMapping("/vacancies/{id}")
    @PreAuthorize(ADMINISTRATOR)
    public Vacancy edit(Authentication actor, @PathVariable UUID id, @Valid @RequestBody VacancyInput input) {
        return vacancies.edit(user(actor), id, input);
    }

    @PostMapping("/vacancies/{id}/open")
    @PreAuthorize(ADMINISTRATOR)
    public Vacancy open(Authentication actor, @PathVariable UUID id, @Valid @RequestBody Transition input) {
        return vacancies.open(user(actor), id, input.version());
    }

    @PostMapping("/vacancies/{id}/close")
    @PreAuthorize(ADMINISTRATOR)
    public Vacancy close(Authentication actor, @PathVariable UUID id, @Valid @RequestBody Transition input) {
        return vacancies.close(user(actor), id, input.version());
    }

    @GetMapping("/departments")
    public List<Department> departments() {
        return departments.active();
    }

    @PutMapping("/admin/departments")
    @PreAuthorize("hasRole('SYSTEM_ADMIN')")
    public ResponseEntity<Void> backfill(@Valid @RequestBody DepartmentSnapshot snapshot) {
        departments.backfill(snapshot);
        return ResponseEntity.noContent().build();
    }
}
