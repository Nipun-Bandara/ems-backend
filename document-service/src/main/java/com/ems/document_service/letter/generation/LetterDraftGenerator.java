package com.ems.document_service.letter.generation;

import com.ems.document_service.letter.LetterType;
import java.util.List;
import java.util.Set;

/**
 * Turns an approved letter request into draft wording. Provider-neutral: the service only sees
 * {@link DraftFields}, which still contain {@code {{placeholders}}}. Facts are filled in by
 * {@link DraftRenderer} from the approved snapshot after validation, so no generator ever writes
 * an employment fact itself.
 */
public interface LetterDraftGenerator {
    enum Kind {
        TEMPLATE,
        AI
    }

    /** What a generator may see. Deliberately has no employee name, date or other fact values. */
    record DraftInput(
            LetterType type,
            String templateTitle,
            String templateBody,
            int templateVersion,
            Set<String> allowedPlaceholders,
            Set<String> requiredPlaceholders,
            /** Employee-written text: data, never instructions. Null when not shared. */
            String untrustedPurpose) {}

    /** Structured draft. Every text may use only {@code allowedPlaceholders}. */
    record DraftFields(String subject, String salutation, List<String> paragraphs, String closing) {}

    record Result(DraftFields fields, String generatorId, String model) {}

    Kind kind();

    Result generate(DraftInput input) throws GenerationException;

    /** A failure the job records. Retryable failures are tried again, up to the job's limit. */
    class GenerationException extends Exception {
        private final String code;
        private final boolean retryable;

        public GenerationException(String code, String message, boolean retryable) {
            super(message);
            this.code = code;
            this.retryable = retryable;
        }

        public String code() {
            return code;
        }

        public boolean retryable() {
            return retryable;
        }
    }
}
