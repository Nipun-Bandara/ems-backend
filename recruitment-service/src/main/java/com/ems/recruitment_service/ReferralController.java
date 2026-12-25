package com.ems.recruitment_service;

import static com.ems.recruitment_service.Models.*;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.net.URI;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/recruitment")
public class ReferralController {
    private static final String ADMINISTRATOR = "hasAnyRole('HR_MANAGER', 'SYSTEM_ADMIN')";

    private final ReferralService referrals;
    private final ReferrerProjection referrers;

    public ReferralController(ReferralService referrals, ReferrerProjection referrers) {
        this.referrals = referrals;
        this.referrers = referrers;
    }

    private static long user(Authentication actor) {
        return Long.parseLong(actor.getName());
    }

    public record ReferralPermissions(boolean canRefer) {}

    @GetMapping("/referrals/permissions")
    public ReferralPermissions permissions(Authentication actor) {
        return new ReferralPermissions(referrers.active(user(actor)));
    }

    @PostMapping("/vacancies/{vacancyId}/referral-cvs")
    public CvIntent intent(Authentication actor, @PathVariable UUID vacancyId, @Valid @RequestBody CvUpload input) {
        return referrals.intent(user(actor), vacancyId, input);
    }

    @PutMapping("/referral-cvs/{id}/finalize")
    public Cv finalizeCv(Authentication actor, @PathVariable UUID id) {
        return referrals.finalizeCv(user(actor), id);
    }

    @DeleteMapping("/referral-cvs/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteCv(Authentication actor, @PathVariable UUID id) {
        referrals.deleteCv(user(actor), id);
    }

    @PostMapping("/referrals")
    public ResponseEntity<OwnerReferral> submit(Authentication actor, @Valid @RequestBody ReferralInput input) {
        var created = referrals.submit(user(actor), input);
        return ResponseEntity.created(URI.create("/api/recruitment/referrals/" + created.id()))
                .body(created);
    }

    @GetMapping("/referrals/me")
    public ReferralPage mine(
            Authentication actor,
            @RequestParam(defaultValue = "0") @Min(0) @Max(100000) int page,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int limit) {
        return referrals.mine(user(actor), page, limit);
    }

    @GetMapping("/referrals/{id}")
    public OwnerReferral mine(Authentication actor, @PathVariable UUID id) {
        return referrals.mine(user(actor), id);
    }

    @GetMapping("/referrals/{id}/cv")
    public Download ownCv(Authentication actor, @PathVariable UUID id) {
        return referrals.ownCvDownload(user(actor), id);
    }

    @GetMapping("/admin/referrals")
    @PreAuthorize(ADMINISTRATOR)
    public HrReferralPage review(
            @RequestParam(required = false) UUID vacancyId,
            @RequestParam(required = false) ReferralStatus status,
            @RequestParam(defaultValue = "0") @Min(0) @Max(100000) int page,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int limit) {
        return referrals.review(vacancyId, status, page, limit);
    }

    @GetMapping("/admin/referrals/{id}")
    @PreAuthorize(ADMINISTRATOR)
    public HrReferral review(@PathVariable UUID id) {
        return referrals.review(id);
    }

    @PostMapping("/admin/referrals/{id}/status")
    @PreAuthorize(ADMINISTRATOR)
    public HrReferral decide(Authentication actor, @PathVariable UUID id, @Valid @RequestBody ReviewInput input) {
        return referrals.decide(user(actor), id, input);
    }

    @GetMapping("/admin/referrals/{id}/cv")
    @PreAuthorize(ADMINISTRATOR)
    public Download reviewCv(@PathVariable UUID id) {
        return referrals.reviewCvDownload(id);
    }

    @PutMapping("/admin/referrers")
    @PreAuthorize("hasRole('SYSTEM_ADMIN')")
    public ResponseEntity<Void> reconcile(@Valid @RequestBody ReferrerSnapshot snapshot) {
        referrers.reconcile(snapshot);
        return ResponseEntity.noContent().build();
    }
}
