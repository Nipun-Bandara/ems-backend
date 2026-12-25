package com.ems.document_service.letter;

import com.ems.document_service.employee.EmployeeProjection.Employee;
import java.time.Instant;
import java.util.*;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The placeholder catalog and the employment-fact snapshot. Facts come only from the employee
 * projection, which holds what the source services published; a fact the projection lacks is
 * reported missing, never filled in. Each snapshotted fact keeps its source stream and that
 * stream's version time, so reviewers can see how fresh it is.
 */
public final class LetterFacts {
    private LetterFacts() {}

    public static final Pattern PLACEHOLDER = Pattern.compile("\\{\\{\\s*([a-zA-Z.]+)\\s*}}");

    public record Fact(String value, String source, Instant asOf) {}

    public record Snapshot(Map<String, Fact> facts, List<String> missing, Instant takenAt) {}

    private record Def(
            String label, String source, Function<Employee, String> value, Function<Employee, Instant> asOf) {}

    private static final Map<String, Def> EMPLOYEE = new LinkedHashMap<>();

    static {
        EMPLOYEE.put(
                "employee.fullName",
                new Def(
                        "Full name",
                        "employee-service profile",
                        e -> e.firstName() == null || e.lastName() == null ? null : e.firstName() + " " + e.lastName(),
                        Employee::profileAsOf));
        EMPLOYEE.put(
                "employee.firstName",
                new Def("First name", "employee-service profile", Employee::firstName, Employee::profileAsOf));
        EMPLOYEE.put(
                "employee.lastName",
                new Def("Last name", "employee-service profile", Employee::lastName, Employee::profileAsOf));
        EMPLOYEE.put(
                "employee.joinDate",
                new Def(
                        "Join date",
                        "employee-service profile",
                        e -> e.joinDate() == null ? null : e.joinDate().toString(),
                        Employee::profileAsOf));
        EMPLOYEE.put(
                "employee.employmentStatus",
                new Def(
                        "Employment status",
                        "identity account",
                        e -> e.active() == null ? null : e.active() ? "ACTIVE" : "INACTIVE",
                        Employee::identityAsOf));
        EMPLOYEE.put(
                "employee.email", new Def("Work email", "identity account", Employee::email, Employee::identityAsOf));
        EMPLOYEE.put(
                "employee.designationId",
                new Def(
                        "Designation (id)",
                        "employee-service profile",
                        e -> e.designationId() == null
                                ? null
                                : e.designationId().toString(),
                        Employee::profileAsOf));
        EMPLOYEE.put(
                "employee.departmentId",
                new Def(
                        "Department (id)",
                        "identity assignment",
                        e -> e.departmentId() == null ? null : e.departmentId().toString(),
                        Employee::assignmentAsOf));
    }

    /** Placeholders filled at generation time from the request or the issue, not from employment facts. */
    public static final Map<String, String> OTHER = Map.of(
            "request.recipient", "Recipient (from the request)",
            "request.purpose", "Purpose (from the request)",
            "letter.date", "Issue date (set when the letter is issued)");

    public record Placeholder(String name, String label, String source) {}

    public static List<Placeholder> catalog() {
        var out = new ArrayList<Placeholder>();
        EMPLOYEE.forEach((k, d) -> out.add(new Placeholder(k, d.label(), d.source())));
        OTHER.forEach((k, v) -> out.add(new Placeholder(k, v, "request")));
        out.sort(Comparator.comparing(Placeholder::name));
        return out;
    }

    public static boolean known(String name) {
        return EMPLOYEE.containsKey(name) || OTHER.containsKey(name);
    }

    public static boolean employmentFact(String name) {
        return EMPLOYEE.containsKey(name);
    }

    public static String label(String name) {
        Def d = EMPLOYEE.get(name);
        return d != null ? d.label() : OTHER.getOrDefault(name, name);
    }

    /** Every placeholder in the body, in first-appearance order. */
    public static List<String> placeholders(String body) {
        var out = new LinkedHashSet<String>();
        Matcher m = PLACEHOLDER.matcher(body);
        while (m.find()) out.add(m.group(1));
        return List.copyOf(out);
    }

    /** Snapshot of the employment facts a template needs; absent employee = every fact missing. */
    public static Snapshot snapshot(Optional<Employee> employee, Collection<String> placeholders, Instant now) {
        var facts = new LinkedHashMap<String, Fact>();
        var missing = new ArrayList<String>();
        for (String name : placeholders) {
            Def d = EMPLOYEE.get(name);
            if (d == null) continue;
            String value = employee.map(d.value()).orElse(null);
            Instant asOf = employee.map(d.asOf()).orElse(null);
            if (value == null || value.isBlank() || asOf == null) missing.add(name);
            else facts.put(name, new Fact(value, d.source(), asOf));
        }
        return new Snapshot(facts, missing, now);
    }
}
