package com.ems.document_service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.ems.document_service.document.DocumentService;
import com.ems.document_service.employee.EmployeeProjection;
import com.ems.document_service.letter.generation.GenerationWorker;
import com.ems.document_service.letter.issue.LetterPdfRenderer;
import com.ems.document_service.letter.issue.LetterPdfStore;
import com.ems.document_service.letter.issue.RenderWorker;
import java.lang.reflect.Constructor;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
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
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * PDF rendering and issue (item 47) on real PostgreSQL and MinIO. Workers are driven by the tests
 * ({@code runOnce}); storage faults are injected with a spy on {@link LetterPdfStore}.
 *
 * <p>Users: 7 and 6 = HR_MANAGER, 8 = employee (owner), 9 = another employee.
 */
@SpringBootTest(
        properties = {
            "ems.messaging.enabled=false",
            "management.health.rabbit.enabled=false",
            "spring.config.import=",
            "ems.letters.generation.worker-enabled=false",
            "ems.letters.render.worker-enabled=false",
            "ems.letters.render.timeout=2s",
            "ems.letters.render.lease=3s",
            "ems.letters.render.max-attempts=3",
            "ems.letters.render.retry-backoff=0s",
            "ems.letters.render.organisation-name=Ceylon Software (Pvt) Ltd",
            "ems.letters.render.zone=Asia/Colombo"
        })
@ActiveProfiles("test")
@AutoConfigureMockMvc
@Testcontainers
class LetterIssueIntegrationTest {
    @Container
    static final PostgreSQLContainer DB = new PostgreSQLContainer("postgres:17").withDatabaseName("issue_test");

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
        p.add("ems.storage.endpoint", LetterIssueIntegrationTest::minio);
        p.add("ems.storage.public-endpoint", LetterIssueIntegrationTest::minio);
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
    EmployeeProjection employees;

    @Autowired
    TransactionTemplate tx;

    @Autowired
    GenerationWorker generationWorker;

    @Autowired
    RenderWorker renderWorker;

    @Autowired
    S3Client s3;

    @Autowired
    com.ems.document_service.letter.issue.LetterIssueService issueService;

    @MockitoSpyBean
    LetterPdfStore store;

    static final Instant AS_OF = Instant.parse("2026-11-01T00:00:00Z");
    static final String LONG_FIRST = "Wolfeschlegelsteinhausenbergerdorff-Μαρία";
    static final String LONG_LAST = "Петрова-Łukasiewicz-Øvergård-Nguyễn";

    static MockHttpServletRequestBuilder as(MockHttpServletRequestBuilder r, long user, String role) {
        return r.header("X-User-Id", String.valueOf(user)).header("X-User-Roles", role);
    }

    @BeforeEach
    void setUp() {
        reset(store);
        jdbc.execute(
                "TRUNCATE letter_issue, letter_render, letter_draft_approval, letter_draft, letter_generation_job,"
                        + " letter_request_history, letter_request, letter_reviewer, outbox_event, document_audit, document CASCADE");
        tx.executeWithoutResult(s -> {
            for (long user : new long[] {6, 7, 8, 9}) {
                employees.lockAndCreate(user);
                employees.identity(
                        user, new EmployeeProjection.Identity("u" + user + "@test.local", "u" + user, true), AS_OF);
            }
            employees.profile(
                    8,
                    new EmployeeProjection.Profile(LONG_FIRST, LONG_LAST, 5L, LocalDate.of(2021, 3, 15), null),
                    AS_OF);
            employees.profile(
                    6, new EmployeeProjection.Profile("Hiruni", "Fernando", 2L, LocalDate.of(2019, 6, 1), null), AS_OF);
            employees.profile(
                    9, new EmployeeProjection.Profile("නිමල්", "පෙරේරා", 5L, LocalDate.of(2022, 1, 10), null), AS_OF);
        });
    }

    JsonNode call(MockHttpServletRequestBuilder r, int expected) throws Exception {
        String s = mvc.perform(r)
                .andExpect(status().is(expected))
                .andReturn()
                .getResponse()
                .getContentAsString();
        return s.isEmpty() ? null : json.readTree(s);
    }

    MockHttpServletRequestBuilder hr(MockHttpServletRequestBuilder r) {
        return as(r, 7, "HR_MANAGER").contentType(MediaType.APPLICATION_JSON);
    }

    long version(String id) {
        return jdbc.queryForObject("SELECT version FROM letter_request WHERE id=?::uuid", Long.class, id);
    }

    /** Owner submits; HR 7 approves, generates a template draft and approves it. Returns the id. */
    String approvedDraft(long owner) throws Exception {
        JsonNode created = call(
                as(post("/api/documents/letters"), owner, "EMPLOYEE")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"type\":\"EMPLOYMENT_CONFIRMATION\",\"purpose\":\"Visa application for a"
                                + " conference & <family> visit\",\"recipient\":\"Embassy of the Federal Republic of"
                                + " Germany, Consular Section – Visa & Residence Permits\"}"),
                201);
        String id = created.get("id").asString();
        call(hr(post("/api/documents/letters/review/" + id + "/approve")).content("{\"version\":0}"), 200);
        call(
                hr(post("/api/documents/letters/review/" + id + "/generate"))
                        .content("{\"version\":1,\"generator\":\"TEMPLATE\"}"),
                202);
        assertThat(generationWorker.runOnce()).isEqualTo(1);
        approveCurrent(id);
        return id;
    }

    String currentDraft(String id) {
        return jdbc.queryForObject(
                "SELECT current_draft_id::text FROM letter_request WHERE id=?::uuid", String.class, id);
    }

    void approveCurrent(String id) throws Exception {
        call(
                hr(post("/api/documents/letters/review/" + id + "/drafts/" + currentDraft(id) + "/approve"))
                        .content("{\"version\":" + version(id) + "}"),
                200);
    }

    JsonNode prepare(String id, int expected) throws Exception {
        return call(
                hr(post("/api/documents/letters/review/" + id + "/pdf"))
                        .content("{\"version\":" + version(id) + ",\"draftId\":\"" + currentDraft(id) + "\"}"),
                expected);
    }

    MockHttpServletRequestBuilder issue(String id, String renderId, long user) {
        return as(post("/api/documents/letters/review/" + id + "/issue"), user, "HR_MANAGER")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"version\":" + version(id) + ",\"renderId\":\"" + renderId + "\"}");
    }

    JsonNode pdf(String id) throws Exception {
        return call(hr(get("/api/documents/letters/review/" + id + "/pdf")), 200);
    }

    String requestStatus(String id) {
        return jdbc.queryForObject("SELECT status FROM letter_request WHERE id=?::uuid", String.class, id);
    }

    int objects(String id) {
        return s3.listObjectsV2(r -> r.bucket(DocumentService.BUCKET).prefix("documents/8/letters/" + id + "/"))
                .keyCount();
    }

    static String sha256(byte[] b) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(b));
    }

    static LetterPdfStore.StorageUnavailable unavailable() throws Exception {
        Constructor<LetterPdfStore.StorageUnavailable> c =
                LetterPdfStore.StorageUnavailable.class.getDeclaredConstructor(String.class);
        c.setAccessible(true);
        return c.newInstance("Storage is unreachable");
    }

    @Test
    void approvedDraftIsRenderedStoredVerifiedAndIssuedOnce() throws Exception {
        String id = approvedDraft(8);
        assertThat(pdf(id).get("canPrepare").asBoolean()).isTrue();

        // Preparing twice queues one render.
        String renderId = prepare(id, 202).get("activeRender").get("id").asString();
        assertThat(prepare(id, 202).get("activeRender").get("id").asString()).isEqualTo(renderId);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM letter_render", Integer.class))
                .isEqualTo(1);
        // Rendering does not change the request's status.
        assertThat(requestStatus(id)).isEqualTo("DRAFT_READY");

        assertThat(renderWorker.runOnce()).isEqualTo(1);
        JsonNode o = pdf(id);
        JsonNode render = o.get("issuableRender");
        assertThat(render.get("id").asString()).isEqualTo(renderId);
        assertThat(render.get("status").asString()).isEqualTo("SUCCEEDED");
        assertThat(render.get("draftVersion").asInt()).isEqualTo(1);
        assertThat(render.get("templateVersion").asInt()).isEqualTo(1);
        assertThat(render.get("layoutVersion").asInt()).isEqualTo(LetterPdfRenderer.LAYOUT_VERSION);
        assertThat(render.get("sha256").asString()).matches("[0-9a-f]{64}");
        assertThat(render.has("objectKey")).isFalse();
        assertThat(o.get("canPrepare").asBoolean()).isFalse();

        // HR preview: a signed URL to exactly the recorded bytes.
        JsonNode preview = call(hr(get("/api/documents/letters/review/" + id + "/pdf/" + renderId + "/preview")), 200);
        byte[] previewBytes = HttpClient.newHttpClient()
                .send(
                        HttpRequest.newBuilder(URI.create(preview.get("url").asString()))
                                .build(),
                        HttpResponse.BodyHandlers.ofByteArray())
                .body();
        assertThat(sha256(previewBytes)).isEqualTo(render.get("sha256").asString());
        var text = new LetterPdfRenderer().verify(previewBytes, id, 1).text().replaceAll("\\s+", " ");
        // Long names wrap at hyphens; the extracted text then has a space at the line break.
        assertThat(text.replace("- ", "-")).contains(LONG_FIRST + " " + LONG_LAST);
        assertThat(text)
                .contains("Ceylon Software (Pvt) Ltd")
                .contains("Visa application for a conference & <family> visit")
                .contains("Not digitally signed")
                .doesNotContain("{{");

        // Owner sees nothing issued yet.
        call(as(get("/api/documents/letters/" + id + "/issued"), 8, "EMPLOYEE"), 404);

        // Two concurrent issue clicks: exactly one issued version.
        var start = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(2);
        var results = new ArrayList<java.util.concurrent.Future<Integer>>();
        for (long user : new long[] {7, 6})
            results.add(pool.submit((Callable<Integer>) () -> {
                start.await();
                return mvc.perform(issue(id, renderId, user))
                        .andReturn()
                        .getResponse()
                        .getStatus();
            }));
        start.countDown();
        var statuses = new ArrayList<Integer>();
        for (var r : results) statuses.add(r.get());
        pool.shutdown();
        assertThat(statuses).containsExactlyInAnyOrder(200, 409);
        assertThat(requestStatus(id)).isEqualTo("ISSUED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM letter_issue", Integer.class))
                .isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM document", Integer.class))
                .isEqualTo(1);
        call(issue(id, renderId, 7), 409);

        // Owner: issued version and a download of the same bytes.
        JsonNode issued = call(as(get("/api/documents/letters/" + id + "/issued"), 8, "EMPLOYEE"), 200);
        assertThat(issued.get("draftVersion").asInt()).isEqualTo(1);
        assertThat(issued.get("sha256").asString())
                .isEqualTo(render.get("sha256").asString());
        assertThat(issued.get("aiAssisted").asBoolean()).isFalse();
        JsonNode dl = call(as(get("/api/documents/letters/" + id + "/issued/download"), 8, "EMPLOYEE"), 200);
        byte[] downloaded = HttpClient.newHttpClient()
                .send(
                        HttpRequest.newBuilder(URI.create(dl.get("url").asString()))
                                .build(),
                        HttpResponse.BodyHandlers.ofByteArray())
                .body();
        assertThat(sha256(downloaded)).isEqualTo(issued.get("sha256").asString());
        call(as(get("/api/documents/letters/" + id + "/issued"), 7, "HR_MANAGER"), 200);

        // Nobody else: same 404 as a missing letter; review routes stay HR-only.
        call(as(get("/api/documents/letters/" + id + "/issued"), 9, "EMPLOYEE"), 404);
        call(as(get("/api/documents/letters/" + id + "/issued/download"), 9, "EMPLOYEE"), 404);
        call(as(get("/api/documents/letters/review/" + id + "/pdf"), 8, "EMPLOYEE"), 403);
        call(as(get("/api/documents/letters/review/" + id + "/pdf/" + renderId + "/preview"), 8, "EMPLOYEE"), 403);
        // The issued file also appears in the owner's documents. The document route keeps its own
        // checks: another employee gets 404 there too, recorded as ACCESS_DENIED.
        JsonNode mine = call(as(get("/api/documents/me"), 8, "EMPLOYEE"), 200);
        assertThat(mine.get("items").get(0).get("category").asString()).isEqualTo("EMPLOYMENT_LETTER");
        String documentId = issued.get("documentId").asString();
        call(as(get("/api/documents/" + documentId + "/download"), 9, "EMPLOYEE"), 404);
        assertThat(jdbc.queryForList("SELECT action FROM document_audit ORDER BY id", String.class))
                .containsExactly("CREATED", "DOWNLOAD_URL", "ACCESS_DENIED");

        // History and event: ids and status only.
        assertThat(jdbc.queryForObject(
                        "SELECT reason FROM letter_request_history WHERE request_id=?::uuid AND to_status='ISSUED'",
                        String.class,
                        id))
                .startsWith("Issued draft v1 as PDF");
        String payload = jdbc.queryForObject(
                "SELECT payload::text FROM outbox_event WHERE aggregate_id=? AND type='document.letter.issued'",
                String.class,
                id);
        assertThat(payload)
                .contains("\"status\": \"ISSUED\"", "\"employeeId\": 8", "documentId")
                .doesNotContain("Visa", "Embassy", LONG_LAST);
        // Issued records are immutable.
        assertThat(jdbc.queryForObject("SELECT count(*) FROM letter_issue", Integer.class))
                .isEqualTo(1);
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> jdbc.update("UPDATE letter_render SET file_name='x.pdf' WHERE id=?::uuid", renderId))
                .hasMessageContaining("immutable");
    }

    @Test
    void editingTheDraftAfterRenderingCannotIssueTheOlderPdf() throws Exception {
        String id = approvedDraft(8);
        String oldRender = prepare(id, 202).get("activeRender").get("id").asString();
        renderWorker.runOnce();

        // HR edits the draft: a new version, approval cleared.
        String body =
                jdbc.queryForObject("SELECT body FROM letter_draft WHERE id=?::uuid", String.class, currentDraft(id));
        call(
                hr(post("/api/documents/letters/review/" + id + "/drafts/" + currentDraft(id) + "/edit"))
                        .content(json.writeValueAsString(java.util.Map.of(
                                "version", version(id), "body", body + "\n\nYours faithfully,\nHuman Resources"))),
                200);
        assertThat(pdf(id).get("issuableRender").isNull()).isTrue();
        call(issue(id, oldRender, 7), 409);
        prepare(id, 409); // not approved yet

        approveCurrent(id);
        // Still refused: the old render is of draft v1, the approved draft is v2.
        assertThat(mvc.perform(issue(id, oldRender, 7))
                        .andReturn()
                        .getResponse()
                        .getContentAsString())
                .contains("approved draft changed");
        String newRender = prepare(id, 202).get("activeRender").get("id").asString();
        renderWorker.runOnce();
        JsonNode done = call(issue(id, newRender, 7), 200);
        assertThat(done.get("issued").get("draftVersion").asInt()).isEqualTo(2);
        assertThat(done.get("issued").get("renderId").asString()).isEqualTo(newRender);
        assertThat(requestStatus(id)).isEqualTo("ISSUED");
        // The older PDF is kept, never overwritten or issued.
        assertThat(objects(id)).isEqualTo(2);
        // Issued letters cannot be changed through the draft workflow either.
        call(
                hr(post("/api/documents/letters/review/" + id + "/generate"))
                        .content("{\"version\":" + version(id) + ",\"generator\":\"TEMPLATE\"}"),
                409);
    }

    @Test
    void storageFailuresRetryAndNeverIssueFalsely() throws Exception {
        String id = approvedDraft(8);
        String renderId = prepare(id, 202).get("activeRender").get("id").asString();

        // Storage down for every attempt: retried, then failed. The request is untouched.
        doThrow(unavailable()).when(store).putIfAbsent(anyString(), any());
        assertThat(renderWorker.runOnce()).isEqualTo(3);
        JsonNode failed = pdf(id).get("renders").get(0);
        assertThat(failed.get("status").asString()).isEqualTo("FAILED");
        assertThat(failed.get("attempts").asInt()).isEqualTo(3);
        assertThat(failed.get("lastError").asString()).startsWith("storage_unavailable");
        assertThat(requestStatus(id)).isEqualTo("DRAFT_READY");
        call(issue(id, renderId, 7), 409);
        assertThat(pdf(id).get("canPrepare").asBoolean()).isTrue();

        // Storage back: a new render succeeds.
        reset(store);
        String second = prepare(id, 202).get("activeRender").get("id").asString();
        assertThat(second).isNotEqualTo(renderId);
        renderWorker.runOnce();

        // Storage down at issue time: 503 and nothing issued.
        doThrow(unavailable()).when(store).read(anyString());
        call(issue(id, second, 7), 503);
        assertThat(requestStatus(id)).isEqualTo("DRAFT_READY");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM letter_issue", Integer.class))
                .isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM document", Integer.class))
                .isZero();
        reset(store);

        // The stored object was replaced behind our back: verification fails, nothing issued.
        String key = jdbc.queryForObject("SELECT object_key FROM letter_render WHERE id=?::uuid", String.class, second);
        s3.putObject(
                r -> r.bucket(DocumentService.BUCKET).key(key).contentType("application/pdf"),
                RequestBody.fromBytes("%PDF-1.7 tampered".getBytes()));
        assertThat(mvc.perform(issue(id, second, 7)).andReturn().getResponse().getContentAsString())
                .contains("could not be verified");
        assertThat(requestStatus(id)).isEqualTo("DRAFT_READY");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM letter_issue", Integer.class))
                .isZero();
        assertThat(jdbc.queryForObject(
                        "SELECT count(*) FROM outbox_event WHERE type='document.letter.issued'", Integer.class))
                .isZero();
    }

    @Test
    void aWorkerThatDiesMidRenderIsTakenOverAfterItsLease() throws Exception {
        String id = approvedDraft(8);
        prepare(id, 202);

        // A worker claims the render and dies (process killed): it stays RUNNING.
        String second = pdf(id).get("activeRender").get("id").asString();
        assertThat(issueService.claim()).isPresent();
        assertThat(jdbc.queryForObject("SELECT status FROM letter_render WHERE id=?::uuid", String.class, second))
                .isEqualTo("RUNNING");
        // Before the lease expires nothing is taken over; afterwards the next worker takes it.
        assertThat(renderWorker.runOnce()).isZero();
        Thread.sleep(3500);
        assertThat(renderWorker.runOnce()).isEqualTo(1);
        JsonNode r = pdf(id).get("issuableRender");
        assertThat(r.get("id").asString()).isEqualTo(second);
        assertThat(r.get("attempts").asInt()).isEqualTo(2);
        assertThat(objects(id)).isEqualTo(1);
        call(issue(id, second, 7), 200);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM letter_issue", Integer.class))
                .isEqualTo(1);
    }

    @Test
    void aRetryFindsThePdfAnEarlierAttemptStoredAndKeepsIt() throws Exception {
        String id = approvedDraft(8);
        String renderId = prepare(id, 202).get("activeRender").get("id").asString();
        String key =
                jdbc.queryForObject("SELECT object_key FROM letter_render WHERE id=?::uuid", String.class, renderId);
        // Only the first attempt fails, after its write succeeded.
        var first = new java.util.concurrent.atomic.AtomicBoolean(true);
        doAnswer(inv -> {
                    Object stored = inv.callRealMethod();
                    if (first.getAndSet(false)) throw unavailable();
                    return stored;
                })
                .when(store)
                .putIfAbsent(anyString(), any());
        assertThat(renderWorker.runOnce()).isEqualTo(2);
        reset(store);
        JsonNode r = pdf(id).get("issuableRender");
        assertThat(r.get("attempts").asInt()).isEqualTo(2);
        assertThat(objects(id)).isEqualTo(1);
        byte[] stored = s3.getObjectAsBytes(
                        b -> b.bucket(DocumentService.BUCKET).key(key))
                .asByteArray();
        // The recorded hash is of the object the first attempt wrote; the retry did not replace it.
        assertThat(sha256(stored)).isEqualTo(r.get("sha256").asString());
        call(issue(id, renderId, 7), 200);
    }

    @Test
    void unprintableTextIsRefusedAndHrCannotIssueTheirOwnLetter() throws Exception {
        // Sinhala needs shaping the bundled renderer does not do: refused before any render.
        String sinhala = approvedDraft(9);
        assertThat(mvc.perform(hr(post("/api/documents/letters/review/" + sinhala + "/pdf"))
                                .content("{\"version\":" + version(sinhala) + ",\"draftId\":\"" + currentDraft(sinhala)
                                        + "\"}"))
                        .andExpect(status().isConflict())
                        .andReturn()
                        .getResponse()
                        .getContentAsString())
                .contains("cannot print", "U+0D");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM letter_render", Integer.class))
                .isZero();

        // HR 6's own request: HR 7 prepares it, HR 6 cannot issue or preview it.
        String own = approvedDraft(6);
        String renderId = prepare(own, 202).get("activeRender").get("id").asString();
        renderWorker.runOnce();
        call(issue(own, renderId, 6), 403);
        call(as(get("/api/documents/letters/review/" + own + "/pdf/" + renderId + "/preview"), 6, "HR_MANAGER"), 403);
        call(issue(own, renderId, 7), 200);
        call(as(get("/api/documents/letters/" + own + "/issued/download"), 6, "HR_MANAGER"), 200);
    }

    @Test
    void unknownIdsAre404() throws Exception {
        String missing = java.util.UUID.randomUUID().toString();
        call(hr(get("/api/documents/letters/review/" + missing + "/pdf")), 404);
        call(as(get("/api/documents/letters/" + missing + "/issued"), 8, "EMPLOYEE"), 404);
        List<String> none = jdbc.queryForList("SELECT id::text FROM letter_render", String.class);
        assertThat(none).isEmpty();
    }
}
