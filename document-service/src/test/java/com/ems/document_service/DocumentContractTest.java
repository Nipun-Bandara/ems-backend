package com.ems.document_service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.ems.common.contract.EventContract;
import com.ems.common.contract.OpenApiContract;
import com.ems.document_service.employee.EmployeeProjection;
import com.ems.document_service.letter.LetterType;
import com.ems.document_service.letter.generation.GenerationWorker;
import com.ems.document_service.letter.issue.RenderWorker;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.UUID;
import java.util.stream.StreamSupport;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.support.converter.JacksonJsonMessageConverter;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Provider side of document-service's contracts (docs/contracts.md): the document and letter
 * endpoints the frontend uses, from request to issued letter, checked against openapi.json, and
 * document.letter.issued as the outbox would send it. Setup follows LetterIssueIntegrationTest.
 */
@SpringBootTest(
        properties = {
            "ems.messaging.enabled=false",
            "management.health.rabbit.enabled=false",
            "spring.config.import=",
            "ems.letters.generation.worker-enabled=false",
            "ems.letters.render.worker-enabled=false",
            "ems.letters.render.organisation-name=Contract Test Ltd",
            "ems.letters.render.zone=Asia/Colombo"
        })
@ActiveProfiles("test")
@AutoConfigureMockMvc
@Testcontainers
class DocumentContractTest {
    @Container
    static final PostgreSQLContainer DB = new PostgreSQLContainer("postgres:17").withDatabaseName("contract_test");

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
        p.add("ems.storage.endpoint", DocumentContractTest::minio);
        p.add("ems.storage.public-endpoint", DocumentContractTest::minio);
        p.add("ems.storage.access-key", () -> "ems_minio");
        p.add("ems.storage.secret-key", () -> "ems_local_dev");
        p.add("ems.storage.path-style-access", () -> true);
    }

    static String minio() {
        return "http://" + MINIO.getHost() + ":" + MINIO.getMappedPort(9000);
    }

    static final OpenApiContract API = OpenApiContract.of("document");
    static final Instant AS_OF = Instant.parse("2026-11-01T00:00:00Z");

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
    GenerationWorker generationWorker;

    @Autowired
    RenderWorker renderWorker;

    @Autowired
    com.ems.document_service.employee.EmployeeEventHandler employeeEvents;

    /** Users: 7 = HR_MANAGER, 8 = owner, 9 = another employee. */
    @Test
    void letterLifecycleDocumentsPaginationAndIssuedEventMatchTheContracts() throws Exception {
        tx.executeWithoutResult(s -> {
            for (long user : new long[] {7, 8, 9}) {
                employees.lockAndCreate(user);
                employees.identity(
                        user, new EmployeeProjection.Identity("u" + user + "@test.local", "u" + user, true), AS_OF);
                employees.profile(
                        user,
                        new EmployeeProjection.Profile(
                                "First" + user, "Last" + user, 5L, LocalDate.of(2021, 3, 15), null),
                        AS_OF);
            }
        });

        verify(as(get("/api/documents/letters/permissions"), 8, "EMPLOYEE"), 200);
        String id = body(verify(
                        as(post("/api/documents/letters"), 8, "EMPLOYEE")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"type\":\"SERVICE_LETTER\",\"purpose\":\"Bank loan\","
                                        + "\"recipient\":\"The Manager, Contract Bank\"}"),
                        201))
                .path("id")
                .asString();
        verify(as(get("/api/documents/letters/me?page=0&limit=1"), 8, "EMPLOYEE"), 200);
        verify(as(get("/api/documents/letters/" + id), 8, "EMPLOYEE"), 200);
        verify(hr(get("/api/documents/letters/review")), 200);

        // Review flow, each response checked.
        verify(hr(post("/api/documents/letters/review/" + id + "/approve")).content("{\"version\":0}"), 200);
        verify(
                hr(post("/api/documents/letters/review/" + id + "/generate"))
                        .content("{\"version\":1,\"generator\":\"TEMPLATE\"}"),
                202);
        assertThat(generationWorker.runOnce()).isEqualTo(1);
        verify(hr(get("/api/documents/letters/review/" + id + "/generation")), 200);
        verify(
                hr(post("/api/documents/letters/review/" + id + "/drafts/" + currentDraft(id) + "/approve"))
                        .content("{\"version\":" + version(id) + "}"),
                200);
        String renderId = body(verify(
                        hr(post("/api/documents/letters/review/" + id + "/pdf"))
                                .content("{\"version\":" + version(id) + ",\"draftId\":\"" + currentDraft(id) + "\"}"),
                        202))
                .at("/activeRender/id")
                .asString();
        assertThat(renderWorker.runOnce()).isEqualTo(1);
        verify(hr(get("/api/documents/letters/review/" + id + "/pdf")), 200);
        verify(as(get("/api/documents/letters/" + id + "/issued"), 8, "EMPLOYEE"), 404);
        verify(
                hr(post("/api/documents/letters/review/" + id + "/issue"))
                        .content("{\"version\":" + version(id) + ",\"renderId\":\"" + renderId + "\"}"),
                200);
        verify(
                hr(post("/api/documents/letters/review/" + id + "/issue"))
                        .content("{\"version\":" + version(id) + ",\"renderId\":\"" + renderId + "\"}"),
                409);

        // Owner: issued letter, download link, and the document in their paginated list.
        String documentId = body(verify(as(get("/api/documents/letters/" + id + "/issued"), 8, "EMPLOYEE"), 200))
                .path("documentId")
                .asString();
        verify(as(get("/api/documents/letters/" + id + "/issued/download"), 8, "EMPLOYEE"), 200);
        JsonNode page = body(verify(as(get("/api/documents/me?page=0&limit=1"), 8, "EMPLOYEE"), 200));
        assertThat(page.path("total").asLong()).isEqualTo(1);
        assertThat(page.path("hasNext").asBoolean()).isFalse();
        verify(as(get("/api/documents/" + documentId), 8, "EMPLOYEE"), 200);

        // Errors: unauthenticated, other employee, HR-only route, unknown id, bad paging.
        verify(get("/api/documents/me"), 401);
        verify(as(get("/api/documents/" + documentId), 9, "EMPLOYEE"), 404);
        verify(as(get("/api/documents/letters/review"), 8, "EMPLOYEE"), 403);
        verify(as(get("/api/documents/letters/" + UUID.randomUUID()), 8, "EMPLOYEE"), 404);
        verify(as(get("/api/documents/me?limit=0"), 8, "EMPLOYEE"), 400);

        // The issued event, through the converter RabbitTopologyConfig builds from this JsonMapper.
        var envelope = EventContract.fromOutbox(jdbc, "document.letter.issued", id);
        JsonNode wire = EventContract.of("document.letter.issued", 1)
                .assertOnWire(new JacksonJsonMessageConverter(json), envelope);
        assertThat(wire.at("/payload/documentId").asString()).isEqualTo(documentId);
        assertThat(wire.at("/payload/letterType").asString()).isEqualTo("SERVICE_LETTER");
    }

    /** Every letter type the producer can issue is in the v1 schema's enum, and nothing else. */
    @Test
    void letterTypesMatchTheEventSchema() {
        JsonNode values = EventContract.of("document.letter.issued", 1)
                .schemaJson()
                .at("/properties/payload/properties/letterType/enum");
        assertThat(StreamSupport.stream(values.spliterator(), false).map(JsonNode::asString))
                .containsExactlyInAnyOrder(
                        Arrays.stream(LetterType.values()).map(Enum::name).toArray(String[]::new));
    }

    /**
     * Consumer side of user.assignment.updated (contracts/consumers/document-service.assignment.json):
     * every fixture, from its broker bytes, delivered twice, projects once.
     */
    @Test
    void assignmentConsumerProjectsEveryFixtureExactlyOnce() {
        EventContract.of("user.assignment.updated", 1).fixtures().forEach((name, fixture) -> {
            long user = fixture.at("/payload/userId").asLong();
            UUID eventId = UUID.fromString(fixture.path("eventId").asString());
            jdbc.update("DELETE FROM employee_projection WHERE user_id=?", user);
            jdbc.update("DELETE FROM processed_event WHERE event_id=?", eventId);
            byte[] wire = EventContract.bytes(fixture);
            employeeEvents.apply(EventContract.fromWire(new JacksonJsonMessageConverter(json), wire));
            employeeEvents.apply(EventContract.fromWire(new JacksonJsonMessageConverter(json), wire));
            JsonNode department = fixture.at("/payload/departmentId");
            assertThat(jdbc.queryForObject(
                            "SELECT department_id FROM employee_projection WHERE user_id=?", Long.class, user))
                    .as(name)
                    .isEqualTo(department.isNull() ? null : department.asLong());
            assertThat(jdbc.queryForObject(
                            "SELECT count(*) FROM processed_event WHERE consumer='document.employee-projection' AND event_id=?",
                            Integer.class,
                            eventId))
                    .as(name)
                    .isEqualTo(1);
        });
    }

    private MvcResult verify(MockHttpServletRequestBuilder request, int expectedStatus) throws Exception {
        MvcResult result = mvc.perform(request).andReturn();
        assertThat(result.getResponse().getStatus())
                .as(result.getRequest().getMethod() + " " + result.getRequest().getRequestURI() + ": "
                        + result.getResponse().getContentAsString())
                .isEqualTo(expectedStatus);
        API.assertResponse(result);
        return result;
    }

    private JsonNode body(MvcResult result) throws Exception {
        return json.readTree(result.getResponse().getContentAsString());
    }

    private static MockHttpServletRequestBuilder as(MockHttpServletRequestBuilder r, long user, String role) {
        return r.header("X-User-Id", String.valueOf(user)).header("X-User-Roles", role);
    }

    private static MockHttpServletRequestBuilder hr(MockHttpServletRequestBuilder r) {
        return as(r, 7, "HR_MANAGER").contentType(MediaType.APPLICATION_JSON);
    }

    private long version(String id) {
        return jdbc.queryForObject("SELECT version FROM letter_request WHERE id=?::uuid", Long.class, id);
    }

    private String currentDraft(String id) {
        return jdbc.queryForObject(
                "SELECT current_draft_id::text FROM letter_request WHERE id=?::uuid", String.class, id);
    }
}
