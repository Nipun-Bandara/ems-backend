package com.ems.document_service.letter;

import static com.ems.document_service.document.DocumentController.actor;

import com.ems.document_service.letter.LetterService.*;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

@RestController
public class LetterController {
    public record CreateRequest(
            LetterType type,
            @Size(max = 2000) String purpose,
            @Size(max = 2000) String recipient) {}

    public record VersionBody(@PositiveOrZero long version) {}

    public record RejectBody(
            @PositiveOrZero long version, @Size(max = 2000) String reason) {}

    public record TemplateBody(
            @NotNull LetterType type,
            @Size(max = 1000) String title,
            @Size(max = 40000) String body) {}

    public record ReviewerBody(
            @NotNull Boolean active, @NotNull Instant asOf) {}

    private final LetterService letters;
    private final LetterTemplates templates;

    public LetterController(LetterService letters, LetterTemplates templates) {
        this.letters = letters;
        this.templates = templates;
    }

    private static <T> ResponseEntity<T> noStore(T body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }

    // ---- employee ---------------------------------------------------------------------------

    @GetMapping("/api/documents/letters/permissions")
    public ResponseEntity<Permissions> permissions(Authentication a) {
        return noStore(letters.permissions(actor(a)));
    }

    @PostMapping("/api/documents/letters")
    public ResponseEntity<LetterRequest> create(Authentication a, @Valid @RequestBody CreateRequest body) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .cacheControl(CacheControl.noStore())
                .body(letters.create(actor(a), body.type(), body.purpose(), body.recipient()));
    }

    @GetMapping("/api/documents/letters/me")
    public ResponseEntity<LetterPage> mine(
            Authentication a,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int limit) {
        return noStore(letters.mine(actor(a), page, limit));
    }

    @GetMapping("/api/documents/letters/{id}")
    public ResponseEntity<LetterRequest> detail(Authentication a, @PathVariable UUID id) {
        return noStore(letters.detail(actor(a), id));
    }

    @PostMapping("/api/documents/letters/{id}/cancel")
    public LetterRequest cancel(Authentication a, @PathVariable UUID id, @Valid @RequestBody VersionBody body) {
        return letters.cancel(actor(a), id, body.version());
    }

    // ---- HR review --------------------------------------------------------------------------

    @GetMapping("/api/documents/letters/review")
    @PreAuthorize("hasAnyRole('HR_MANAGER','SYSTEM_ADMIN')")
    public ResponseEntity<LetterPage> queue(
            Authentication a,
            @RequestParam(required = false) LetterStatus status,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int limit) {
        return noStore(letters.reviewQueue(actor(a), status, page, limit));
    }

    @PostMapping("/api/documents/letters/review/{id}/approve")
    @PreAuthorize("hasAnyRole('HR_MANAGER','SYSTEM_ADMIN')")
    public LetterRequest approve(Authentication a, @PathVariable UUID id, @Valid @RequestBody VersionBody body) {
        return letters.approve(actor(a), id, body.version());
    }

    @PostMapping("/api/documents/letters/review/{id}/reject")
    @PreAuthorize("hasAnyRole('HR_MANAGER','SYSTEM_ADMIN')")
    public LetterRequest reject(Authentication a, @PathVariable UUID id, @Valid @RequestBody RejectBody body) {
        return letters.reject(actor(a), id, body.version(), body.reason());
    }

    // ---- templates (HR) ---------------------------------------------------------------------

    @GetMapping("/api/documents/letters/templates")
    @PreAuthorize("hasAnyRole('HR_MANAGER','SYSTEM_ADMIN')")
    public ResponseEntity<List<LetterTemplates.Template>> templates() {
        return noStore(templates.all());
    }

    @GetMapping("/api/documents/letters/templates/placeholders")
    @PreAuthorize("hasAnyRole('HR_MANAGER','SYSTEM_ADMIN')")
    public List<LetterFacts.Placeholder> placeholders() {
        return LetterFacts.catalog();
    }

    @PostMapping("/api/documents/letters/templates")
    @PreAuthorize("hasAnyRole('HR_MANAGER','SYSTEM_ADMIN')")
    public ResponseEntity<LetterTemplates.Template> saveTemplate(
            Authentication a, @Valid @RequestBody TemplateBody body) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(templates.save(body.type(), body.title(), body.body(), actor(a).userId()));
    }

    // ---- reviewer replica (SYSTEM_ADMIN) ----------------------------------------------------

    @PutMapping("/api/documents/admin/reviewers/{userId}")
    @PreAuthorize("hasRole('SYSTEM_ADMIN')")
    public ResponseEntity<Void> reviewer(@PathVariable long userId, @Valid @RequestBody ReviewerBody body) {
        if (userId <= 0) return ResponseEntity.badRequest().build();
        letters.reviewer(userId, body.active(), body.asOf());
        return ResponseEntity.noContent().build();
    }
}
