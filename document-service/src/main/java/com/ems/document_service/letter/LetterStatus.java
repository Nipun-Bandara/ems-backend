package com.ems.document_service.letter;

import java.util.Map;
import java.util.Set;

/**
 * The full letter lifecycle. This item implements REQUESTED -> REJECTED / APPROVED_FOR_GENERATION
 * / CANCELLED; generation and issue items drive the rest through {@link #canMoveTo}.
 */
public enum LetterStatus {
    REQUESTED,
    REJECTED,
    APPROVED_FOR_GENERATION,
    GENERATING,
    DRAFT_READY,
    ISSUED,
    CANCELLED,
    GENERATION_FAILED;

    private static final Map<LetterStatus, Set<LetterStatus>> NEXT = Map.of(
            REQUESTED, Set.of(REJECTED, APPROVED_FOR_GENERATION, CANCELLED),
            APPROVED_FOR_GENERATION, Set.of(GENERATING, CANCELLED),
            GENERATING, Set.of(DRAFT_READY, GENERATION_FAILED),
            GENERATION_FAILED, Set.of(GENERATING, CANCELLED),
            DRAFT_READY, Set.of(ISSUED, GENERATING, CANCELLED),
            REJECTED, Set.of(),
            ISSUED, Set.of(),
            CANCELLED, Set.of());

    public boolean canMoveTo(LetterStatus next) {
        return NEXT.get(this).contains(next);
    }

    /** The owner may withdraw until generation starts. */
    public boolean ownerCancellable() {
        return this == REQUESTED || this == APPROVED_FOR_GENERATION;
    }

    public boolean terminal() {
        return NEXT.get(this).isEmpty();
    }
}
