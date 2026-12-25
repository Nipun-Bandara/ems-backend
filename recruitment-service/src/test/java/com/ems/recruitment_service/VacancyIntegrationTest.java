package com.ems.recruitment_service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.ems.common.event.EventEnvelope;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;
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
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(properties = {"ems.messaging.enabled=false", "spring.config.import=", "ems.storage.enabled=false"})
@ActiveProfiles("test")
@AutoConfigureMockMvc
@Testcontainers
class VacancyIntegrationTest {
    @Container
    static final PostgreSQLContainer DB = new PostgreSQLContainer("postgres:17").withDatabaseName("vacancy_test");

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", DB::getJdbcUrl);
        properties.add("spring.datasource.username", DB::getUsername);
        properties.add("spring.datasource.password", DB::getPassword);
    }

    static final String PATH = "/api/recruitment/vacancies";

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    JsonMapper json;

    @Autowired
    VacancyService vacancies;

    @Autowired
    ProjectionHandler events;

    @Autowired
    DepartmentProjection departments;

    @Autowired
    PlatformTransactionManager transactions;

    final LocalDate today = LocalDate.now(ZoneId.of("Asia/Colombo"));

    @BeforeEach
    void clean() {
        jdbc.execute(
                "TRUNCATE referral_history, referral, referral_cv, vacancy_audit, vacancy, department_projection, outbox_event, processed_event");
        departments.upsert(10, "Engineering", Instant.now().minusSeconds(60));
    }

    private Map<String, Object> input() {
        var body = new LinkedHashMap<String, Object>();
        body.put("title", "Backend engineer");
        body.put("description", "<script>alert(1)</script>\nBuild services");
        body.put("departmentId", 10);
        body.put("location", "Colombo");
        body.put("employmentType", "FULL_TIME");
        body.put("openings", 2);
        body.put("closingDate", today.toString());
        return body;
    }

    private ResultActions call(MockHttpServletRequestBuilder request, String role, Object body) throws Exception {
        request.header("X-User-Id", "7").header("X-User-Roles", role);
        if (body != null) request.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body));
        return mvc.perform(request);
    }

    private JsonNode read(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsString());
    }

    private String create(Map<String, Object> body) throws Exception {
        return read(call(post(PATH), "HR_MANAGER", body).andExpect(status().isCreated()))
                .get("id")
                .asString();
    }

    private ResultActions move(String id, String action, long version) throws Exception {
        return call(post(PATH + "/" + id + "/" + action), "HR_MANAGER", Map.of("version", version));
    }

    private List<String> outbox() {
        return jdbc.queryForList("SELECT type FROM outbox_event ORDER BY created_at", String.class);
    }

    private void accept(String id) {
        new TransactionTemplate(transactions)
                .executeWithoutResult(s -> vacancies.requireAcceptingReferrals(UUID.fromString(id)));
    }

    @Test
    void draftsArePrivateUntilOpenedAndClosedVacanciesAreKept() throws Exception {
        String id = create(input());
        call(get(PATH), "EMPLOYEE", null).andExpect(jsonPath("$.items.length()").value(0));
        call(get(PATH + "?status=DRAFT"), "EMPLOYEE", null)
                .andExpect(jsonPath("$.items.length()").value(0));
        call(get(PATH + "/" + id), "EMPLOYEE", null).andExpect(status().isNotFound());
        call(get(PATH + "/" + id), "SYSTEM_ADMIN", null).andExpect(status().isOk());
        assertThatThrownBy(() -> accept(id)).hasMessageContaining("not accepting");
        assertThat(outbox()).isEmpty();

        move(id, "open", 0)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value(1));
        call(get(PATH + "?q=backend&departmentId=10&employmentType=FULL_TIME"), "EMPLOYEE", null)
                .andExpect(jsonPath("$.items[0].id").value(id))
                .andExpect(jsonPath("$.items[0].departmentName").value("Engineering"))
                .andExpect(jsonPath("$.items[0].description").value("<script>alert(1)</script>\nBuild services"));
        call(get(PATH + "/" + id), "EMPLOYEE", null).andExpect(status().isOk());
        accept(id);

        var edit = input();
        edit.put("version", 1);
        edit.put("title", "Senior backend engineer");
        call(put(PATH + "/" + id), "HR_MANAGER", edit).andExpect(status().isOk());
        call(put(PATH + "/" + id), "HR_MANAGER", edit).andExpect(status().isConflict());

        move(id, "close", 2).andExpect(status().isOk());
        call(get(PATH), "EMPLOYEE", null).andExpect(jsonPath("$.items.length()").value(0));
        call(get(PATH + "/" + id), "EMPLOYEE", null).andExpect(status().isNotFound());
        call(get(PATH + "?status=CLOSED"), "HR_MANAGER", null)
                .andExpect(jsonPath("$.items[0].id").value(id));
        assertThatThrownBy(() -> accept(id)).hasMessageContaining("not accepting");
        move(id, "open", 3).andExpect(status().isConflict());
        edit.put("version", 3);
        call(put(PATH + "/" + id), "HR_MANAGER", edit).andExpect(status().isConflict());

        assertThat(outbox()).containsExactly("vacancy.opened", "vacancy.updated", "vacancy.closed");
        assertThat(jdbc.queryForList("SELECT action FROM vacancy_audit ORDER BY version", String.class))
                .containsExactly("CREATED", "OPENED", "UPDATED", "CLOSED");
    }

    @Test
    void expiredVacanciesAreHiddenAndRefuseReferrals() throws Exception {
        String id = create(input());
        move(id, "open", 0).andExpect(status().isOk());
        jdbc.update("UPDATE vacancy SET closing_date=?", today.minusDays(1));
        call(get(PATH), "EMPLOYEE", null).andExpect(jsonPath("$.items.length()").value(0));
        call(get(PATH + "/" + id), "EMPLOYEE", null).andExpect(status().isNotFound());
        call(get(PATH), "HR_MANAGER", null)
                .andExpect(jsonPath("$.items[0].expired").value(true));
        call(get(PATH + "?published=true"), "HR_MANAGER", null)
                .andExpect(jsonPath("$.items.length()").value(0));
        assertThatThrownBy(() -> accept(id)).hasMessageContaining("not accepting");
    }

    @Test
    void employeesCannotWrite() throws Exception {
        String id = create(input());
        for (String role : new String[] {"EMPLOYEE", "DEPARTMENT_HEAD"}) {
            call(post(PATH), role, input()).andExpect(status().isForbidden());
            call(post(PATH), role, Map.of()).andExpect(status().isForbidden());
            call(put(PATH + "/" + id), role, input()).andExpect(status().isForbidden());
            call(post(PATH + "/" + id + "/open"), role, Map.of("version", 0)).andExpect(status().isForbidden());
            call(post(PATH + "/" + id + "/close"), role, Map.of("version", 0)).andExpect(status().isForbidden());
        }
        call(put("/api/recruitment/admin/departments"), "HR_MANAGER", Map.of()).andExpect(status().isForbidden());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM vacancy_audit", Integer.class))
                .isEqualTo(1);
    }

    @Test
    void publicationRejectsInvalidOpeningsDatesAndDepartments() throws Exception {
        var invalid = new LinkedHashMap<String, List<Object>>();
        invalid.put("openings", Arrays.asList(null, 0, -1, 1001));
        invalid.put(
                "closingDate",
                Arrays.asList(
                        null, today.minusDays(1).toString(), today.plusYears(3).toString()));
        invalid.put("location", Arrays.asList(null, " "));
        invalid.put("employmentType", Arrays.asList((Object) null));
        invalid.put("departmentId", Arrays.asList((Object) null));
        for (var field : invalid.entrySet()) {
            for (Object value : field.getValue()) {
                var body = input();
                body.put(field.getKey(), value);
                move(create(body), "open", 0)
                        .andExpect(status().isBadRequest())
                        .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString(field.getKey())));
            }
        }
        var unknown = input();
        unknown.put("departmentId", 999);
        call(post(PATH), "HR_MANAGER", unknown).andExpect(status().isBadRequest());
        var blank = input();
        blank.put("title", " ");
        call(post(PATH), "HR_MANAGER", blank).andExpect(status().isBadRequest());
        var control = input();
        control.put("description", "a\u0000b");
        call(post(PATH), "HR_MANAGER", control).andExpect(status().isBadRequest());

        // An edit cannot turn a published vacancy invalid.
        String id = create(input());
        move(id, "open", 0).andExpect(status().isOk());
        var edit = input();
        edit.put("version", 1);
        edit.put("openings", 0);
        call(put(PATH + "/" + id), "HR_MANAGER", edit).andExpect(status().isBadRequest());
        assertThat(outbox()).containsExactly("vacancy.opened");
    }

    @Test
    void paginationAndParameterValidation() throws Exception {
        for (int i = 0; i < 3; i++) create(input());
        call(get(PATH + "?limit=2"), "HR_MANAGER", null)
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.hasNext").value(true))
                .andExpect(jsonPath("$.hasPrevious").value(false));
        call(get(PATH + "?limit=2&page=1"), "HR_MANAGER", null)
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.hasNext").value(false))
                .andExpect(jsonPath("$.hasPrevious").value(true));
        for (String query : new String[] {"limit=0", "limit=101", "page=-1", "status=NOPE"}) {
            call(get(PATH + "?" + query), "HR_MANAGER", null).andExpect(status().isBadRequest());
        }
    }

    private void event(String type, long id, String name, Instant at) {
        var payload = json.createObjectNode().put("departmentId", id);
        if (name != null) payload.put("departmentName", name);
        events.apply(new EventEnvelope<>(UUID.randomUUID(), type, at, null, payload));
    }

    private List<String> names() {
        return departments.active().stream().map(Models.Department::name).toList();
    }

    @Test
    void departmentProjectionIgnoresStaleDataAndBackfillRepairsMissedChanges() throws Exception {
        Instant now = Instant.now();
        event("department.renamed", 10, "Platform", now);
        event("department.renamed", 10, "Old name", now.minusSeconds(30));
        assertThat(names()).containsExactly("Platform");
        event("department.deleted", 10, null, now.plusSeconds(1));
        event("department.renamed", 10, "Zombie", now);
        assertThat(names()).isEmpty();

        event("department.created", 11, "Finance", now.minusSeconds(20));
        var snapshot = Map.of(
                "asOf",
                now.minusSeconds(5).toString(),
                "departments",
                List.of(Map.of("departmentId", 10, "name", "Stale"), Map.of("departmentId", 12, "name", "People")));
        call(put("/api/recruitment/admin/departments"), "SYSTEM_ADMIN", snapshot)
                .andExpect(status().isNoContent());
        // 10 stays deleted (newer than the snapshot); 11 is absent from it, so it is removed.
        assertThat(names()).containsExactly("People");
        call(get("/api/recruitment/departments"), "EMPLOYEE", null)
                .andExpect(jsonPath("$[0].departmentId").value(12));
    }

    @Autowired
    com.ems.recruitment_service.dashboard.DashboardFeed dashboardFeed;

    @Test
    void dashboardReplaySendsPublishedVacanciesInTheLiveEventShape() throws Exception {
        String draft = create(input());
        String open = create(input());
        move(open, "open", 0).andExpect(status().isOk());
        UUID rebuild = UUID.randomUUID();
        dashboardFeed.handle(new com.ems.common.event.EventEnvelope<>(
                UUID.randomUUID(),
                "dashboard.rebuild.requested",
                Instant.now(),
                null,
                json.valueToTree(Map.of("rebuildId", rebuild, "sources", List.of("recruitment"), "resume", Map.of()))));
        var page = json.readTree(jdbc.queryForObject(
                "SELECT payload::text FROM outbox_event WHERE type='dashboard.snapshot'", String.class));
        assertThat(page.path("rebuildId").asText()).isEqualTo(rebuild.toString());
        assertThat(page.path("done").asBoolean()).isTrue();
        assertThat(page.path("items").size()).isEqualTo(1);
        var item = page.path("items").get(0);
        assertThat(item.path("kind").asText()).isEqualTo("vacancy");
        var opened = json.readTree(jdbc.queryForObject(
                "SELECT payload::text FROM outbox_event WHERE type='vacancy.opened'", String.class));
        // Same fields and values as the live event, so one projection mapping serves both.
        assertThat(item.path("data")).isEqualTo(opened);
        assertThat(page.toString()).doesNotContain(draft);
    }
}
