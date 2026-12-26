package com.ems.common.contract;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * Checks the checked-in contracts against each other, without any service running
 * (docs/contracts.md):
 *
 * <ul>
 *   <li>the manifest names every contract, and every named file exists and parses;
 *   <li>every event fixture validates against its schema version;
 *   <li>every field a consumer fixture says it reads is declared, required (unless the consumer
 *       handles null) and of the type it expects, so dropping or retyping a consumed field in a
 *       schema fails here, naming the consumer;
 *   <li>the schemas really enforce that: each consumed field, removed or retyped in a fixture, is
 *       rejected by the validator, while unknown additive fields are accepted.
 * </ul>
 */
class ContractCatalogTest {

    @Test
    void manifestNamesEveryContractAndEveryFileParses() {
        JsonNode manifest = Contracts.manifest();
        for (String name : manifest.path("openapi").propertyNames()) {
            Path file = Contracts.openApiFile(name);
            assertThat(file).as(name).isRegularFile();
            JsonNode spec = Contracts.read(file);
            assertThat(spec.path("openapi").asString()).as(name).matches("3\\.[01]\\.\\d+");
            assertThat(spec.path("paths").size()).as(name).isPositive();
            assertThat(OpenApiContract.of(name).spec()).isNotNull();
        }
        List<String> eventDirs = new ArrayList<>();
        try (Stream<Path> dirs = Files.list(Contracts.eventsDir())) {
            dirs.filter(Files::isDirectory)
                    .forEach(d -> eventDirs.add(d.getFileName().toString()));
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        assertThat(manifest.path("events").propertyNames())
                .as("every contracts/events/<type> is listed in the manifest, and the reverse")
                .containsExactlyInAnyOrderElementsOf(eventDirs);
        for (String type : manifest.path("events").propertyNames()) {
            for (JsonNode v : manifest.path("events").path(type).path("versions")) {
                assertThat(EventContract.schemaFile(type, v.asInt())).isRegularFile();
                EventContract.of(type, v.asInt());
            }
        }
    }

    @TestFactory
    Stream<DynamicTest> everyFixtureValidatesAgainstItsSchemaVersion() {
        List<DynamicTest> tests = new ArrayList<>();
        for (String type : Contracts.manifest().path("events").propertyNames()) {
            for (JsonNode v : Contracts.manifest().path("events").path(type).path("versions")) {
                EventContract contract = EventContract.of(type, v.asInt());
                contract.fixtures().forEach((name, fixture) -> {
                    if (!name.startsWith("v" + v.asInt() + "-")) return;
                    tests.add(DynamicTest.dynamicTest(type + "/" + name, () -> contract.assertValid(fixture)));
                });
            }
        }
        assertThat(tests).isNotEmpty();
        return tests.stream();
    }

    @TestFactory
    Stream<DynamicTest> everyConsumedFieldIsDeclaredRequiredAndTyped() {
        List<DynamicTest> tests = new ArrayList<>();
        for (Path file : Contracts.jsonFiles(Contracts.consumersDir())) {
            JsonNode consumer = Contracts.read(file);
            String who = consumer.path("consumer").asString();
            JsonNode events = consumer.path("events");
            for (String type : events.propertyNames()) {
                int version = events.path(type).path("version").asInt();
                var schema = SchemaWalker.root(EventContract.schemaFile(type, version));
                events.path(type)
                        .path("reads")
                        .properties()
                        .forEach(e -> tests.add(DynamicTest.dynamicTest(
                                file.getFileName() + " " + type + " v" + version + " " + e.getKey(),
                                () -> assertThat(SchemaWalker.incompatibility(
                                                SchemaWalker.field(schema, e.getKey()),
                                                e.getValue().asString()))
                                        .as("%s reads %s of %s v%d as %s", who, e.getKey(), type, version, e.getValue())
                                        .isNull())));
            }
            JsonNode openapi = consumer.path("openapi");
            for (String api : openapi.propertyNames()) {
                for (String schemaName : openapi.path(api).propertyNames()) {
                    var schema = SchemaWalker.at(Contracts.openApiFile(api), "/components/schemas/" + schemaName);
                    openapi.path(api)
                            .path(schemaName)
                            .properties()
                            .forEach(e -> tests.add(DynamicTest.dynamicTest(
                                    file.getFileName() + " " + api + " " + schemaName + e.getKey(),
                                    () -> assertThat(SchemaWalker.incompatibility(
                                                    SchemaWalker.field(schema, e.getKey()),
                                                    e.getValue().asString()))
                                            .as(
                                                    "%s reads %s%s from the %s API as %s",
                                                    who, schemaName, e.getKey(), api, e.getValue())
                                            .isNull())));
                }
            }
        }
        assertThat(tests).isNotEmpty();
        return tests.stream();
    }

    /**
     * The schemas enforce what the consumer fixtures rely on: for each consumed field of each
     * minimal fixture, a copy without it, and a copy with it retyped, must fail validation, and a
     * copy with unknown fields added must pass. This is what makes a producer that drops or
     * retypes a consumed field fail its provider test.
     */
    @TestFactory
    Stream<DynamicTest> schemasRejectMissingOrRetypedConsumedFieldsAndAcceptAdditiveOnes() {
        List<DynamicTest> tests = new ArrayList<>();
        for (Path file : Contracts.jsonFiles(Contracts.consumersDir())) {
            JsonNode events = Contracts.read(file).path("events");
            for (String type : events.propertyNames()) {
                int version = events.path(type).path("version").asInt();
                EventContract contract = EventContract.of(type, version);
                JsonNode minimal = contract.fixture("v" + version + "-minimal");
                tests.add(DynamicTest.dynamicTest(file.getFileName() + " " + type + " additive", () -> {
                    ObjectNode extra = (ObjectNode) minimal.deepCopy();
                    extra.put("unknownEnvelopeField", "x");
                    ((ObjectNode) extra.get("payload"))
                            .putObject("unknownPayloadField")
                            .put("nested", 1);
                    assertThat(contract.problems(extra)).isEmpty();
                }));
                events.path(type).path("reads").properties().forEach(e -> {
                    String pointer = e.getKey();
                    boolean takesNull = e.getValue().asString().endsWith("|null");
                    if (!takesNull) {
                        tests.add(DynamicTest.dynamicTest(
                                file.getFileName() + " " + type + " without " + pointer,
                                () -> assertThat(contract.problems(mutate(minimal, pointer, null)))
                                        .as("%s without %s must be rejected", type, pointer)
                                        .isNotEmpty()));
                    }
                    tests.add(DynamicTest.dynamicTest(
                            file.getFileName() + " " + type + " retyped " + pointer,
                            () -> assertThat(contract.problems(mutate(minimal, pointer, retyped(minimal.at(pointer)))))
                                    .as("%s with %s retyped must be rejected", type, pointer)
                                    .isNotEmpty()));
                });
            }
        }
        return tests.stream();
    }

    /** Older fixtures keep validating: every vN fixture against every later version's schema. */
    @Test
    void laterVersionsStillAcceptEarlierFixturesUnlessTheMigrationSaysOtherwise() {
        for (String type : Contracts.manifest().path("events").propertyNames()) {
            List<Integer> versions = new ArrayList<>();
            Contracts.manifest().path("events").path(type).path("versions").forEach(v -> versions.add(v.asInt()));
            for (int later : versions) {
                for (Map.Entry<String, JsonNode> f :
                        EventContract.of(type, later).fixtures().entrySet()) {
                    int fixtureVersion = Integer.parseInt(f.getKey().replaceAll("^v(\\d+)-.*", "$1"));
                    if (fixtureVersion > later) continue;
                    assertThat(EventContract.of(type, later).problems(f.getValue()))
                            .as("%s fixture %s under v%d", type, f.getKey(), later)
                            .isEmpty();
                }
            }
        }
    }

    /** A copy of {@code json} with the field at {@code pointer} removed (null) or replaced. */
    private static JsonNode mutate(JsonNode json, String pointer, JsonNode replacement) {
        ObjectNode copy = (ObjectNode) json.deepCopy();
        int slash = pointer.lastIndexOf('/');
        JsonNode parent = slash == 0 ? copy : copy.at(pointer.substring(0, slash));
        String name = pointer.substring(slash + 1);
        if (replacement == null) ((ObjectNode) parent).remove(name);
        else ((ObjectNode) parent).set(name, replacement);
        return copy;
    }

    /** A value of a different JSON type than {@code value}, so any typed schema rejects it. */
    private static JsonNode retyped(JsonNode value) {
        var f = JsonNodeFactory.instance;
        if (value.isString()) return f.numberNode(12345);
        if (value.isNumber()) return f.stringNode("12345");
        if (value.isBoolean()) return f.stringNode("true");
        return f.booleanNode(true);
    }
}
