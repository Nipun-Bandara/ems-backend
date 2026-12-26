package com.ems.common.contract;

import com.networknt.schema.Error;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaLocation;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.dialect.Dialects;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;

/**
 * Provider verification against a checked-in OpenAPI contract: a real response (from MockMvc,
 * through the service's controllers, security and error handling) must have a status the
 * contract declares for that operation, and a body that validates against the declared schema.
 *
 * <p>Schemas are validated where they sit in the contract, so {@code $ref}s, {@code nullable}
 * (3.0) and type arrays (3.1) mean what they mean for the frontend's generated types. Fields the
 * contract does not mention are allowed (additive changes stay compatible); a missing required
 * field, a wrong type or a value outside an enum fails.
 */
public final class OpenApiContract {
    private static final Map<String, OpenApiContract> CACHE = new ConcurrentHashMap<>();

    private final String name;
    private final JsonNode spec;
    private final String iri;
    private final SchemaRegistry registry;
    private final List<Template> templates;

    private record Template(String path, Pattern pattern, int params) {}

    private OpenApiContract(String name) {
        this.name = name;
        String text = Contracts.text(Contracts.openApiFile(name));
        this.spec = Contracts.JSON.readTree(text);
        this.iri = Contracts.BASE_IRI + "openapi/" + name + ".json";
        boolean v31 = spec.path("openapi").asString("").startsWith("3.1");
        this.registry = SchemaRegistry.withDefaultDialect(
                v31 ? Dialects.getOpenApi31() : Dialects.getOpenApi30(),
                b -> b.schemaRegistryConfig(Contracts.STRICT).schemas(Map.of(iri, text)));
        List<Template> t = new ArrayList<>();
        for (String path : spec.path("paths").propertyNames()) {
            String regex = Pattern.quote(path).replaceAll("\\{[^}/]+}", "\\\\E[^/]+\\\\Q");
            t.add(new Template(path, Pattern.compile(regex), path.split("\\{", -1).length - 1));
        }
        // A literal segment beats a parameter: /letters/me before /letters/{id}.
        t.sort(Comparator.comparingInt(Template::params));
        this.templates = List.copyOf(t);
    }

    /** The contract the manifest lists under {@code name}, e.g. "leave" or "identity". */
    public static OpenApiContract of(String name) {
        return CACHE.computeIfAbsent(name, OpenApiContract::new);
    }

    public JsonNode spec() {
        return spec;
    }

    /** Verifies a MockMvc result against the operation its method and URI resolve to. */
    public void assertResponse(MvcResult result) {
        try {
            assertResponse(
                    result.getRequest().getMethod(),
                    result.getRequest().getRequestURI(),
                    result.getResponse().getStatus(),
                    result.getResponse().getContentType(),
                    result.getResponse().getContentAsString());
        } catch (java.io.UnsupportedEncodingException e) {
            throw new IllegalStateException(e);
        }
    }

    public void assertResponse(String method, String uri, int status, String contentType, String body) {
        List<String> problems = problems(method, uri, status, contentType, body);
        if (!problems.isEmpty()) {
            throw new AssertionError("%s %s -> %d does not match the '%s' contract (%s):%n  %s"
                    .formatted(
                            method,
                            uri,
                            status,
                            name,
                            Contracts.openApiFile(name).getFileName(),
                            String.join("\n  ", problems)));
        }
    }

    public List<String> problems(String method, String uri, int status, String contentType, String body) {
        String path = uri.contains("?") ? uri.substring(0, uri.indexOf('?')) : uri;
        Template template = templates.stream()
                .filter(t -> t.pattern().matcher(path).matches()
                        && spec.path("paths").path(t.path()).has(method.toLowerCase()))
                .findFirst()
                .orElse(null);
        if (template == null) return List.of("no operation " + method + " " + path + " in the contract");

        String opPointer = "/paths/" + escape(template.path()) + "/" + method.toLowerCase();
        JsonNode responses = spec.at(opPointer + "/responses");
        String statusKey = String.valueOf(status);
        String responsePointer;
        if (responses.has(statusKey)) responsePointer = opPointer + "/responses/" + statusKey;
        else if (responses.has(statusKey.charAt(0) + "XX"))
            responsePointer = opPointer + "/responses/" + statusKey.charAt(0) + "XX";
        else if (responses.has("default")) responsePointer = opPointer + "/responses/default";
        else
            return List.of("status " + status + " is not declared for " + method + " " + template.path()
                    + " (declared: " + String.join(", ", responses.propertyNames()) + ")");

        JsonNode response = spec.at(responsePointer);
        if (response.has("$ref")) {
            responsePointer = response.get("$ref").asString().substring(1);
            response = spec.at(responsePointer);
        }
        JsonNode content = response.path("content");
        if (content.isMissingNode() || content.isEmpty()) {
            return body == null || body.isBlank()
                    ? List.of()
                    : List.of("the contract declares no body for " + status + ", but one was returned");
        }
        String mediaType = content.has("application/json")
                ? "application/json"
                : content.propertyNames().stream()
                        .filter(m -> m.endsWith("json"))
                        .findFirst()
                        .orElse(null);
        if (mediaType == null) return List.of(); // non-JSON body (PDF, redirect): status checked only
        if (contentType == null || !contentType.contains("json")) {
            return List.of("expected a JSON body (" + mediaType + "), got content type " + contentType);
        }
        String schemaPointer = responsePointer + "/content/" + escape(mediaType) + "/schema";
        if (spec.at(schemaPointer).isMissingNode()) return List.of();
        Schema schema = registry.getSchema(SchemaLocation.of(iri + "#" + schemaPointer));
        JsonNode instance = Contracts.JSON.readTree(body == null || body.isBlank() ? "null" : body);
        return describe(schema.validate(instance));
    }

    static List<String> describe(List<Error> errors) {
        return errors.stream()
                .limit(15)
                .map(e -> e.getInstanceLocation() + ": " + e.getMessage())
                .toList();
    }

    static String escape(String pointerToken) {
        return pointerToken.replace("~", "~0").replace("/", "~1");
    }
}
