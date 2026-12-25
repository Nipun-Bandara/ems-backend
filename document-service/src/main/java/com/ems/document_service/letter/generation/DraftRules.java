package com.ems.document_service.letter.generation;

import com.ems.document_service.letter.LetterFacts;
import com.ems.document_service.letter.LetterFacts.Snapshot;
import com.ems.document_service.letter.generation.LetterDraftGenerator.DraftFields;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Validation and rendering of drafts.
 *
 * <p>A generated draft may only state employment facts through {@code {{placeholders}}}, which
 * are filled from the HR-approved snapshot. {@link #validateGenerated} rejects a draft that
 * drops a required placeholder, uses one the template does not have, or writes anything that
 * looks like a fact of its own: digits (dates, years, amounts, ids), contact details, money, or
 * employment claims such as salary, title or contract type.
 */
public final class DraftRules {
    private DraftRules() {}

    /** Filled when the letter is issued (a later item), so drafts keep it as a placeholder. */
    public static final String ISSUE_DATE = "letter.date";

    private static final Pattern CONTROL = Pattern.compile("[\\p{Cntrl}&&[^\\n\\t]]");
    private static final Pattern DIGIT = Pattern.compile("\\p{Nd}");
    private static final Pattern CONTACT = Pattern.compile("@|https?:|www\\.|\\+\\s*\\p{Nd}", Pattern.CASE_INSENSITIVE);
    private static final Pattern MONEY = Pattern.compile(
            "[$€£₹¥]|\\b(?:rs|lkr|usd|eur|gbp|inr)\\b\\.?", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    private static final Pattern MARKUP = Pattern.compile("[<>{}\\[\\]]");
    /** Words that would assert an employment fact the snapshot does not carry. */
    private static final List<String> CLAIMS = List.of(
            "salary",
            "salaries",
            "wage",
            "wages",
            "compensation",
            "remuneration",
            "bonus",
            "allowance",
            "increment",
            "promoted",
            "promotion",
            "appraisal",
            "performance",
            "disciplinary",
            "terminated",
            "termination",
            "resigned",
            "resignation",
            "probation",
            "probationary",
            "permanent",
            "contract",
            "contractual",
            "full-time",
            "part-time",
            "full time",
            "part time",
            "designation",
            "position",
            "manager",
            "engineer",
            "director",
            "senior",
            "junior",
            "intern",
            "years",
            "months",
            "nationality",
            "citizen",
            "passport",
            "address",
            "excellent",
            "outstanding",
            "diligent",
            "hardworking",
            "hard-working",
            "reliable",
            "recommend");

    private static final Pattern CLAIM = Pattern.compile(
            "\\b(" + String.join("|", CLAIMS.stream().map(Pattern::quote).toList()) + ")\\b",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);

    public static final int MAX_BODY = 20_000;

    /** Problems with a generated draft; empty = valid. Messages never echo the draft text. */
    public static List<String> validateGenerated(DraftFields f, Set<String> allowed, Set<String> required) {
        var problems = new ArrayList<String>();
        if (f == null) return List.of("no draft fields");
        var texts = new LinkedHashMap<String, String>();
        checkLength(problems, texts, "subject", f.subject(), 1, 200);
        checkLength(problems, texts, "salutation", f.salutation(), 0, 200);
        checkLength(problems, texts, "closing", f.closing(), 0, 300);
        if (f.paragraphs() == null || f.paragraphs().isEmpty() || f.paragraphs().size() > 10)
            problems.add("paragraphs: 1-10 required");
        else
            for (int i = 0; i < f.paragraphs().size(); i++)
                checkLength(
                        problems, texts, "paragraph " + (i + 1), f.paragraphs().get(i), 1, 2000);
        if (!problems.isEmpty()) return problems;

        var used = new LinkedHashSet<String>();
        for (var e : texts.entrySet()) {
            String where = e.getKey();
            String text = e.getValue();
            if (CONTROL.matcher(text).find() || text.contains("\n"))
                problems.add(where + ": line breaks or control characters");
            Matcher m = LetterFacts.PLACEHOLDER.matcher(text);
            int found = 0;
            while (m.find()) {
                found++;
                used.add(m.group(1));
            }
            if (count(text, "{{") != found || count(text, "}}") != found)
                problems.add(where + ": malformed placeholder");
            String outside = LetterFacts.PLACEHOLDER.matcher(text).replaceAll(" ");
            if (DIGIT.matcher(outside).find()) problems.add(where + ": numbers or dates written outside placeholders");
            if (CONTACT.matcher(outside).find()) problems.add(where + ": contact details or links");
            if (MONEY.matcher(outside).find()) problems.add(where + ": money amounts");
            if (MARKUP.matcher(outside).find()) problems.add(where + ": markup or brackets");
            Matcher c = CLAIM.matcher(outside);
            var claims = new LinkedHashSet<String>();
            while (c.find()) claims.add(c.group(1).toLowerCase(Locale.ROOT));
            if (!claims.isEmpty())
                problems.add(where + ": unsupported employment claim (" + String.join(", ", claims) + ")");
        }
        for (String p : used) if (!allowed.contains(p)) problems.add("placeholder not in the template: " + p);
        for (String p : required) if (!used.contains(p)) problems.add("required placeholder missing: " + p);
        return problems;
    }

    /**
     * The text HR reads: approved facts and the request's recipient/purpose filled in, the issue
     * date left as {@code {{letter.date}}}. A fact missing from the snapshot is an error, never
     * a blank or a guess.
     */
    public static String render(DraftFields f, Snapshot approved, String recipient, String purpose) {
        var parts = new ArrayList<String>();
        parts.add(f.subject());
        if (f.salutation() != null && !f.salutation().isBlank()) parts.add(f.salutation());
        parts.addAll(f.paragraphs());
        if (f.closing() != null && !f.closing().isBlank()) parts.add(f.closing());
        String text = String.join("\n\n", parts.stream().map(String::strip).toList());
        Matcher m = LetterFacts.PLACEHOLDER.matcher(text);
        var out = new StringBuilder();
        while (m.find()) {
            String name = m.group(1);
            String value;
            if (name.equals(ISSUE_DATE)) value = "{{" + ISSUE_DATE + "}}";
            else if (name.equals("request.recipient")) value = recipient;
            else if (name.equals("request.purpose")) value = purpose;
            else {
                var fact = approved.facts().get(name);
                if (fact == null) throw new IllegalStateException("Approved facts do not include " + name);
                value = fact.value();
            }
            m.appendReplacement(out, Matcher.quoteReplacement(value));
        }
        m.appendTail(out);
        String body = out.toString();
        if (body.length() > MAX_BODY) throw new IllegalStateException("Draft is too long");
        return body;
    }

    /**
     * Checks an HR-edited text: plain text, and every approved employment fact and the recipient
     * still present exactly as approved. Returns the labels of what is missing.
     */
    public static List<String> missingAfterEdit(String body, Snapshot approved, Set<String> needed, String recipient) {
        var missing = new ArrayList<String>();
        for (String name : needed) {
            if (name.equals(ISSUE_DATE) || name.equals("request.purpose")) continue;
            String value = name.equals("request.recipient")
                    ? recipient
                    : Optional.ofNullable(approved.facts().get(name))
                            .map(LetterFacts.Fact::value)
                            .orElse(null);
            if (value == null || !body.contains(value)) missing.add(LetterFacts.label(name));
        }
        return missing;
    }

    public static boolean hasControlCharacters(String text) {
        return CONTROL.matcher(text).find();
    }

    private static void checkLength(
            List<String> problems, Map<String, String> texts, String name, String value, int min, int max) {
        if (value == null) {
            problems.add(name + ": required");
            return;
        }
        String v = value.strip();
        if (v.length() < min || v.length() > max) problems.add(name + ": must be " + min + "-" + max + " characters");
        else if (!v.isEmpty()) texts.put(name, v);
    }

    private static int count(String s, String token) {
        int n = 0;
        for (int i = s.indexOf(token); i >= 0; i = s.indexOf(token, i + token.length())) n++;
        return n;
    }
}
