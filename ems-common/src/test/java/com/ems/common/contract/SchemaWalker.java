package com.ems.common.contract;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import tools.jackson.databind.JsonNode;

/**
 * Finds what a schema says about one field, following {@code $ref} (to another file or within the
 * same document) and {@code allOf}, the only composition the EMS contracts use for objects.
 * Used to check consumer fixtures: a field a consumer reads must be declared, required on the
 * way down, and of the type the consumer expects.
 */
final class SchemaWalker {
    /** A schema node and the document it lives in, for resolving its refs. */
    record Located(Path file, JsonNode doc, JsonNode node) {}

    /** What the schema allows at one field. */
    record Field(Set<String> types, Set<String> formats, boolean hasEnum, boolean nullable, boolean required) {}

    private SchemaWalker() {}

    static Located root(Path file) {
        JsonNode doc = Contracts.read(file);
        return new Located(file, doc, doc);
    }

    static Located at(Path file, String pointer) {
        JsonNode doc = Contracts.read(file);
        JsonNode node = doc.at(pointer);
        if (node.isMissingNode()) throw new IllegalArgumentException(pointer + " not in " + file);
        return new Located(file, doc, node);
    }

    /** The field at a JSON pointer such as /payload/request/status; null if it is not declared. */
    static Field field(Located schema, String pointer) {
        String[] segments = pointer.substring(1).split("/");
        List<Located> current = List.of(schema);
        boolean required = true;
        for (String segment : segments) {
            List<Located> next = new ArrayList<>();
            boolean requiredHere = false;
            for (Located l : current) {
                for (Located part : flatten(l)) {
                    JsonNode prop = part.node().path("properties").path(segment);
                    if (!prop.isMissingNode()) next.add(new Located(part.file(), part.doc(), prop));
                    for (JsonNode r : part.node().path("required")) {
                        if (r.asString().equals(segment)) requiredHere = true;
                    }
                }
            }
            if (next.isEmpty()) return null;
            required &= requiredHere;
            current = next;
        }
        Set<String> types = new LinkedHashSet<>();
        Set<String> formats = new LinkedHashSet<>();
        boolean hasEnum = false;
        boolean nullable = false;
        for (Located l : current) {
            for (Located part : flatten(l)) {
                JsonNode n = part.node();
                JsonNode type = n.path("type");
                if (type.isString()) types.add(type.asString());
                for (JsonNode t : type) types.add(t.asString());
                if (n.has("format")) formats.add(n.get("format").asString());
                if (n.has("enum") || n.has("const")) {
                    hasEnum = true;
                    JsonNode values = n.has("enum") ? n.get("enum") : n.get("const");
                    if (values.isString()) types.add("string");
                    for (JsonNode v : values) {
                        if (v.isString()) types.add("string");
                        else if (v.isNull()) nullable = true;
                    }
                }
                if (n.path("nullable").asBoolean(false)) nullable = true;
            }
        }
        if (types.remove("null")) nullable = true;
        return new Field(types, formats, hasEnum, nullable, required);
    }

    /**
     * Whether a field satisfies what a consumer expects: "uuid", "date", "date-time", "integer",
     * "string", "boolean", "array", "object" or "enum", with "|null" when the consumer copes
     * with null. Returns the problem, or null when compatible.
     */
    static String incompatibility(Field f, String expected) {
        if (f == null) return "not declared";
        boolean consumerTakesNull = expected.endsWith("|null");
        String base = consumerTakesNull ? expected.substring(0, expected.length() - 5) : expected;
        if (!consumerTakesNull && !f.required()) return "consumer needs it, but it is not required";
        if (!consumerTakesNull && f.nullable()) return "may be null, but the consumer does not handle null";
        return switch (base) {
            case "uuid", "date", "date-time" ->
                f.types().equals(Set.of("string")) && f.formats().contains(base)
                        ? null
                        : "expected string/" + base + ", schema has " + f.types() + " " + f.formats();
            case "enum" -> f.hasEnum() ? null : "expected an enum, schema has no enum or const";
            case "integer", "string", "boolean", "array", "object" ->
                f.types().equals(Set.of(base)) ? null : "expected " + base + ", schema has " + f.types();
            default -> "unknown expected type " + expected;
        };
    }

    /** The node itself plus everything it pulls in through $ref and allOf. */
    private static List<Located> flatten(Located l) {
        List<Located> out = new ArrayList<>();
        Located resolved = deref(l);
        out.add(resolved);
        for (JsonNode part : resolved.node().path("allOf")) {
            out.addAll(flatten(new Located(resolved.file(), resolved.doc(), part)));
        }
        return out;
    }

    private static Located deref(Located l) {
        Located cur = l;
        for (int i = 0; i < 16 && cur.node().has("$ref"); i++) {
            String ref = cur.node().get("$ref").asString();
            int hash = ref.indexOf('#');
            String filePart = hash < 0 ? ref : ref.substring(0, hash);
            String pointer = hash < 0 ? "" : ref.substring(hash + 1);
            Path file = filePart.isEmpty()
                    ? cur.file()
                    : cur.file().resolveSibling(filePart).normalize();
            JsonNode doc = filePart.isEmpty() ? cur.doc() : Contracts.read(file);
            JsonNode node = pointer.isEmpty() ? doc : doc.at(pointer);
            if (node.isMissingNode()) throw new IllegalStateException("Unresolvable $ref " + ref + " in " + cur.file());
            cur = new Located(file, doc, node);
        }
        return cur;
    }
}
