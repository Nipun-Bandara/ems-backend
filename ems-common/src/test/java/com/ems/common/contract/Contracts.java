package com.ems.common.contract;

import com.networknt.schema.SchemaRegistryConfig;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The checked-in contracts under {@code contracts/} (see {@code contracts/manifest.json} and
 * docs/contracts.md). Files are read from the working tree, never from a running server, so a
 * contract test fails on the change that broke it, in the same build.
 */
public final class Contracts {
    /** Base IRI the contracts are registered under for {@code $ref} resolution. */
    static final String BASE_IRI = "https://contracts.ems.local/";

    static final JsonMapper JSON = JsonMapper.builder().build();

    /** uuid, date and date-time are assertions here, not just annotations; types are strict. */
    static final SchemaRegistryConfig STRICT = SchemaRegistryConfig.builder()
            .formatAssertionsEnabled(true)
            .typeLoose(false)
            .build();

    private static volatile Path root;

    private Contracts() {}

    /** The ems-backend checkout: the nearest ancestor of the working directory with contracts/. */
    public static Path root() {
        Path r = root;
        if (r == null) {
            Path dir = Path.of("").toAbsolutePath();
            while (dir != null && !Files.isRegularFile(dir.resolve("contracts/manifest.json"))) {
                dir = dir.getParent();
            }
            if (dir == null) {
                throw new IllegalStateException(
                        "contracts/manifest.json not found above " + Path.of("").toAbsolutePath());
            }
            root = r = dir;
        }
        return r;
    }

    public static JsonNode manifest() {
        return read(root().resolve("contracts/manifest.json"));
    }

    /** The OpenAPI file the manifest lists under {@code name}, e.g. "leave". */
    public static Path openApiFile(String name) {
        JsonNode path = manifest().path("openapi").path(name);
        if (!path.isString()) throw new IllegalArgumentException("No OpenAPI contract named '" + name + "'");
        return root().resolve(path.asString());
    }

    public static Path eventsDir() {
        return root().resolve("contracts/events");
    }

    public static Path consumersDir() {
        return root().resolve("contracts/consumers");
    }

    public static JsonNode read(Path file) {
        return JSON.readTree(text(file));
    }

    public static String text(Path file) {
        try {
            return Files.readString(file);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static List<Path> jsonFiles(Path dir) {
        if (!Files.isDirectory(dir)) return List.of();
        try (Stream<Path> files = Files.walk(dir)) {
            return files.filter(f -> f.toString().endsWith(".json")).sorted().toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
