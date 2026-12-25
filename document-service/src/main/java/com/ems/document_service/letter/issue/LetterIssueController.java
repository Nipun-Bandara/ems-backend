package com.ems.document_service.letter.issue;

import static com.ems.document_service.document.DocumentController.actor;

import com.ems.document_service.document.DocumentService;
import com.ems.document_service.letter.issue.LetterIssueService.Issued;
import com.ems.document_service.letter.issue.LetterIssueService.PdfOverview;
import com.ems.document_service.letter.issue.LetterIssueService.Preview;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

/**
 * PDF preparation, preview and issue (HR, under /letters/review), and the issued letter for its
 * owner and HR. Signed URLs are only produced after these permission checks.
 */
@RestController
public class LetterIssueController {
    public record PrepareBody(
            @PositiveOrZero long version, @NotNull UUID draftId) {}

    public record IssueBody(
            @PositiveOrZero long version, @NotNull UUID renderId) {}

    private final LetterIssueService issue;

    public LetterIssueController(LetterIssueService issue) {
        this.issue = issue;
    }

    private static <T> ResponseEntity<T> noStore(T body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }

    @GetMapping("/api/documents/letters/review/{id}/pdf")
    @PreAuthorize("hasAnyRole('HR_MANAGER','SYSTEM_ADMIN')")
    public ResponseEntity<PdfOverview> overview(Authentication a, @PathVariable UUID id) {
        return noStore(issue.overview(actor(a), id));
    }

    @PostMapping("/api/documents/letters/review/{id}/pdf")
    @PreAuthorize("hasAnyRole('HR_MANAGER','SYSTEM_ADMIN')")
    public ResponseEntity<PdfOverview> prepare(
            Authentication a, @PathVariable UUID id, @Valid @RequestBody PrepareBody body) {
        return ResponseEntity.accepted()
                .cacheControl(CacheControl.noStore())
                .body(issue.prepare(actor(a), id, body.version(), body.draftId()));
    }

    @GetMapping("/api/documents/letters/review/{id}/pdf/{renderId}/preview")
    @PreAuthorize("hasAnyRole('HR_MANAGER','SYSTEM_ADMIN')")
    public ResponseEntity<Preview> preview(Authentication a, @PathVariable UUID id, @PathVariable UUID renderId) {
        return noStore(issue.preview(actor(a), id, renderId));
    }

    @PostMapping("/api/documents/letters/review/{id}/issue")
    @PreAuthorize("hasAnyRole('HR_MANAGER','SYSTEM_ADMIN')")
    public ResponseEntity<PdfOverview> issue(
            Authentication a, @PathVariable UUID id, @Valid @RequestBody IssueBody body) {
        return noStore(issue.issue(actor(a), id, body.version(), body.renderId()));
    }

    @GetMapping("/api/documents/letters/{id}/issued")
    public ResponseEntity<Issued> issued(Authentication a, @PathVariable UUID id) {
        return noStore(issue.issuedFor(actor(a), id));
    }

    @GetMapping("/api/documents/letters/{id}/issued/download")
    public ResponseEntity<DocumentService.Download> download(Authentication a, @PathVariable UUID id) {
        return noStore(issue.download(actor(a), id));
    }
}
