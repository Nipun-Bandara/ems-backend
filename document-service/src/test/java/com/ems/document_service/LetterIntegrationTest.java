package com.ems.document_service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.ems.document_service.document.DocumentService.Actor;
import com.ems.document_service.employee.EmployeeProjection;
import com.ems.document_service.letter.LetterService;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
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
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Letter requests on real PostgreSQL (storage and messaging off). Users: 7 = HR_MANAGER (also an
 * employee), 8 and 9 = EMPLOYEE with complete records, 10 = EMPLOYEE whose profile never arrived,
 * 1 = SYSTEM_ADMIN.
 */
@SpringBootTest(
        properties = {
            "ems.messaging.enabled=false",
            "ems.storage.enabled=false",
            "management.health.rabbit.enabled=false",
            "spring.config.import="
        })
@ActiveProfiles("test")
@AutoConfigureMockMvc
@Testcontainers
class LetterIntegrationTest {
    @Container
    static final PostgreSQLContainer DB = new PostgreSQLContainer("postgres:17").withDatabaseName("letter_test");

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry p) {
        p.add("spring.datasource.url", DB::getJdbcUrl);
        p.add("spring.datasource.username", DB::getUsername);
        p.add("spring.datasource.password", DB::getPassword);
    }

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    JsonMapper json;

    @Autowired
    EmployeeProjection employees;

    @Autowired
    TransactionTemplate tx;

    @Autowired
    LetterService letters;

    static final Instant AS_OF = Instant.parse("2026-11-01T00:00:00Z");

    static MockHttpServletRequestBuilder as(MockHttpServletRequestBuilder r, long user, String role) {
        return r.header("X-User-Id", String.valueOf(user)).header("X-User-Roles", role);
    }

    @BeforeEach
    void reset() throws Exception {
        jdbc.execute("TRUNCATE letter_request_history, letter_request, letter_reviewer, outbox_event CASCADE");
        jdbc.execute("ALTER TABLE letter_template DISABLE TRIGGER letter_template_immutable");
        jdbc.update("DELETE FROM letter_template WHERE version > 1");
        jdbc.execute("ALTER TABLE letter_template ENABLE TRIGGER letter_template_immutable");
        tx.executeWithoutResult(s -> {
            for (long user : new long[] {7, 8, 9}) {
                employees.lockAndCreate(user);
                employees.identity(
                        user, new EmployeeProjection.Identity("u" + user + "@test.local", "u" + user, true), AS_OF);
                employees.profile(
                        user,
                        new EmployeeProjection.Profile("Nimal" + user, "Perera", 5L, LocalDate.of(2021, 3, 15), null),
                        AS_OF);
            }
            // Verified account, but the employee-service profile never arrived.
            employees.lockAndCreate(10);
            employees.identity(10, new EmployeeProjection.Identity("u10@test.local", "u10", true), AS_OF);
        });
        mvc.perform(as(put("/api/documents/admin/reviewers/7"), 1, "SYSTEM_ADMIN")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"active\":true,\"asOf\":\"2026-11-01T00:00:00Z\"}"))
                .andExpect(status().isNoContent());
    }

    JsonNode call(MockHttpServletRequestBuilder r, int expected) throws Exception {
        String s = mvc.perform(r)
                .andExpect(status().is(expected))
                .andReturn()
                .getResponse()
                .getContentAsString();
        return s.isEmpty() ? null : json.readTree(s);
    }

    JsonNode create(long user, String type) throws Exception {
        return call(
                as(post("/api/documents/letters"), user, "EMPLOYEE")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"type\":\"" + type
                                + "\",\"purpose\":\"Visa application\",\"recipient\":\"Embassy of Japan, Colombo\"}"),
                201);
    }

    MockHttpServletRequestBuilder review(String action, String id, long version, String reason) {
        String body = reason == null
                ? "{\"version\":" + version + "}"
                : "{\"version\":" + version + ",\"reason\":" + json.writeValueAsString(reason) + "}";
        return post("/api/documents/letters/review/" + id + "/" + action)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body);
    }

    List<String> outboxTypes(String id) {
        return jdbc.queryForList(
                "SELECT type FROM outbox_event WHERE aggregate_id=? ORDER BY created_at", String.class, id);
    }

    @Test
    void migrationsAndDefaultTemplates() throws Exception {
        assertThat(jdbc.queryForList(
                        "SELECT version FROM flyway_schema_history WHERE success ORDER BY installed_rank",
                        String.class))
                .containsExactly("1", "2", "3", "4", "5", "6");
        JsonNode permissions = call(as(get("/api/documents/letters/permissions"), 8, "EMPLOYEE"), 200);
        assertThat(permissions.get("requester").asBoolean()).isTrue();
        assertThat(permissions.get("reviewer").asBoolean()).isFalse();
        assertThat(permissions.get("types").size()).isEqualTo(2);
        assertThat(call(as(get("/api/documents/letters/permissions"), 7, "HR_MANAGER"), 200)
                        .get("reviewer")
                        .asBoolean())
                .isTrue();
        assertThat(call(as(get("/api/documents/letters/permissions"), 42, "EMPLOYEE"), 200)
                        .get("requester")
                        .asBoolean())
                .isFalse();
    }

    @Test
    void employeeSubmitsAndHrApprovesWithSnapshotEventsAndHistory() throws Exception {
        JsonNode created = create(8, "EMPLOYMENT_CONFIRMATION");
        String id = created.get("id").asString();
        assertThat(created.get("status").asString()).isEqualTo("REQUESTED");
        assertThat(created.get("missingFacts").size()).isZero();
        JsonNode facts = created.get("requestedFacts").get("facts");
        assertThat(facts.get("employee.fullName").get("value").asString()).isEqualTo("Nimal8 Perera");
        assertThat(facts.get("employee.joinDate").get("value").asString()).isEqualTo("2021-03-15");
        assertThat(facts.get("employee.employmentStatus").get("value").asString())
                .isEqualTo("ACTIVE");
        assertThat(facts.get("employee.fullName").get("source").asString()).isEqualTo("employee-service profile");
        assertThat(Instant.parse(facts.get("employee.joinDate").get("asOf").asString()))
                .isEqualTo(AS_OF);
        assertThat(created.get("template").get("version").asInt()).isEqualTo(1);

        // A double submit cannot open a second request of the same type.
        call(
                as(post("/api/documents/letters"), 8, "EMPLOYEE")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(
                                "{\"type\":\"EMPLOYMENT_CONFIRMATION\",\"purpose\":\"Bank loan\",\"recipient\":\"Bank\"}"),
                409);

        JsonNode queue = call(as(get("/api/documents/letters/review"), 7, "HR_MANAGER"), 200);
        assertThat(queue.get("items").findValuesAsString("id")).contains(id);

        JsonNode approved = call(as(review("approve", id, 0, null), 7, "HR_MANAGER"), 200);
        assertThat(approved.get("status").asString()).isEqualTo("APPROVED_FOR_GENERATION");
        assertThat(approved.get("decidedBy").asLong()).isEqualTo(7);
        assertThat(approved.get("approvedFacts").get("missing").size()).isZero();
        assertThat(approved.get("approvedFacts").get("facts").propertyNames())
                .containsExactlyInAnyOrder("employee.fullName", "employee.joinDate", "employee.employmentStatus");

        // Persisted: the owner sees the same decision and both history entries.
        JsonNode mine = call(as(get("/api/documents/letters/" + id), 8, "EMPLOYEE"), 200);
        assertThat(mine.get("status").asString()).isEqualTo("APPROVED_FOR_GENERATION");
        JsonNode history = mine.get("history");
        assertThat(history.size()).isEqualTo(2);
        assertThat(history.get(0).get("toStatus").asString()).isEqualTo("REQUESTED");
        assertThat(history.get(0).get("actorUserId").asLong()).isEqualTo(8);
        assertThat(history.get(1).get("fromStatus").asString()).isEqualTo("REQUESTED");
        assertThat(history.get(1).get("toStatus").asString()).isEqualTo("APPROVED_FOR_GENERATION");
        assertThat(history.get(1).get("actorUserId").asLong()).isEqualTo(7);
        assertThat(history.get(1).get("at").asString()).isNotBlank();

        // A repeated or contradictory review is refused and changes nothing.
        call(as(review("approve", id, 0, null), 7, "HR_MANAGER"), 409);
        call(as(review("reject", id, 1, "Changed my mind"), 1, "SYSTEM_ADMIN"), 409);
        assertThat(jdbc.queryForObject(
                        "SELECT count(*) FROM letter_request_history WHERE request_id=?::uuid", Integer.class, id))
                .isEqualTo(2);

        // Events for notifications, carrying ids and status only.
        assertThat(outboxTypes(id)).containsExactly("letter.requested", "letter.reviewed");
        String requested = jdbc.queryForObject(
                "SELECT payload::text FROM outbox_event WHERE aggregate_id=? AND type='letter.requested'",
                String.class,
                id);
        JsonNode payload = json.readTree(requested);
        assertThat(payload.get("reviewerIds").size()).isEqualTo(1);
        assertThat(payload.get("reviewerIds").get(0).asLong()).isEqualTo(7);
        assertThat(requested).doesNotContain("Visa application", "Embassy", "Nimal");

        // The history cannot be rewritten.
        assertThatThrownBy(() -> jdbc.update("UPDATE letter_request_history SET actor_user_id=1"))
                .hasMessageContaining("append-only");
    }

    @Test
    void rejectionNeedsAReasonAndTheOwnerSeesIt() throws Exception {
        String id = create(9, "SERVICE_LETTER").get("id").asString();
        call(as(review("reject", id, 0, null), 7, "HR_MANAGER"), 400);
        call(as(review("reject", id, 0, "  "), 7, "HR_MANAGER"), 400);
        JsonNode rejected = call(
                as(review("reject", id, 0, "Please request the employment confirmation instead"), 7, "HR_MANAGER"),
                200);
        assertThat(rejected.get("status").asString()).isEqualTo("REJECTED");
        JsonNode mine = call(as(get("/api/documents/letters/" + id), 9, "EMPLOYEE"), 200);
        assertThat(mine.get("rejectionReason").asString()).startsWith("Please request");
        assertThat(mine.get("history").get(1).get("reason").asString()).startsWith("Please request");
        assertThat(mine.get("approvedFacts").isNull()).isTrue();
        call(as(review("approve", id, 1, null), 7, "HR_MANAGER"), 409);
        // Rejected requests free the slot for a new one.
        create(9, "SERVICE_LETTER");
    }

    @Test
    void everyRequestIdIsAuthorized() throws Exception {
        String id = create(8, "SERVICE_LETTER").get("id").asString();
        // Another employee: indistinguishable from a missing id, on every per-id route.
        call(as(get("/api/documents/letters/" + id), 9, "EMPLOYEE"), 404);
        call(as(get("/api/documents/letters/" + UUID.randomUUID()), 9, "EMPLOYEE"), 404);
        call(
                as(post("/api/documents/letters/" + id + "/cancel"), 9, "EMPLOYEE")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":0}"),
                404);
        for (String role : new String[] {"EMPLOYEE", "DEPARTMENT_HEAD", "FINANCE_MANAGER"}) {
            call(as(review("approve", id, 0, null), 9, role), 403);
            call(as(review("reject", id, 0, "no"), 9, role), 403);
            call(as(get("/api/documents/letters/review"), 9, role), 403);
            call(as(get("/api/documents/letters/templates"), 9, role), 403);
        }
        assertThat(call(as(get("/api/documents/letters/me"), 9, "EMPLOYEE"), 200)
                        .get("items")
                        .findValuesAsString("id"))
                .doesNotContain(id);
        // HR may read any request for review; HR cannot review their own.
        call(as(get("/api/documents/letters/" + id), 7, "HR_MANAGER"), 200);
        String own = create(7, "SERVICE_LETTER").get("id").asString();
        call(as(review("approve", own, 0, null), 7, "HR_MANAGER"), 403);
        call(as(review("approve", own, 0, null), 1, "SYSTEM_ADMIN"), 200);
        // Only SYSTEM_ADMIN maintains the reviewer list.
        call(
                as(put("/api/documents/admin/reviewers/9"), 7, "HR_MANAGER")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"active\":true,\"asOf\":\"2026-11-01T00:00:00Z\"}"),
                403);
        call(as(get("/api/documents/letters/" + id), 9, "EMPLOYEE"), 404);
    }

    @Test
    void concurrentReviewsRecordExactlyOneDecision() throws Exception {
        for (int round = 0; round < 5; round++) {
            String id = create(8, "EMPLOYMENT_CONFIRMATION").get("id").asString();
            UUID uuid = UUID.fromString(id);
            var start = new CountDownLatch(1);
            var pool = Executors.newFixedThreadPool(2);
            List<Callable<String>> calls = List.of(
                    () -> {
                        start.await();
                        return letters.approve(new Actor(7, true, false), uuid, 0)
                                .status()
                                .name();
                    },
                    () -> {
                        start.await();
                        return letters.reject(new Actor(1, false, true), uuid, 0, "Duplicate of an earlier letter")
                                .status()
                                .name();
                    });
            var futures = calls.stream().map(pool::submit).toList();
            start.countDown();
            var outcomes = new ArrayList<String>();
            int conflicts = 0;
            for (var f : futures) {
                try {
                    outcomes.add(f.get());
                } catch (java.util.concurrent.ExecutionException e) {
                    assertThat(e.getCause()).isInstanceOf(ResponseStatusException.class);
                    assertThat(((ResponseStatusException) e.getCause())
                                    .getStatusCode()
                                    .value())
                            .isEqualTo(409);
                    conflicts++;
                }
            }
            pool.shutdown();
            assertThat(outcomes).hasSize(1);
            assertThat(conflicts).isEqualTo(1);
            String stored = jdbc.queryForObject("SELECT status FROM letter_request WHERE id=?", String.class, uuid);
            assertThat(stored).isEqualTo(outcomes.getFirst());
            assertThat(jdbc.queryForObject(
                            "SELECT count(*) FROM letter_request_history WHERE request_id=? AND from_status='REQUESTED'",
                            Integer.class,
                            uuid))
                    .isEqualTo(1);
            if (stored.equals("REJECTED")) continue;
            // Approved requests keep the open slot closed only while REQUESTED; cancel to reuse it.
            call(
                    as(post("/api/documents/letters/" + id + "/cancel"), 8, "EMPLOYEE")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"version\":1}"),
                    200);
        }
    }

    @Test
    void missingEmploymentFactsAreFlaggedAndNeverApproved() throws Exception {
        JsonNode created = create(10, "EMPLOYMENT_CONFIRMATION");
        String id = created.get("id").asString();
        assertThat(created.get("missingFacts").valueStream().map(JsonNode::asString))
                .containsExactlyInAnyOrder("employee.fullName", "employee.joinDate");
        JsonNode facts = created.get("requestedFacts").get("facts");
        assertThat(facts.has("employee.fullName")).isFalse();
        assertThat(facts.has("employee.joinDate")).isFalse();
        assertThat(facts.get("employee.employmentStatus").get("value").asString())
                .isEqualTo("ACTIVE");
        assertThat(created.toString()).doesNotContain("null null", "Unknown");

        JsonNode refused = call(as(review("approve", id, 0, null), 7, "HR_MANAGER"), 409);
        assertThat(refused.get("message").asString()).contains("Full name", "Join date");
        JsonNode after = call(as(get("/api/documents/letters/" + id), 10, "EMPLOYEE"), 200);
        assertThat(after.get("status").asString()).isEqualTo("REQUESTED");
        assertThat(after.get("approvedFacts").isNull()).isTrue();
        assertThat(after.get("history").size()).isEqualTo(1);

        // Once the source profile arrives, a reviewer can approve with real values only.
        tx.executeWithoutResult(s -> employees.profile(
                10,
                new EmployeeProjection.Profile("Kamala", "Silva", null, LocalDate.of(2022, 1, 10), null),
                AS_OF.plusSeconds(60)));
        JsonNode approved = call(as(review("approve", id, 0, null), 7, "HR_MANAGER"), 200);
        assertThat(approved.get("approvedFacts")
                        .get("facts")
                        .get("employee.fullName")
                        .get("value")
                        .asString())
                .isEqualTo("Kamala Silva");

        // Unknown to the projection: rejected outright.
        call(
                as(post("/api/documents/letters"), 77, "EMPLOYEE")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"type\":\"SERVICE_LETTER\",\"purpose\":\"Visa\",\"recipient\":\"Embassy\"}"),
                409);
        // Client-supplied facts are not part of the contract and are ignored.
        JsonNode spoof = call(
                as(post("/api/documents/letters"), 9, "EMPLOYEE")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"type\":\"EMPLOYMENT_CONFIRMATION\",\"purpose\":\"Visa\",\"recipient\":\"Embassy\","
                                + "\"requestedFacts\":{\"facts\":{\"employee.joinDate\":{\"value\":\"1990-01-01\"}}}}"),
                201);
        assertThat(spoof.get("requestedFacts")
                        .get("facts")
                        .get("employee.joinDate")
                        .get("value")
                        .asString())
                .isEqualTo("2021-03-15");
    }

    @Test
    void ownerCancelsUntilGenerationStarts() throws Exception {
        String id = create(8, "SERVICE_LETTER").get("id").asString();
        call(
                as(post("/api/documents/letters/" + id + "/cancel"), 8, "EMPLOYEE")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":5}"),
                409);
        JsonNode cancelled = call(
                as(post("/api/documents/letters/" + id + "/cancel"), 8, "EMPLOYEE")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":0}"),
                200);
        assertThat(cancelled.get("status").asString()).isEqualTo("CANCELLED");
        call(
                as(post("/api/documents/letters/" + id + "/cancel"), 8, "EMPLOYEE")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":1}"),
                409);
        call(as(review("approve", id, 1, null), 7, "HR_MANAGER"), 409);
        assertThat(outboxTypes(id)).containsExactly("letter.requested", "letter.cancelled");
    }

    @Test
    void hrManagesVersionedTemplatesWithRequiredPlaceholders() throws Exception {
        String old = create(8, "SERVICE_LETTER").get("id").asString();
        String bodyMissing = "{{employee.fullName}} joined on {{employee.joinDate}}.";
        call(
                as(post("/api/documents/letters/templates"), 7, "HR_MANAGER")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(
                                java.util.Map.of("type", "SERVICE_LETTER", "title", "v2", "body", bodyMissing))),
                400);
        call(
                as(post("/api/documents/letters/templates"), 7, "HR_MANAGER")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(
                                json.writeValueAsString(
                                        java.util.Map.of(
                                                "type",
                                                "SERVICE_LETTER",
                                                "title",
                                                "v2",
                                                "body",
                                                "To {{request.recipient}}: {{employee.fullName}} since {{employee.joinDate}}, salary {{employee.salary}}"))),
                400);
        call(
                as(post("/api/documents/letters/templates"), 7, "HR_MANAGER")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(
                                json.writeValueAsString(
                                        java.util.Map.of(
                                                "type",
                                                "SERVICE_LETTER",
                                                "title",
                                                "v2",
                                                "body",
                                                "To {{request.recipient}}: {{employee.fullName}} since {{employee.joinDate}} {{employee."))),
                400);
        JsonNode v2 = call(
                as(post("/api/documents/letters/templates"), 7, "HR_MANAGER")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(
                                json.writeValueAsString(
                                        java.util.Map.of(
                                                "type",
                                                "SERVICE_LETTER",
                                                "title",
                                                "Service letter (2027)",
                                                "body",
                                                "To {{request.recipient}}:\n{{employee.fullName}} has served since {{employee.joinDate}} in department {{employee.departmentId}}."))),
                201);
        assertThat(v2.get("version").asInt()).isEqualTo(2);
        call(
                as(post("/api/documents/letters/templates"), 8, "EMPLOYEE")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(
                                java.util.Map.of("type", "SERVICE_LETTER", "title", "x", "body", "x"))),
                403);
        assertThatThrownBy(() -> jdbc.update("UPDATE letter_template SET body='x' WHERE version=1"))
                .hasMessageContaining("immutable");
        // Existing requests keep the version they were made with; new ones use the newest.
        assertThat(call(as(get("/api/documents/letters/" + old), 8, "EMPLOYEE"), 200)
                        .get("template")
                        .get("version")
                        .asInt())
                .isEqualTo(1);
        JsonNode fresh = create(9, "SERVICE_LETTER");
        assertThat(fresh.get("template").get("version").asInt()).isEqualTo(2);
        // The new template needs a department the projection does not have: flagged, not invented.
        assertThat(fresh.get("missingFacts").valueStream().map(JsonNode::asString))
                .containsExactly("employee.departmentId");
        assertThat(call(as(get("/api/documents/letters/templates/placeholders"), 7, "HR_MANAGER"), 200)
                        .findValuesAsString("name"))
                .contains("employee.fullName", "request.recipient", "letter.date");
    }
}
