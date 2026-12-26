package com.ems.document_service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.ems.document_service.document.DocumentService;
import com.ems.document_service.document.DocumentService.Category;
import com.ems.document_service.document.DocumentService.NewDocument;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Real PostgreSQL and MinIO, messaging off. Users: 7 = HR_MANAGER, 8 = owner (EMPLOYEE), 9 =
 * another EMPLOYEE, 1 = SYSTEM_ADMIN.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "ems.messaging.enabled=false",
            "management.health.rabbit.enabled=false",
            "spring.config.import=",
            "ems.documents.retention-after-archive=P30D"
        })
@ActiveProfiles("test")
@AutoConfigureMockMvc
@Testcontainers
class DocumentIntegrationTest {
    @Container
    static final PostgreSQLContainer DB = new PostgreSQLContainer("postgres:17").withDatabaseName("document_test");

    @Container
    static final GenericContainer<?> MINIO = new GenericContainer<>(
                    "dappros/minio:RELEASE.2025-09-07T16-13-09Z@sha256:624bad2fe79a8613aa3c5c9b765ebcab365080b8445cf1b05c357cc7753725f0")
            .withEnv("MINIO_ROOT_USER", "ems_minio")
            .withEnv("MINIO_ROOT_PASSWORD", "ems_local_dev")
            .withCommand("server", "/data")
            .withExposedPorts(9000)
            .waitingFor(Wait.forHttp("/minio/health/ready").forPort(9000));

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry p) {
        p.add("spring.datasource.url", DB::getJdbcUrl);
        p.add("spring.datasource.username", DB::getUsername);
        p.add("spring.datasource.password", DB::getPassword);
        p.add("ems.storage.endpoint", DocumentIntegrationTest::minio);
        p.add("ems.storage.public-endpoint", DocumentIntegrationTest::minio);
        p.add("ems.storage.access-key", () -> "ems_minio");
        p.add("ems.storage.secret-key", () -> "ems_local_dev");
        p.add("ems.storage.path-style-access", () -> true);
    }

    static String minio() {
        return "http://" + MINIO.getHost() + ":" + MINIO.getMappedPort(9000);
    }

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    JsonMapper json;

    @Autowired
    DocumentService documents;

    @Autowired
    S3Client s3;

    @org.springframework.boot.test.web.server.LocalServerPort
    int port;

    final HttpClient http = HttpClient.newHttpClient();

    static MockHttpServletRequestBuilder as(MockHttpServletRequestBuilder r, long user, String role) {
        return r.header("X-User-Id", String.valueOf(user)).header("X-User-Roles", role);
    }

    @BeforeEach
    void bootstrapEmployees() throws Exception {
        for (long user : new long[] {7, 8, 9}) {
            mvc.perform(as(put("/api/documents/admin/employees/" + user), 1, "SYSTEM_ADMIN")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"asOf":"2026-01-01T00:00:00Z",
                                     "identity":{"email":"u%d@test.local","username":"u%d","active":true},
                                     "assignment":{"departmentId":3},
                                     "profile":{"firstName":"First%d","lastName":"Last","designationId":5,"joinDate":"2024-02-01"}}
                                    """.formatted(user, user, user)))
                    .andExpect(status().isOk());
        }
    }

    /** Puts a file in the private bucket the way a trusted in-service producer would, then registers it. */
    DocumentService.Document seed(long owner, String fileName, String body) {
        String key = DocumentService.objectKeyFor(owner, UUID.randomUUID(), fileName);
        s3.putObject(
                r -> r.bucket(DocumentService.BUCKET).key(key).contentType("application/pdf"),
                RequestBody.fromString(body));
        return documents.register(
                new NewDocument(owner, Category.EMPLOYMENT_LETTER, "Offer letter", fileName, "application/pdf", key),
                7);
    }

    String objectKey(UUID id) {
        return jdbc.queryForObject("SELECT object_key FROM document WHERE id=?", String.class, id);
    }

    long audits(UUID id, String action) {
        return jdbc.queryForObject(
                "SELECT count(*) FROM document_audit WHERE document_id=? AND action=?", Long.class, id, action);
    }

    JsonNode body(MockHttpServletRequestBuilder r, int expected) throws Exception {
        String s = mvc.perform(r)
                .andExpect(status().is(expected))
                .andReturn()
                .getResponse()
                .getContentAsString();
        return s.isEmpty() ? null : json.readTree(s);
    }

    static java.util.List<String> ids(JsonNode page) {
        var out = new java.util.ArrayList<String>();
        page.get("items").forEach(i -> out.add(i.get("id").asString()));
        return out;
    }

    static JsonNode find(JsonNode page, UUID id) {
        for (JsonNode i : page.get("items")) if (i.get("id").asString().equals(id.toString())) return i;
        throw new AssertionError("missing " + id);
    }

    @Test
    void emptyDatabaseMigratesAndHealthIsUp() throws Exception {
        assertThat(jdbc.queryForList(
                        "SELECT version FROM flyway_schema_history WHERE success ORDER BY installed_rank",
                        String.class))
                .containsExactly("1", "2", "3", "4", "5", "6");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_event", Integer.class))
                .isZero();
        // Health and metrics are on the private management port only (item 48).
        mvc.perform(get("/actuator/health")).andExpect(status().isNotFound());
        mvc.perform(get("/api/documents/me")).andExpect(status().isUnauthorized());
        // Anything outside /api/documents/** is denied, even when authenticated.
        mvc.perform(as(get("/api/other"), 8, "EMPLOYEE")).andExpect(status().isForbidden());
    }

    @Test
    void ownerAndHrCanReadAndDownloadAnotherEmployeeCannot() throws Exception {
        var doc = seed(8, "offer-8.pdf", "owner letter");
        String path = "/api/documents/" + doc.id();

        JsonNode mine = body(as(get("/api/documents/me"), 8, "EMPLOYEE"), 200);
        assertThat(ids(mine)).contains(doc.id().toString());
        JsonNode item = find(mine, doc.id());
        assertThat(item.get("status").asString()).isEqualTo("AVAILABLE");
        assertThat(item.has("objectKey")).isFalse();
        assertThat(mine.toString()).doesNotContain(objectKey(doc.id()));
        assertThat(ids(body(as(get("/api/documents/me"), 9, "EMPLOYEE"), 200)))
                .doesNotContain(doc.id().toString());

        // Owner: detail + download URL that really fetches the bytes.
        body(as(get(path), 8, "EMPLOYEE"), 200);
        JsonNode download = body(as(get(path + "/download"), 8, "EMPLOYEE"), 200);
        assertThat(download.get("fileName").asString()).isEqualTo("offer-8.pdf");
        assertThat(Instant.parse(download.get("expiresAt").asString()))
                .isBefore(Instant.now().plus(6, ChronoUnit.MINUTES));
        var fetched = http.send(
                HttpRequest.newBuilder(URI.create(download.get("url").asString()))
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(fetched.statusCode()).isEqualTo(200);
        assertThat(fetched.body()).isEqualTo("owner letter");

        // Permitted HR, and SYSTEM_ADMIN.
        body(as(get(path), 7, "HR_MANAGER"), 200);
        body(as(get(path + "/download"), 7, "HR_MANAGER"), 200);
        body(as(get(path + "/download"), 1, "SYSTEM_ADMIN"), 200);
        JsonNode list = body(as(get("/api/documents/admin/employees/8/documents"), 7, "HR_MANAGER"), 200);
        assertThat(ids(list)).contains(doc.id().toString());

        // Another employee, and other non-HR roles: same 404 as a missing id, no URL.
        for (String role : new String[] {"EMPLOYEE", "DEPARTMENT_HEAD", "FINANCE_MANAGER"}) {
            body(as(get(path), 9, role), 404);
            JsonNode refused = body(as(get(path + "/download"), 9, role), 404);
            assertThat(refused.toString()).doesNotContain("http");
        }
        body(as(get("/api/documents/" + UUID.randomUUID()), 9, "EMPLOYEE"), 404);
        body(as(get("/api/documents/admin/employees/8/documents"), 9, "EMPLOYEE"), 403);
        body(as(get("/api/documents/admin/" + doc.id() + "/audit"), 8, "EMPLOYEE"), 403);

        // Every access and refusal is audited.
        assertThat(audits(doc.id(), "CREATED")).isEqualTo(1);
        assertThat(audits(doc.id(), "VIEWED")).isEqualTo(2);
        assertThat(audits(doc.id(), "DOWNLOAD_URL")).isEqualTo(3);
        assertThat(audits(doc.id(), "ACCESS_DENIED")).isEqualTo(6);
        JsonNode trail = body(as(get("/api/documents/admin/" + doc.id() + "/audit"), 7, "HR_MANAGER"), 200);
        assertThat(trail.size()).isEqualTo(12);
    }

    @Test
    void anObjectKeyAloneGrantsNothing() throws Exception {
        var doc = seed(8, "contract-8.pdf", "secret contract");
        String key = objectKey(doc.id());
        // Unsigned GET of the object straight from storage: the bucket is private.
        var direct = http.send(
                HttpRequest.newBuilder(URI.create(minio() + "/" + DocumentService.BUCKET + "/" + key))
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(direct.statusCode()).isEqualTo(403);
        assertThat(direct.body()).doesNotContain("secret contract");
        // Listing the bucket is denied too: no public file browser.
        var listing = http.send(
                HttpRequest.newBuilder(URI.create(minio() + "/" + DocumentService.BUCKET + "/"))
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(listing.statusCode()).isEqualTo(403);
        // The API takes ids, never keys: a key in the path is not a document id.
        mvc.perform(as(get("/api/documents/" + key), 9, "EMPLOYEE")).andExpect(status().is4xxClientError());
        mvc.perform(as(get("/api/documents/" + key + "/download"), 9, "EMPLOYEE"))
                .andExpect(status().is4xxClientError());
        mvc.perform(as(get("/api/documents/me").param("key", key), 9, "EMPLOYEE"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(0));
        // There is no upload or write endpoint for employees.
        mvc.perform(as(post("/api/documents"), 8, "EMPLOYEE")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"objectKey\":\"" + key + "\"}"))
                .andExpect(status().is4xxClientError());
        // A valid signature for one key cannot be replayed for another.
        String url = body(as(get("/api/documents/" + doc.id() + "/download"), 8, "EMPLOYEE"), 200)
                .get("url")
                .asString();
        var other = seed(9, "other-9.pdf", "someone else");
        String swapped = url.replace(key, objectKey(other.id()));
        var replay = http.send(
                HttpRequest.newBuilder(URI.create(swapped)).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(replay.statusCode()).isEqualTo(403);
    }

    @Test
    void registrationTrustsOnlySourceOwnedEmployeesAndStoredObjects() {
        String key = DocumentService.objectKeyFor(99, UUID.randomUUID(), "x.pdf");
        assertThatThrownBy(() -> documents.register(
                        new NewDocument(99, Category.OTHER, "x", "x.pdf", "application/pdf", key), 7))
                .hasMessageContaining("not a known active employee");
        // Key outside the owner's prefix.
        assertThatThrownBy(() -> documents.register(
                        new NewDocument(
                                8,
                                Category.OTHER,
                                "x",
                                "x.pdf",
                                "application/pdf",
                                DocumentService.objectKeyFor(9, UUID.randomUUID(), "x.pdf")),
                        7))
                .hasMessageContaining("Object key must be under");
        // Object that was never stored.
        assertThatThrownBy(() -> documents.register(
                        new NewDocument(
                                8,
                                Category.OTHER,
                                "x",
                                "x.pdf",
                                "application/pdf",
                                DocumentService.objectKeyFor(8, UUID.randomUUID(), "x.pdf")),
                        7))
                .isInstanceOf(NoSuchKeyException.class);
    }

    @Test
    void bootstrapDataIsAvailableAndStaleSnapshotsCannotOverwrite() throws Exception {
        JsonNode e = body(as(get("/api/documents/admin/employees/8"), 1, "SYSTEM_ADMIN"), 200);
        assertThat(e.get("firstName").asString()).isEqualTo("First8");
        assertThat(e.get("email").asString()).isEqualTo("u8@test.local");
        assertThat(e.get("departmentId").asLong()).isEqualTo(3);
        assertThat(e.get("joinDate").asString()).isEqualTo("2024-02-01");
        assertThat(e.get("active").asBoolean()).isTrue();

        // Repeating the same snapshot is a no-op (the @BeforeEach already applied it once).
        JsonNode same = body(
                as(put("/api/documents/admin/employees/8"), 1, "SYSTEM_ADMIN")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"asOf\":\"2026-01-01T00:00:00Z\",\"assignment\":{\"departmentId\":4}}"),
                200);
        assertThat(same.get("assignment").asBoolean()).isFalse();
        // Older facts never replace newer ones; newer facts do.
        body(
                as(put("/api/documents/admin/employees/8"), 1, "SYSTEM_ADMIN")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"asOf\":\"2025-01-01T00:00:00Z\",\"profile\":{\"firstName\":\"Old\"}}"),
                200);
        assertThat(body(as(get("/api/documents/admin/employees/8"), 1, "SYSTEM_ADMIN"), 200)
                        .get("firstName")
                        .asString())
                .isEqualTo("First8");
        // Future snapshots and self-reporting are rejected.
        body(
                as(put("/api/documents/admin/employees/8"), 1, "SYSTEM_ADMIN")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"asOf\":\"2999-01-01T00:00:00Z\",\"assignment\":{\"departmentId\":4}}"),
                400);
        body(
                as(put("/api/documents/admin/employees/8"), 1, "SYSTEM_ADMIN")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"asOf\":\"2026-02-01T00:00:00Z\",\"profile\":{\"reportingManagerUserId\":8}}"),
                400);
        // Employment facts are source-owned: HR and employees cannot assert them.
        for (String role : new String[] {"HR_MANAGER", "EMPLOYEE"}) {
            mvc.perform(as(put("/api/documents/admin/employees/8"), 8, role)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"asOf\":\"2026-02-01T00:00:00Z\",\"assignment\":{\"departmentId\":4}}"))
                    .andExpect(status().isForbidden());
            mvc.perform(as(get("/api/documents/admin/employees/8"), 8, role)).andExpect(status().isForbidden());
        }
    }

    @Test
    void lifecycleRetentionAndAppendOnlyAudit() throws Exception {
        var doc = seed(8, "payslip-8.pdf", "payslip");
        String admin = "/api/documents/admin/" + doc.id();

        // Employees cannot change lifecycle; HR must send the current version and a reason.
        mvc.perform(as(patch(admin + "/status"), 8, "EMPLOYEE")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"ARCHIVED\",\"version\":0,\"reason\":\"x\"}"))
                .andExpect(status().isForbidden());
        body(
                as(patch(admin + "/status"), 7, "HR_MANAGER")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"ARCHIVED\",\"version\":0}"),
                400);
        body(
                as(patch(admin + "/status"), 7, "HR_MANAGER")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"ARCHIVED\",\"version\":5,\"reason\":\"superseded\"}"),
                409);
        JsonNode archived = body(
                as(patch(admin + "/status"), 7, "HR_MANAGER")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"ARCHIVED\",\"version\":0,\"reason\":\"superseded\"}"),
                200);
        assertThat(archived.get("status").asString()).isEqualTo("ARCHIVED");
        assertThat(archived.get("version").asLong()).isEqualTo(1);
        Instant retainUntil = Instant.parse(archived.get("retainUntil").asString());
        assertThat(retainUntil)
                .isBetween(
                        Instant.now().plus(29, ChronoUnit.DAYS), Instant.now().plus(31, ChronoUnit.DAYS));
        // Archived documents stay visible and downloadable to the owner until retention ends.
        body(as(get("/api/documents/" + doc.id() + "/download"), 8, "EMPLOYEE"), 200);

        // Not yet due: nothing is deleted.
        assertThat(documents.purgeOne(doc.id())).isFalse();
        jdbc.update("UPDATE document SET retain_until=now()-interval '1 second' WHERE id=?", doc.id());

        // A legal hold (SYSTEM_ADMIN only) blocks deletion.
        mvc.perform(as(put(admin + "/legal-hold"), 7, "HR_MANAGER")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"hold\":true,\"version\":1,\"reason\":\"litigation\"}"))
                .andExpect(status().isForbidden());
        body(
                as(put(admin + "/legal-hold"), 1, "SYSTEM_ADMIN")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"hold\":true,\"version\":1,\"reason\":\"litigation\"}"),
                200);
        assertThat(documents.due(10)).doesNotContain(doc.id());
        assertThat(documents.purgeOne(doc.id())).isFalse();
        body(
                as(put(admin + "/legal-hold"), 1, "SYSTEM_ADMIN")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"hold\":false,\"version\":2,\"reason\":\"closed\"}"),
                200);

        // Due and not held: the object is removed and the record becomes a tombstone.
        String key = objectKey(doc.id());
        assertThat(documents.due(10)).contains(doc.id());
        assertThat(documents.purgeOne(doc.id())).isTrue();
        assertThatThrownBy(() ->
                        s3.headObject(r -> r.bucket(DocumentService.BUCKET).key(key)))
                .isInstanceOf(software.amazon.awssdk.services.s3.model.S3Exception.class);
        body(as(get("/api/documents/" + doc.id()), 8, "EMPLOYEE"), 404);
        assertThat(ids(body(as(get("/api/documents/me"), 8, "EMPLOYEE"), 200)))
                .doesNotContain(doc.id().toString());
        assertThat(body(as(get("/api/documents/" + doc.id()), 7, "HR_MANAGER"), 200)
                        .get("status")
                        .asString())
                .isEqualTo("DELETED");
        body(as(get("/api/documents/" + doc.id() + "/download"), 7, "HR_MANAGER"), 410);
        assertThat(audits(doc.id(), "DELETED")).isEqualTo(1);
        assertThat(audits(doc.id(), "ARCHIVED")).isEqualTo(1);
        assertThat(audits(doc.id(), "LEGAL_HOLD_SET")).isEqualTo(1);
        assertThat(audits(doc.id(), "LEGAL_HOLD_RELEASED")).isEqualTo(1);

        // The audit trail cannot be rewritten.
        assertThatThrownBy(() -> jdbc.update("UPDATE document_audit SET detail='x' WHERE document_id=?", doc.id()))
                .hasMessageContaining("append-only");
        assertThatThrownBy(() -> jdbc.update("DELETE FROM document_audit WHERE document_id=?", doc.id()))
                .hasMessageContaining("append-only");
    }

    @Test
    void routesThroughThePackagedGateway() throws Exception {
        DocumentGatewayProbe.verify(port);
    }
}
