package com.ems.recruitment_service;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.ems.common.storage.StorageService;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.*;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.web.server.ResponseStatusException;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(
        properties = {
            "ems.messaging.enabled=false",
            "spring.config.import=",
            "ems.storage.enabled=true",
            "ems.recruitment.cv-cleanup-ms=3600000",
            "ems.recruitment.retention.poll-ms=3600000"
        })
@ActiveProfiles("test")
@AutoConfigureMockMvc
@Testcontainers
class ReferralIntegrationTest {
    @Container
    static final PostgreSQLContainer DB = new PostgreSQLContainer("postgres:17").withDatabaseName("referral_test");

    @Container
    static final GenericContainer<?> MINIO = new GenericContainer<>("minio/minio:latest")
            .withEnv("MINIO_ROOT_USER", "ems_minio")
            .withEnv("MINIO_ROOT_PASSWORD", "ems_local_dev")
            .withCommand("server", "/data")
            .withExposedPorts(9000)
            .waitingFor(Wait.forHttp("/minio/health/ready").forPort(9000));

    @DynamicPropertySource
    static void config(DynamicPropertyRegistry p) {
        p.add("spring.datasource.url", DB::getJdbcUrl);
        p.add("spring.datasource.username", DB::getUsername);
        p.add("spring.datasource.password", DB::getPassword);
        p.add("ems.storage.endpoint", () -> "http://" + MINIO.getHost() + ":" + MINIO.getMappedPort(9000));
        p.add("ems.storage.access-key", () -> "ems_minio");
        p.add("ems.storage.secret-key", () -> "ems_local_dev");
        p.add("ems.storage.path-style-access", () -> true);
    }

    static final byte[] PDF = "%PDF-1.4\nreferral test\n%%EOF".getBytes(StandardCharsets.US_ASCII);
    static final long REFERRER = 101, OTHER = 102, INACTIVE = 103, HR = 201, ADMIN = 202;

    @Autowired
    MockMvc mvc;

    @Autowired
    JsonMapper json;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    VacancyService vacancies;

    @Autowired
    DepartmentProjection departments;

    @Autowired
    ReferrerProjection referrers;

    @Autowired
    ReferralService referrals;

    @Autowired
    ReferralRetention retention;

    @Autowired
    ReferralCleanup cleanup;

    @Autowired
    StorageService storage;

    final HttpClient http = HttpClient.newHttpClient();
    UUID vacancy;

    @BeforeEach
    void setUp() {
        jdbc.execute("TRUNCATE referral_history, referral, referral_cv, referrer_projection, vacancy_audit, vacancy,"
                + " department_projection, outbox_event");
        departments.upsert(10, "Engineering", Instant.now().minusSeconds(60));
        for (long user : new long[] {REFERRER, OTHER, HR, ADMIN})
            referrers.upsert(user, true, Instant.now().minusSeconds(60));
        vacancy = openVacancy("Backend engineer");
    }

    private UUID openVacancy(String title) {
        var draft = vacancies.create(
                1,
                new Models.VacancyInput(
                        null,
                        title,
                        "Build services",
                        10L,
                        "Colombo",
                        Models.EmploymentType.FULL_TIME,
                        1,
                        LocalDate.now().plusDays(30)));
        return vacancies.open(1, draft.id(), 0).id();
    }

    private ResultActions call(MockHttpServletRequestBuilder request, long user, String role, Object body)
            throws Exception {
        request.header("X-User-Id", String.valueOf(user)).header("X-User-Roles", role);
        if (body != null) request.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body));
        return mvc.perform(request);
    }

    private JsonNode read(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsString());
    }

    private UUID cv(long user, UUID vacancyId) throws Exception {
        var intent = read(call(
                        post("/api/recruitment/vacancies/" + vacancyId + "/referral-cvs"),
                        user,
                        "EMPLOYEE",
                        Map.of("filename", "candidate.pdf", "contentType", "application/pdf", "size", PDF.length))
                .andExpect(status().isOk()));
        var upload = http.send(
                HttpRequest.newBuilder(URI.create(intent.get("uploadUrl").asString()))
                        .header("Content-Type", "application/pdf")
                        .header("If-None-Match", "*")
                        .PUT(HttpRequest.BodyPublishers.ofByteArray(PDF))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(upload.statusCode()).as(upload.body()).isEqualTo(200);
        UUID id = UUID.fromString(intent.get("intentId").asString());
        call(put("/api/recruitment/referral-cvs/" + id + "/finalize"), user, "EMPLOYEE", null)
                .andExpect(status().isOk());
        return id;
    }

    private Map<String, Object> referral(UUID vacancyId, String email, UUID cv) {
        var body = new LinkedHashMap<String, Object>();
        body.put("vacancyId", vacancyId);
        body.put("candidateName", "Ada Candidate");
        body.put("candidateEmail", email);
        body.put("consentConfirmed", true);
        body.put("cvId", cv);
        return body;
    }

    private String submit(long user, String role, String email) throws Exception {
        return read(call(post("/api/recruitment/referrals"), user, role, referral(vacancy, email, cv(user, vacancy)))
                        .andExpect(status().isCreated()))
                .get("id")
                .asString();
    }

    private ResultActions decide(long user, String role, String id, long version, String status, String note)
            throws Exception {
        var body = new HashMap<String, Object>(Map.of("version", version, "status", status));
        if (note != null) body.put("note", note);
        return call(post("/api/recruitment/admin/referrals/" + id + "/status"), user, role, body);
    }

    private byte[] fetch(String url) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(url)).build(), HttpResponse.BodyHandlers.ofByteArray())
                .body();
    }

    @Test
    void referrerSubmitsHrReviewsAndOthersSeeNothing() throws Exception {
        String id = submit(REFERRER, "EMPLOYEE", "ada@example.test");
        String base = "/api/recruitment/referrals/" + id;
        call(get(base), REFERRER, "EMPLOYEE", null)
                .andExpect(jsonPath("$.status").value("SUBMITTED"))
                .andExpect(jsonPath("$.candidateEmail").value("ada@example.test"))
                .andExpect(jsonPath("$.history.length()").value(1));
        var own = read(call(get(base + "/cv"), REFERRER, "EMPLOYEE", null).andExpect(status().isOk()));
        assertThat(fetch(own.get("url").asString())).isEqualTo(PDF);

        // A different employee: no detail, no CV, no HR routes, nothing in their list.
        call(get(base), OTHER, "EMPLOYEE", null).andExpect(status().isNotFound());
        call(get(base + "/cv"), OTHER, "EMPLOYEE", null).andExpect(status().isNotFound());
        call(get("/api/recruitment/referrals/me"), OTHER, "EMPLOYEE", null)
                .andExpect(jsonPath("$.items.length()").value(0));
        for (String path : List.of("", "/" + id, "/" + id + "/cv"))
            call(get("/api/recruitment/admin/referrals" + path), OTHER, "EMPLOYEE", null)
                    .andExpect(status().isForbidden());
        decide(OTHER, "EMPLOYEE", id, 0, "IN_REVIEW", null).andExpect(status().isForbidden());

        call(get("/api/recruitment/admin/referrals?vacancyId=" + vacancy + "&status=SUBMITTED"), HR, "HR_MANAGER", null)
                .andExpect(jsonPath("$.items[0].id").value(id))
                .andExpect(jsonPath("$.items[0].referrerUserId").value(REFERRER));
        var hrCv = read(call(get("/api/recruitment/admin/referrals/" + id + "/cv"), HR, "HR_MANAGER", null)
                .andExpect(status().isOk()));
        assertThat(fetch(hrCv.get("url").asString())).isEqualTo(PDF);

        decide(HR, "HR_MANAGER", id, 0, "ACCEPTED", null).andExpect(status().isConflict());
        decide(HR, "HR_MANAGER", id, 0, "IN_REVIEW", null).andExpect(status().isOk());
        decide(HR, "HR_MANAGER", id, 0, "REJECTED", "stale").andExpect(status().isConflict());
        decide(HR, "HR_MANAGER", id, 1, "REJECTED", " ").andExpect(status().isBadRequest());
        decide(HR, "HR_MANAGER", id, 1, "ACCEPTED", "Internal: strong fit")
                .andExpect(jsonPath("$.status").value("ACCEPTED"))
                .andExpect(jsonPath("$.history[2].note").value("Internal: strong fit"))
                .andExpect(jsonPath("$.history[2].actorUserId").value(HR));
        decide(HR, "HR_MANAGER", id, 2, "REJECTED", "no").andExpect(status().isConflict());

        // History survives a fresh read; the referrer never sees HR notes or reviewer identity.
        var owner = call(get(base), REFERRER, "EMPLOYEE", null)
                .andExpect(jsonPath("$.history[*].status")
                        .value(org.hamcrest.Matchers.contains("SUBMITTED", "IN_REVIEW", "ACCEPTED")))
                .andReturn()
                .getResponse()
                .getContentAsString();
        assertThat(owner).doesNotContain("strong fit", "actorUserId", "referrerUserId");

        var events = jdbc.queryForList(
                "SELECT type,payload::text p FROM outbox_event WHERE type LIKE 'referral.%' ORDER BY created_at");
        assertThat(events)
                .extracting(e -> e.get("type"))
                .containsExactly("referral.submitted", "referral.status-changed", "referral.status-changed");
        for (var event : events)
            assertThat((String) event.get("p"))
                    .contains(id, "Backend engineer")
                    .doesNotContain("ada@example.test", "Ada Candidate", "recruitment/", "strong fit");
    }

    @Test
    void reviewersCannotDecideTheirOwnReferrals() throws Exception {
        String id = submit(HR, "HR_MANAGER", "own@example.test");
        decide(HR, "HR_MANAGER", id, 0, "IN_REVIEW", null).andExpect(status().isForbidden());
        decide(ADMIN, "SYSTEM_ADMIN", id, 0, "IN_REVIEW", null).andExpect(status().isOk());
    }

    @Test
    void duplicateActiveReferralsAreRejectedEvenWhenConcurrent() throws Exception {
        UUID first = cv(REFERRER, vacancy), second = cv(OTHER, vacancy);
        var start = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var a = pool.submit(() -> {
                start.await();
                return referrals.submit(REFERRER, input(" Dup@Example.TEST ", first));
            });
            var b = pool.submit(() -> {
                start.await();
                return referrals.submit(OTHER, input("dup@example.test", second));
            });
            start.countDown();
            int created = 0, conflicts = 0;
            for (var future : List.of(a, b)) {
                try {
                    future.get(30, TimeUnit.SECONDS);
                    created++;
                } catch (ExecutionException failure) {
                    assertThat(failure.getCause()).isInstanceOf(ResponseStatusException.class);
                    assertThat(((ResponseStatusException) failure.getCause())
                                    .getStatusCode()
                                    .value())
                            .isEqualTo(409);
                    conflicts++;
                }
            }
            assertThat(created).isOne();
            assertThat(conflicts).isOne();
        } finally {
            pool.shutdownNow();
        }
        String id = jdbc.queryForObject("SELECT id::text FROM referral", String.class);
        decide(HR, "HR_MANAGER", id, 0, "REJECTED", "Not a match").andExpect(status().isOk());
        // Once rejected the candidate may be referred again.
        submit(OTHER, "EMPLOYEE", "DUP@example.test");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM referral", Integer.class))
                .isEqualTo(2);
    }

    private Models.ReferralInput input(String email, UUID cv) {
        return new Models.ReferralInput(vacancy, "Dup Candidate", email, true, cv);
    }

    @Test
    void closedAndExpiredVacanciesRefuseReferrals() throws Exception {
        UUID ready = cv(REFERRER, vacancy);
        vacancies.close(1, vacancy, 1);
        call(post("/api/recruitment/referrals"), REFERRER, "EMPLOYEE", referral(vacancy, "late@example.test", ready))
                .andExpect(status().isConflict());
        call(
                        post("/api/recruitment/vacancies/" + vacancy + "/referral-cvs"),
                        REFERRER,
                        "EMPLOYEE",
                        Map.of("filename", "a.pdf", "contentType", "application/pdf", "size", 5))
                .andExpect(status().isConflict());

        UUID expiring = openVacancy("Analyst");
        UUID cv = cv(REFERRER, expiring);
        jdbc.update(
                "UPDATE vacancy SET closing_date=? WHERE id=?", LocalDate.now().minusDays(2), expiring);
        call(post("/api/recruitment/referrals"), REFERRER, "EMPLOYEE", referral(expiring, "late@example.test", cv))
                .andExpect(status().isConflict());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM referral", Integer.class))
                .isZero();
    }

    @Test
    void cvAndInputValidation() throws Exception {
        var upload = new HashMap<String, Object>(
                Map.of("filename", "cv.docx", "contentType", "application/msword", "size", 5));
        call(post("/api/recruitment/vacancies/" + vacancy + "/referral-cvs"), REFERRER, "EMPLOYEE", upload)
                .andExpect(status().isBadRequest());
        upload.put("contentType", "application/pdf");
        upload.put("size", 10L * 1024 * 1024 + 1);
        call(post("/api/recruitment/vacancies/" + vacancy + "/referral-cvs"), REFERRER, "EMPLOYEE", upload)
                .andExpect(status().isBadRequest());
        upload.put("size", 5);
        var unfinished = UUID.fromString(read(call(
                        post("/api/recruitment/vacancies/" + vacancy + "/referral-cvs"), REFERRER, "EMPLOYEE", upload))
                .get("intentId")
                .asString());
        call(put("/api/recruitment/referral-cvs/" + unfinished + "/finalize"), REFERRER, "EMPLOYEE", null)
                .andExpect(status().isBadRequest());
        call(post("/api/recruitment/referrals"), REFERRER, "EMPLOYEE", referral(vacancy, "a@example.test", unfinished))
                .andExpect(status().isBadRequest());

        UUID others = cv(OTHER, vacancy);
        call(post("/api/recruitment/referrals"), REFERRER, "EMPLOYEE", referral(vacancy, "a@example.test", others))
                .andExpect(status().isBadRequest());
        call(put("/api/recruitment/referral-cvs/" + others + "/finalize"), REFERRER, "EMPLOYEE", null)
                .andExpect(status().isNotFound());

        UUID mine = cv(REFERRER, vacancy);
        var noConsent = referral(vacancy, "a@example.test", mine);
        noConsent.put("consentConfirmed", false);
        call(post("/api/recruitment/referrals"), REFERRER, "EMPLOYEE", noConsent)
                .andExpect(status().isBadRequest());
        var badEmail = referral(vacancy, "not-an-email", mine);
        call(post("/api/recruitment/referrals"), REFERRER, "EMPLOYEE", badEmail).andExpect(status().isBadRequest());
        call(post("/api/recruitment/referrals"), REFERRER, "EMPLOYEE", referral(vacancy, "a@example.test", mine))
                .andExpect(status().isCreated());
        // Same CV again, different candidate: the CV is already attached.
        call(post("/api/recruitment/referrals"), REFERRER, "EMPLOYEE", referral(vacancy, "b@example.test", mine))
                .andExpect(status().isConflict());
        call(delete("/api/recruitment/referral-cvs/" + mine), REFERRER, "EMPLOYEE", null)
                .andExpect(status().isConflict());
    }

    @Test
    void unknownAndDeactivatedReferrersAreRefused() throws Exception {
        call(get("/api/recruitment/referrals/permissions"), INACTIVE, "EMPLOYEE", null)
                .andExpect(jsonPath("$.canRefer").value(false));
        call(
                        post("/api/recruitment/vacancies/" + vacancy + "/referral-cvs"),
                        INACTIVE,
                        "EMPLOYEE",
                        Map.of("filename", "a.pdf", "contentType", "application/pdf", "size", 5))
                .andExpect(status().isForbidden());
        call(get("/api/recruitment/referrals/me"), INACTIVE, "EMPLOYEE", null).andExpect(status().isForbidden());

        String id = submit(REFERRER, "EMPLOYEE", "x@example.test");
        var deactivate = Map.of(
                "asOf", Instant.now().toString(), "referrers", List.of(Map.of("userId", REFERRER, "active", false)));
        call(put("/api/recruitment/admin/referrers"), HR, "HR_MANAGER", deactivate)
                .andExpect(status().isForbidden());
        call(put("/api/recruitment/admin/referrers"), ADMIN, "SYSTEM_ADMIN", deactivate)
                .andExpect(status().isNoContent());
        call(get("/api/recruitment/referrals/" + id), REFERRER, "EMPLOYEE", null)
                .andExpect(status().isForbidden());
        call(get("/api/recruitment/referrals/" + id + "/cv"), REFERRER, "EMPLOYEE", null)
                .andExpect(status().isForbidden());
        // An older observation cannot reactivate them.
        referrers.upsert(REFERRER, true, Instant.now().minusSeconds(3600));
        assertThat(referrers.active(REFERRER)).isFalse();
    }

    @Test
    void retentionRemovesCandidateDataAndCleanupRemovesObjects() throws Exception {
        String id = submit(REFERRER, "EMPLOYEE", "old@example.test");
        decide(HR, "HR_MANAGER", id, 0, "REJECTED", "Contains Ada's phone").andExpect(status().isOk());
        String key = jdbc.queryForObject(
                "SELECT c.object_key FROM referral r JOIN referral_cv c ON c.id=r.cv_id WHERE r.id=?::uuid",
                String.class,
                id);
        assertThat(retention.anonymize(Duration.ofDays(1))).isZero();
        jdbc.update("UPDATE referral SET decided_at=now()-interval '400 days' WHERE id=?::uuid", id);
        assertThat(retention.anonymize(Duration.ofDays(365))).isOne();

        call(get("/api/recruitment/admin/referrals/" + id), HR, "HR_MANAGER", null)
                .andExpect(jsonPath("$.anonymized").value(true))
                .andExpect(jsonPath("$.candidateName").doesNotExist())
                .andExpect(jsonPath("$.candidateEmail").doesNotExist())
                .andExpect(jsonPath("$.history.length()").value(2))
                .andExpect(jsonPath("$.history[1].note").doesNotExist());
        call(get("/api/recruitment/referrals/" + id + "/cv"), REFERRER, "EMPLOYEE", null)
                .andExpect(status().isNotFound());

        // Also an abandoned, never-finished upload.
        var abandoned = read(call(
                post("/api/recruitment/vacancies/" + vacancy + "/referral-cvs"),
                REFERRER,
                "EMPLOYEE",
                Map.of("filename", "a.pdf", "contentType", "application/pdf", "size", 5)));
        jdbc.update("UPDATE referral_cv SET expires_at=now()-interval '1 hour'");
        cleanup.cleanup();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM referral_cv", Integer.class))
                .isZero();
        assertThatThrownBy(() -> storage.head(ReferralService.BUCKET, key))
                .isInstanceOf(software.amazon.awssdk.services.s3.model.S3Exception.class);
        assertThat(abandoned.get("intentId")).isNotNull();
    }
}
