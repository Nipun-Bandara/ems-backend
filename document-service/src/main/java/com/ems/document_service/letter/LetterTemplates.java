package com.ems.document_service.letter;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/** HR-managed, versioned templates. A save never edits a version; it adds the next one. */
@Service
public class LetterTemplates {
    public record Template(
            UUID id,
            LetterType type,
            int version,
            String title,
            String body,
            List<String> placeholders,
            long createdBy,
            Instant createdAt) {}

    private final JdbcTemplate jdbc;

    public LetterTemplates(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<Template> all() {
        return jdbc.query("SELECT * FROM letter_template ORDER BY letter_type, version DESC", LetterTemplates::map);
    }

    public Optional<Template> current(LetterType type) {
        return jdbc
                .query(
                        "SELECT * FROM letter_template WHERE letter_type=? ORDER BY version DESC LIMIT 1",
                        LetterTemplates::map,
                        type.name())
                .stream()
                .findFirst();
    }

    public Template get(UUID id) {
        return jdbc.query("SELECT * FROM letter_template WHERE id=?", LetterTemplates::map, id).stream()
                .findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Template not found"));
    }

    /**
     * Validates and stores the next version. Every placeholder must be in the catalog and the
     * type's required placeholders must all be used. A concurrent save of the same type loses
     * on the (type, version) key and gets 409 instead of overwriting.
     */
    @Transactional
    public Template save(LetterType type, String title, String body, long actor) {
        if (title == null || title.isBlank() || title.strip().length() > 200)
            throw bad("Title is required (at most 200 characters)");
        if (body == null || body.isBlank() || body.length() > 20_000)
            throw bad("Body is required (at most 20000 characters)");
        if (body.chars().anyMatch(c -> Character.isISOControl(c) && c != '\n' && c != '\t' && c != '\r'))
            throw bad("Body contains control characters");
        // Every {{ ... }} must be a well-formed placeholder: no half-written or unknown tags.
        long opens = body.split("\\{\\{", -1).length - 1L;
        List<String> used = LetterFacts.placeholders(body);
        long matches = LetterFacts.PLACEHOLDER.matcher(body).results().count();
        if (opens != matches) throw bad("Malformed placeholder: use {{name}} exactly");
        var unknown = used.stream().filter(p -> !LetterFacts.known(p)).toList();
        if (!unknown.isEmpty()) throw bad("Unknown placeholders: " + String.join(", ", unknown));
        var absent = type.requiredPlaceholders().stream()
                .filter(p -> !used.contains(p))
                .sorted()
                .toList();
        if (!absent.isEmpty()) throw bad("Required placeholders missing: " + String.join(", ", absent));
        int next = jdbc.queryForObject(
                "SELECT coalesce(max(version),0)+1 FROM letter_template WHERE letter_type=?",
                Integer.class,
                type.name());
        UUID id = UUID.randomUUID();
        try {
            jdbc.update(
                    "INSERT INTO letter_template(id,letter_type,version,title,body,placeholders,created_by) VALUES (?,?,?,?,?,?,?)",
                    ps -> {
                        ps.setObject(1, id);
                        ps.setString(2, type.name());
                        ps.setInt(3, next);
                        ps.setString(4, title.strip());
                        ps.setString(5, body);
                        ps.setArray(6, ps.getConnection().createArrayOf("text", used.toArray()));
                        ps.setLong(7, actor);
                    });
        } catch (org.springframework.dao.DuplicateKeyException e) {
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT, "Another version was saved at the same time; reload");
        }
        return get(id);
    }

    private static ResponseStatusException bad(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }

    static Template map(ResultSet r, int n) throws SQLException {
        return new Template(
                r.getObject("id", UUID.class),
                LetterType.valueOf(r.getString("letter_type")),
                r.getInt("version"),
                r.getString("title"),
                r.getString("body"),
                List.of((String[]) r.getArray("placeholders").getArray()),
                r.getLong("created_by"),
                r.getTimestamp("created_at").toInstant());
    }
}
