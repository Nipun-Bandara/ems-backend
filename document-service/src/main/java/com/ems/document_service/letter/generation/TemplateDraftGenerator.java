package com.ems.document_service.letter.generation;

import java.util.Arrays;
import org.springframework.stereotype.Component;

/**
 * Deterministic generator: the HR-approved template version, split into paragraphs, exactly as
 * written. No network, no model. It is the default and always available, including when the AI
 * provider is down or turned off.
 */
@Component
public class TemplateDraftGenerator implements LetterDraftGenerator {
    public static final String ID = "template";

    @Override
    public Kind kind() {
        return Kind.TEMPLATE;
    }

    @Override
    public Result generate(DraftInput input) {
        var paragraphs = Arrays.stream(
                        input.templateBody().replace("\r\n", "\n").split("\\n\\s*\\n"))
                .map(String::strip)
                .filter(p -> !p.isEmpty())
                .toList();
        return new Result(
                new DraftFields(input.templateTitle(), "", paragraphs, ""), ID + "-v" + input.templateVersion(), null);
    }
}
