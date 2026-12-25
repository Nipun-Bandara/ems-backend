package com.ems.document_service.document;

import com.ems.document_service.document.DocumentService.*;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.web.bind.annotation.*;

/** Read-only for employees; lifecycle changes for HR/admin. No upload or browse-by-key endpoint. */
@RestController
@RequestMapping("/api/documents")
public class DocumentController {
    public record StatusChange(
            @NotNull Status status,
            @PositiveOrZero long version,
            @Size(max = 300) String reason) {}

    public record HoldChange(
            boolean hold,
            @PositiveOrZero long version,
            @Size(max = 300) String reason) {}

    private final DocumentService documents;

    public DocumentController(DocumentService documents) {
        this.documents = documents;
    }

    public static Actor actor(Authentication a) {
        var roles =
                a.getAuthorities().stream().map(GrantedAuthority::getAuthority).toList();
        return new Actor(
                Long.parseLong(a.getName()), roles.contains("ROLE_HR_MANAGER"), roles.contains("ROLE_SYSTEM_ADMIN"));
    }

    private static <T> ResponseEntity<T> noStore(T body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }

    @GetMapping("/me")
    public ResponseEntity<DocumentPage> mine(
            Authentication a,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int limit,
            @RequestParam(required = false) Category category) {
        return noStore(documents.mine(actor(a).userId(), page, limit, category));
    }

    @GetMapping("/{id}")
    public ResponseEntity<Document> detail(Authentication a, @PathVariable UUID id) {
        return noStore(documents.detail(actor(a), id));
    }

    /** Same convention as claim receipts: GET returns a fresh short-lived signed URL. */
    @GetMapping("/{id}/download")
    public ResponseEntity<Download> download(Authentication a, @PathVariable UUID id) {
        return noStore(documents.download(actor(a), id));
    }

    @GetMapping("/admin/employees/{userId}/documents")
    @PreAuthorize("hasAnyRole('HR_MANAGER','SYSTEM_ADMIN')")
    public ResponseEntity<DocumentPage> forEmployee(
            Authentication a,
            @PathVariable long userId,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int limit,
            @RequestParam(required = false) Category category,
            @RequestParam(defaultValue = "false") boolean includeDeleted) {
        return noStore(documents.forEmployee(actor(a), userId, page, limit, category, includeDeleted));
    }

    @GetMapping("/admin/{id}/audit")
    @PreAuthorize("hasAnyRole('HR_MANAGER','SYSTEM_ADMIN')")
    public ResponseEntity<List<AuditEntry>> audit(Authentication a, @PathVariable UUID id) {
        return noStore(documents.auditTrail(actor(a), id));
    }

    @PatchMapping("/admin/{id}/status")
    @PreAuthorize("hasAnyRole('HR_MANAGER','SYSTEM_ADMIN')")
    public Document status(Authentication a, @PathVariable UUID id, @Valid @RequestBody StatusChange body) {
        return documents.setStatus(actor(a), id, body.status(), body.version(), body.reason());
    }

    @PutMapping("/admin/{id}/legal-hold")
    @PreAuthorize("hasRole('SYSTEM_ADMIN')")
    public Document legalHold(Authentication a, @PathVariable UUID id, @Valid @RequestBody HoldChange body) {
        return documents.legalHold(actor(a), id, body.hold(), body.version(), body.reason());
    }
}
