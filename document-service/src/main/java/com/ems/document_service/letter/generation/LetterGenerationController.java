package com.ems.document_service.letter.generation;

import static com.ems.document_service.document.DocumentController.actor;

import com.ems.document_service.letter.generation.LetterDraftGenerator.Kind;
import com.ems.document_service.letter.generation.LetterGenerationService.Overview;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

/** HR draft generation, editing and approval. Under /letters/review, so HR-only by URL rule too. */
@RestController
@PreAuthorize("hasAnyRole('HR_MANAGER','SYSTEM_ADMIN')")
public class LetterGenerationController {
    public record GenerateBody(
            @PositiveOrZero long version, @NotNull Kind generator) {}

    public record EditBody(
            @PositiveOrZero long version,
            @NotNull @Size(max = 40000) String body) {}

    public record ApproveBody(@PositiveOrZero long version) {}

    private final LetterGenerationService generation;

    public LetterGenerationController(LetterGenerationService generation) {
        this.generation = generation;
    }

    private static ResponseEntity<Overview> noStore(Overview body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }

    @GetMapping("/api/documents/letters/review/{id}/generation")
    public ResponseEntity<Overview> overview(Authentication a, @PathVariable UUID id) {
        return noStore(generation.overview(actor(a), id));
    }

    @PostMapping("/api/documents/letters/review/{id}/generate")
    public ResponseEntity<Overview> generate(
            Authentication a, @PathVariable UUID id, @Valid @RequestBody GenerateBody body) {
        return ResponseEntity.accepted()
                .cacheControl(CacheControl.noStore())
                .body(generation.generate(actor(a), id, body.version(), body.generator()));
    }

    @PostMapping("/api/documents/letters/review/{id}/drafts/{draftId}/edit")
    public ResponseEntity<Overview> edit(
            Authentication a, @PathVariable UUID id, @PathVariable UUID draftId, @Valid @RequestBody EditBody body) {
        return noStore(generation.edit(actor(a), id, draftId, body.version(), body.body()));
    }

    @PostMapping("/api/documents/letters/review/{id}/drafts/{draftId}/approve")
    public ResponseEntity<Overview> approve(
            Authentication a, @PathVariable UUID id, @PathVariable UUID draftId, @Valid @RequestBody ApproveBody body) {
        return noStore(generation.approve(actor(a), id, draftId, body.version()));
    }
}
