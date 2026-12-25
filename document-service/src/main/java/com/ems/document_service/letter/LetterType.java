package com.ems.document_service.letter;

import java.util.Set;

/** Letter kinds an employee may request, with the placeholders every template of the type must use. */
public enum LetterType {
    EMPLOYMENT_CONFIRMATION(
            "Employment confirmation",
            Set.of("employee.fullName", "employee.joinDate", "employee.employmentStatus", "request.recipient")),
    SERVICE_LETTER("Service letter", Set.of("employee.fullName", "employee.joinDate", "request.recipient"));

    private final String label;
    private final Set<String> required;

    LetterType(String label, Set<String> required) {
        this.label = label;
        this.required = required;
    }

    public String label() {
        return label;
    }

    public Set<String> requiredPlaceholders() {
        return required;
    }
}
