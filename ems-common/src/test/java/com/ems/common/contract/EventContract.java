package com.ems.common.contract;

import com.ems.common.event.EventEnvelope;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaLocation;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.support.converter.MessageConverter;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;

/**
 * A versioned event schema ({@code contracts/events/<type>/v<n>.schema.json}): the whole
 * envelope as it travels on the broker, payload included, plus its fixtures
 * ({@code contracts/events/<type>/fixtures/*.json}).
 *
 * <p>{@link #toWire} and {@link #fromWire} go through a service's own {@link MessageConverter},
 * the one its {@code RabbitTemplate} and listeners use, so a test exercises the bytes that really
 * cross the broker rather than a hand-built map.
 */
public final class EventContract {
    private static volatile SchemaRegistry registry;

    private final String type;
    private final int version;
    private final Schema schema;

    private EventContract(String type, int version) {
        this.type = type;
        this.version = version;
        Path file = schemaFile(type, version);
        if (!Files.isRegularFile(file)) throw new IllegalArgumentException("No schema " + file);
        this.schema = registry().getSchema(SchemaLocation.of(iri(file)));
    }

    public static EventContract of(String type, int version) {
        return new EventContract(type, version);
    }

    public String type() {
        return type;
    }

    public int version() {
        return version;
    }

    public static Path schemaFile(String type, int version) {
        return Contracts.eventsDir().resolve(type).resolve("v" + version + ".schema.json");
    }

    /** Raw schema document, for tests that compare its enums with the producer's Java enums. */
    public JsonNode schemaJson() {
        return Contracts.read(schemaFile(type, version));
    }

    public List<String> problems(JsonNode envelope) {
        return OpenApiContract.describe(schema.validate(envelope));
    }

    public void assertValid(JsonNode envelope) {
        List<String> problems = problems(envelope);
        if (!problems.isEmpty()) {
            throw new AssertionError("%s v%d does not match %s:%n  %s"
                    .formatted(type, version, schemaFile(type, version), String.join("\n  ", problems)));
        }
    }

    /** Fixture name (file name without .json) to its JSON, for every fixture of this event. */
    public Map<String, JsonNode> fixtures() {
        Map<String, JsonNode> out = new LinkedHashMap<>();
        for (Path f : Contracts.jsonFiles(Contracts.eventsDir().resolve(type).resolve("fixtures"))) {
            out.put(f.getFileName().toString().replaceFirst("\\.json$", ""), Contracts.read(f));
        }
        return out;
    }

    public JsonNode fixture(String name) {
        JsonNode f = fixtures().get(name);
        if (f == null) throw new IllegalArgumentException("No fixture " + name + " for " + type);
        return f;
    }

    /** The bytes a service's RabbitTemplate would put on the broker for this envelope. */
    public static byte[] toWire(MessageConverter converter, EventEnvelope<?> envelope) {
        return converter.toMessage(envelope, new MessageProperties()).getBody();
    }

    /**
     * What a {@code @RabbitListener void receive(EventEnvelope<JsonNode>)} gets for these bytes:
     * the listener adapter tells the converter the parameter type the same way.
     */
    @SuppressWarnings("unchecked")
    public static EventEnvelope<JsonNode> fromWire(MessageConverter converter, byte[] body) {
        var props = new MessageProperties();
        props.setContentType(MessageProperties.CONTENT_TYPE_JSON);
        props.setContentEncoding("UTF-8");
        props.setInferredArgumentType(new ParameterizedTypeReference<EventEnvelope<JsonNode>>() {}.getType());
        return (EventEnvelope<JsonNode>) converter.fromMessage(new Message(body, props));
    }

    /**
     * The newest outbox row of {@code type} for {@code aggregateId}, as the envelope
     * {@code OutboxPoller} would send: same id, type, created_at, correlation id and payload.
     */
    public static EventEnvelope<JsonNode> fromOutbox(JdbcTemplate jdbc, String type, String aggregateId) {
        return jdbc.queryForObject(
                "SELECT id, type, created_at, correlation_id, payload::text AS payload FROM outbox_event"
                        + " WHERE type=? AND aggregate_id=? ORDER BY created_at DESC LIMIT 1",
                (rs, i) -> new EventEnvelope<>(
                        rs.getObject("id", UUID.class),
                        rs.getString("type"),
                        rs.getTimestamp("created_at").toInstant(),
                        rs.getString("correlation_id"),
                        Contracts.JSON.readTree(rs.getString("payload"))),
                type,
                aggregateId);
    }

    /**
     * Producer check: puts {@code envelope} through the service's own converter, validates the
     * bytes against this schema, and returns them as JSON.
     */
    public JsonNode assertOnWire(MessageConverter converter, EventEnvelope<?> envelope) {
        JsonNode wire = json(toWire(converter, envelope));
        assertValid(wire);
        return wire;
    }

    public static byte[] bytes(JsonNode json) {
        return Contracts.JSON.writeValueAsBytes(json);
    }

    public static JsonNode json(byte[] bytes) {
        return Contracts.JSON.readTree(bytes);
    }

    static String iri(Path file) {
        return Contracts.BASE_IRI + "events/"
                + Contracts.eventsDir().relativize(file).toString().replace('\\', '/');
    }

    private static SchemaRegistry registry() {
        SchemaRegistry r = registry;
        if (r == null) {
            Map<String, String> schemas = new LinkedHashMap<>();
            for (Path f : Contracts.jsonFiles(Contracts.eventsDir())) {
                if (f.getFileName().toString().endsWith(".schema.json")) schemas.put(iri(f), Contracts.text(f));
            }
            registry = r = SchemaRegistry.withDefaultDialect(
                    SpecificationVersion.DRAFT_2020_12,
                    b -> b.schemaRegistryConfig(Contracts.STRICT).schemas(schemas));
        }
        return r;
    }
}
