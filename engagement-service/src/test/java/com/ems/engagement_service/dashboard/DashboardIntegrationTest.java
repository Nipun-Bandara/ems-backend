package com.ems.engagement_service.dashboard;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.ems.common.event.EventEnvelope;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.*;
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
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Projection, rebuild and freshness rules. Producer events are applied through the same
 * consumer entry point the RabbitMQ listener uses; DashboardMessagingIntegrationTest covers the
 * broker path.
 */
@SpringBootTest(properties = {"ems.messaging.enabled=false", "spring.config.import=", "ems.dashboard.stale-after=3m"})
@ActiveProfiles("test")
@AutoConfigureMockMvc
@Testcontainers
class DashboardIntegrationTest {
    @Container
    static final PostgreSQLContainer DB = new PostgreSQLContainer("postgres:17").withDatabaseName("dashboard_test");

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry p) {
        p.add("spring.datasource.url", DB::getJdbcUrl);
        p.add("spring.datasource.username", DB::getUsername);
        p.add("spring.datasource.password", DB::getPassword);
    }

    static final long ADMIN = 1, HR = 7, ANN = 301, BEN = 302, MGR = 303;
    static final ZoneId ZONE = ZoneId.of("Asia/Colombo");

    @Autowired
    MockMvc mvc;

    @Autowired
    JsonMapper json;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    DashboardProjector projector;

    @BeforeEach
    void clean() {
        jdbc.execute(
                "TRUNCATE dashboard_item, dashboard_rebuild_source, dashboard_rebuild, outbox_event, processed_event,"
                        + " todo, goal, event_rsvp, event_history, company_event CASCADE");
        jdbc.update("UPDATE dashboard_source SET last_heard_at=NULL,last_event_at=NULL,initialized_at=NULL,"
                + "last_completed_rebuild=NULL");
    }

    // ---- helpers ---------------------------------------------------------------------------

    private ResultActions call(MockHttpServletRequestBuilder request, long user, String role, Object body)
            throws Exception {
        request.header("X-User-Id", String.valueOf(user)).header("X-User-Roles", role);
        if (body != null) request.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body));
        return mvc.perform(request);
    }

    private JsonNode dashboard(long user) throws Exception {
        return json.readTree(call(get("/api/engagement/dashboard/me"), user, "EMPLOYEE", null)
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString());
    }

    private EventEnvelope<JsonNode> envelope(String type, Object payload) {
        return new EventEnvelope<>(UUID.randomUUID(), type, Instant.now(), null, json.valueToTree(payload));
    }

    private void deliver(String type, Object payload) {
        projector.apply(envelope(type, payload));
    }

    private void beat(String source, Instant at) {
        projector.heartbeat(new EventEnvelope<>(
                UUID.randomUUID(), "dashboard.heartbeat", at, null, json.valueToTree(Map.of("source", source))));
    }

    private static LocalDate today() {
        return LocalDate.now(ZONE);
    }

    static Map<String, Object> request(UUID id, long employee, long approver, String status, long version, int inDays) {
        var r = new LinkedHashMap<String, Object>();
        r.put("id", id);
        r.put("employeeId", employee);
        r.put("typeId", UUID.nameUUIDFromBytes("annual".getBytes()));
        r.put("approverId", approver);
        r.put("startDate", today().plusDays(inDays).toString());
        r.put("endDate", today().plusDays(inDays + 1).toString());
        r.put("dayFraction", "FULL");
        r.put("calculatedDays", "2.00");
        r.put("reason", "Private reason that the dashboard must not keep");
        r.put("status", status);
        r.put("version", version);
        return r;
    }

    static Map<String, Object> balance(UUID id, long employee, String type, String available, long version) {
        var b = new LinkedHashMap<String, Object>();
        b.put("id", id);
        b.put("employeeId", employee);
        b.put("typeId", UUID.nameUUIDFromBytes(type.getBytes()));
        b.put("typeName", type);
        b.put("year", today().getYear());
        b.put("entitlement", "14.00");
        b.put("adjustments", "0.00");
        b.put("taken", "0.00");
        b.put("reserved", "0.00");
        b.put("available", available);
        return Map.of("balance", b, "version", version);
    }

    static Map<String, Object> sheet(UUID id, long employee, String status, long version, List<Long> reviewers) {
        var s = new LinkedHashMap<String, Object>();
        s.put("id", id);
        s.put("employeeId", employee);
        s.put("weekStart", "2026-12-21");
        s.put("status", status);
        s.put("version", version);
        s.put("reviewerIds", reviewers);
        return s;
    }

    static Map<String, Object> claim(
            UUID id, long employee, String status, String total, long version, List<Long> reviewers) {
        var c = new LinkedHashMap<String, Object>();
        c.put("id", id);
        c.put("employeeId", employee);
        c.put("currency", "LKR");
        c.put("total", total);
        c.put("status", status);
        c.put("version", version);
        c.put("reviewerIds", reviewers);
        return c;
    }

    static Map<String, Object> vacancy(UUID id, String status, long version, LocalDate closing) {
        var v = new LinkedHashMap<String, Object>();
        v.put("vacancyId", id);
        v.put("version", version);
        v.put("status", status);
        v.put("title", "Engineer");
        v.put("closingDate", closing.toString());
        return v;
    }

    private UUID startRebuild(List<String> sources) throws Exception {
        var body = new LinkedHashMap<String, Object>();
        body.put("sources", sources);
        var response = json.readTree(call(post("/api/engagement/admin/dashboard/rebuilds"), ADMIN, "SYSTEM_ADMIN", body)
                .andExpect(status().isAccepted())
                .andReturn()
                .getResponse()
                .getContentAsString());
        return UUID.fromString(response.get("id").asString());
    }

    private void page(
            UUID rebuild,
            String source,
            List<Map<String, Object>> items,
            String cursor,
            long sent,
            long total,
            boolean done) {
        var p = new LinkedHashMap<String, Object>();
        p.put("rebuildId", rebuild);
        p.put("source", source);
        p.put("items", items);
        p.put("cursor", cursor);
        p.put("sent", sent);
        p.put("total", total);
        p.put("done", done);
        deliver("dashboard.snapshot", p);
    }

    private static Map<String, Object> item(String kind, Object data) {
        return Map.of("kind", kind, "data", data);
    }

    private void initializeAll() throws Exception {
        UUID rebuild = startRebuild(List.of());
        for (String source : List.of("leave", "timesheet", "claim", "recruitment"))
            page(rebuild, source, List.of(), null, 0, 0, true);
        for (String source : List.of("leave", "timesheet", "claim", "recruitment")) beat(source, Instant.now());
    }

    // ---- tests ---------------------------------------------------------------------------

    @Test
    void uninitializedSourcesReportNoNumbersButLocalCardsWork() throws Exception {
        // A live event alone must not make a source look complete.
        deliver("leave.request.changed", Map.of("request", request(UUID.randomUUID(), ANN, MGR, "PENDING", 0, 5)));
        jdbc.update(
                "INSERT INTO goal(id,owner_user_id,title,progress,status,created_at,updated_at) VALUES (?,?,?,0,'ACTIVE',now(),now())",
                UUID.randomUUID(),
                ANN,
                "Ship it");
        var d = dashboard(ANN);
        for (JsonNode source : d.get("sources")) {
            assertThat(source.get("status").asString()).isEqualTo("UNINITIALIZED");
            assertThat(source.get("initializedAt").isNull()).isTrue();
        }
        assertThat(d.get("leave").isNull()).isTrue();
        assertThat(d.get("timesheets").isNull()).isTrue();
        assertThat(d.get("claims").isNull()).isTrue();
        assertThat(d.get("vacancies").isNull()).isTrue();
        assertThat(d.get("reviews").get("leave").isNull()).isTrue();
        assertThat(d.get("goals").get("activeGoals").asInt()).isEqualTo(1);
        assertThat(d.get("events").get("upcoming").asInt()).isZero();
        assertThat(d.get("timezone").asString()).isEqualTo("Asia/Colombo");
        mvc.perform(get("/api/engagement/dashboard/me")).andExpect(status().isUnauthorized());
    }

    @Test
    void rebuildIsAuthorizedResumableAndReproducesSourceTotals() throws Exception {
        call(post("/api/engagement/admin/dashboard/rebuilds"), HR, "HR_MANAGER", Map.of())
                .andExpect(status().isForbidden());
        call(post("/api/engagement/admin/dashboard/rebuilds"), ANN, "EMPLOYEE", Map.of())
                .andExpect(status().isForbidden());
        call(get("/api/engagement/admin/dashboard/rebuilds"), HR, "HR_MANAGER", null)
                .andExpect(status().isForbidden());
        call(
                        post("/api/engagement/admin/dashboard/rebuilds"),
                        ADMIN,
                        "SYSTEM_ADMIN",
                        Map.of("sources", List.of("payroll")))
                .andExpect(status().isBadRequest());

        // A row projected before the rebuild that the producer no longer has must disappear.
        UUID gone = UUID.randomUUID();
        deliver("timesheet.submitted", sheet(gone, ANN, "SUBMITTED", 1, List.of(MGR)));

        UUID rebuild = startRebuild(List.of());
        call(post("/api/engagement/admin/dashboard/rebuilds"), ADMIN, "SYSTEM_ADMIN", Map.of())
                .andExpect(status().isConflict());
        var requested = jdbc.queryForList("SELECT type, payload::text FROM outbox_event");
        assertThat(requested).hasSize(1);
        assertThat(requested.getFirst().get("type")).isEqualTo("dashboard.rebuild.requested");
        assertThat((String) requested.getFirst().get("payload"))
                .contains(rebuild.toString(), "leave", "timesheet", "claim", "recruitment");

        // Seeded history: what the producers hold.
        UUID annual = UUID.randomUUID(), sick = UUID.randomUUID(), bensAnnual = UUID.randomUUID();
        UUID approved = UUID.randomUUID(), pending = UUID.randomUUID(), bensPending = UUID.randomUUID();
        page(
                rebuild,
                "leave",
                List.of(
                        item("leave.balance", balance(annual, ANN, "Annual", "10.00", 3)),
                        item("leave.balance", balance(sick, ANN, "Sick", "7.00", 0)),
                        item("leave.balance", balance(bensAnnual, BEN, "Annual", "14.00", 0))),
                "R:",
                3,
                6,
                false);
        // Progress is recorded per page and the source is still not usable.
        var progress = json.readTree(
                call(get("/api/engagement/admin/dashboard/rebuilds/" + rebuild), ADMIN, "SYSTEM_ADMIN", null)
                        .andExpect(status().isOk())
                        .andReturn()
                        .getResponse()
                        .getContentAsString());
        var leaveProgress = progress.get("sources").get(1);
        assertThat(leaveProgress.get("source").asString()).isEqualTo("leave");
        assertThat(leaveProgress.get("state").asString()).isEqualTo("RUNNING");
        assertThat(leaveProgress.get("received").asLong()).isEqualTo(3);
        assertThat(leaveProgress.get("total").asLong()).isEqualTo(6);
        assertThat(dashboard(ANN).get("leave").isNull()).isTrue();
        assertThat(dashboard(ANN).get("sources").get(1).get("status").asString())
                .isEqualTo("REBUILDING");

        // Resume re-asks unfinished sources from their recorded cursor.
        call(post("/api/engagement/admin/dashboard/rebuilds/" + rebuild + "/resume"), ADMIN, "SYSTEM_ADMIN", null)
                .andExpect(status().isAccepted());
        String resume = jdbc.queryForObject(
                "SELECT payload::text FROM outbox_event WHERE type='dashboard.rebuild.requested' ORDER BY created_at DESC LIMIT 1",
                String.class);
        assertThat(json.readTree(resume)
                        .get("resume")
                        .get("leave")
                        .get("cursor")
                        .asString())
                .isEqualTo("R:");
        assertThat(json.readTree(resume).get("resume").get("leave").get("sent").asLong())
                .isEqualTo(3);

        // The same page delivered again (a resumed chain) changes nothing.
        page(
                rebuild,
                "leave",
                List.of(item("leave.balance", balance(annual, ANN, "Annual", "10.00", 3))),
                "R:",
                3,
                6,
                false);
        page(
                rebuild,
                "leave",
                List.of(
                        item("leave.request", request(approved, ANN, MGR, "APPROVED", 4, 3)),
                        item("leave.request", request(pending, ANN, MGR, "PENDING", 0, 20)),
                        item("leave.request", request(bensPending, BEN, ANN, "PENDING", 1, 9))),
                null,
                6,
                6,
                true);
        page(
                rebuild,
                "timesheet",
                List.of(
                        item("timesheet", sheet(UUID.randomUUID(), ANN, "SUBMITTED", 1, List.of(MGR))),
                        item("timesheet", sheet(UUID.randomUUID(), ANN, "REJECTED", 2, List.of())),
                        item("timesheet", sheet(UUID.randomUUID(), BEN, "SUBMITTED", 1, List.of(ANN, HR)))),
                null,
                3,
                3,
                true);
        page(
                rebuild,
                "claim",
                List.of(
                        item("claim", claim(UUID.randomUUID(), ANN, "SUBMITTED", "1500.00", 1, List.of(MGR))),
                        item("claim", claim(UUID.randomUUID(), ANN, "SUBMITTED", "250.50", 1, List.of(MGR))),
                        item("claim", claim(UUID.randomUUID(), ANN, "APPROVED", "99.00", 2, List.of()))),
                null,
                3,
                3,
                true);
        page(
                rebuild,
                "recruitment",
                List.of(
                        item("vacancy", vacancy(UUID.randomUUID(), "OPEN", 1, today().plusDays(10))),
                        item("vacancy", vacancy(UUID.randomUUID(), "OPEN", 1, today().minusDays(1))),
                        item("vacancy", vacancy(UUID.randomUUID(), "CLOSED", 2, today().plusDays(10)))),
                null,
                3,
                3,
                true);
        for (String source : List.of("leave", "timesheet", "claim", "recruitment")) beat(source, Instant.now());

        var done = json.readTree(
                call(get("/api/engagement/admin/dashboard/rebuilds/" + rebuild), ADMIN, "SYSTEM_ADMIN", null)
                        .andReturn()
                        .getResponse()
                        .getContentAsString());
        assertThat(done.get("completedAt").isNull()).isFalse();
        for (JsonNode source : done.get("sources"))
            assertThat(source.get("state").asString()).isEqualTo("COMPLETED");
        assertThat(done.get("sources").get(3).get("removed").asLong()).isEqualTo(1); // the stale timesheet
        assertThat(jdbc.queryForObject(
                        "SELECT count(*) FROM dashboard_item WHERE item_id=?", Integer.class, gone.toString()))
                .isZero();

        var d = dashboard(ANN);
        for (JsonNode source : d.get("sources"))
            assertThat(source.get("status").asString()).isEqualTo("FRESH");
        var leave = d.get("leave");
        assertThat(leave.get("balances")).hasSize(2);
        assertThat(leave.get("balances").get(0).get("typeName").asString()).isEqualTo("Annual");
        assertThat(leave.get("balances").get(0).get("available").asString()).isEqualTo("10.00");
        assertThat(leave.get("pending").asInt()).isEqualTo(1);
        assertThat(leave.get("upcomingApproved").asInt()).isEqualTo(1);
        assertThat(leave.get("nextApproved").get("startDate").asString())
                .isEqualTo(today().plusDays(3).toString());
        assertThat(d.get("timesheets").get("submitted").asInt()).isEqualTo(1);
        assertThat(d.get("timesheets").get("returned").asInt()).isEqualTo(1);
        assertThat(d.get("claims").get("submitted").asInt()).isEqualTo(2);
        assertThat(d.get("claims").get("submittedTotals").get(0).get("total").asString())
                .isEqualTo("1750.50");
        assertThat(d.get("vacancies").get("open").asInt()).isEqualTo(1);
        // Ann reviews Ben's leave request and timesheet; nobody's claims.
        assertThat(d.get("reviews").get("leave").asInt()).isEqualTo(1);
        assertThat(d.get("reviews").get("timesheets").asInt()).isEqualTo(1);
        assertThat(d.get("reviews").get("claims").asInt()).isZero();
        // Ann's manager sees Ann's pending items; Ben sees only his own.
        var manager = dashboard(MGR);
        assertThat(manager.get("reviews").get("leave").asInt()).isEqualTo(1);
        assertThat(manager.get("reviews").get("timesheets").asInt()).isEqualTo(1);
        assertThat(manager.get("reviews").get("claims").asInt()).isEqualTo(2);
        assertThat(manager.get("leave").get("balances")).isEmpty();
        var ben = dashboard(BEN);
        assertThat(ben.get("leave").get("balances").get(0).get("available").asString())
                .isEqualTo("14.00");
        assertThat(ben.get("leave").get("pending").asInt()).isEqualTo(1);
        assertThat(ben.get("claims").get("submitted").asInt()).isZero();
        assertThat(ben.get("reviews").get("leave").asInt()).isZero();
        // Private request text never reaches the projection.
        assertThat(jdbc.queryForObject(
                        "SELECT count(*) FROM dashboard_item WHERE data::text LIKE '%Private reason%'", Integer.class))
                .isZero();

        // A second rebuild over unchanged producer data reproduces the same totals.
        UUID again = startRebuild(List.of("claim"));
        page(
                again,
                "claim",
                List.of(item("claim", claim(UUID.randomUUID(), ANN, "SUBMITTED", "1.00", 0, List.of()))),
                null,
                1,
                1,
                true);
        // Claims Ann had are gone at the producer now, so only the replayed one remains.
        assertThat(dashboard(ANN).get("claims").get("submitted").asInt()).isEqualTo(1);
    }

    @Test
    void finalizedApprovalChangesCountsAndDuplicateOrOlderEventsDoNot() throws Exception {
        initializeAll();
        UUID id = UUID.randomUUID();
        deliver("leave.request.changed", Map.of("request", request(id, ANN, MGR, "PENDING", 0, 4)));
        assertThat(dashboard(ANN).get("leave").get("pending").asInt()).isEqualTo(1);
        assertThat(dashboard(MGR).get("reviews").get("leave").asInt()).isEqualTo(1);

        // Approver approves: the workflow is still running, so it is not counted as approved.
        deliver("leave.request.changed", Map.of("request", request(id, ANN, MGR, "APPROVAL_IN_PROGRESS", 1, 4)));
        var provisional = dashboard(ANN).get("leave");
        assertThat(provisional.get("pending").asInt()).isZero();
        assertThat(provisional.get("finalizing").asInt()).isEqualTo(1);
        assertThat(provisional.get("upcomingApproved").asInt()).isZero();
        assertThat(dashboard(MGR).get("reviews").get("leave").asInt()).isZero();

        // Finalized: leave.approved carries the APPROVED snapshot.
        var approved = envelope(
                "leave.approved",
                Map.of("requestId", id, "employeeId", ANN, "request", request(id, ANN, MGR, "APPROVED", 2, 4)));
        projector.apply(approved);
        var finalized = dashboard(ANN).get("leave");
        assertThat(finalized.get("finalizing").asInt()).isZero();
        assertThat(finalized.get("upcomingApproved").asInt()).isEqualTo(1);

        // The same event again, and an older version under a new event id, change nothing.
        projector.apply(approved);
        deliver("leave.request.changed", Map.of("request", request(id, ANN, MGR, "PENDING", 0, 4)));
        deliver("leave.request.changed", Map.of("request", request(id, ANN, MGR, "APPROVAL_IN_PROGRESS", 1, 4)));
        var after = dashboard(ANN).get("leave");
        assertThat(after.get("pending").asInt()).isZero();
        assertThat(after.get("finalizing").asInt()).isZero();
        assertThat(after.get("upcomingApproved").asInt()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT version FROM dashboard_item WHERE item_id=?", Long.class, id.toString()))
                .isEqualTo(2);

        // Balances follow versions too.
        UUID balance = UUID.randomUUID();
        deliver("leave.balance.changed", balance(balance, ANN, "Annual", "12.00", 2));
        deliver("leave.balance.changed", balance(balance, ANN, "Annual", "14.00", 1));
        assertThat(dashboard(ANN)
                        .get("leave")
                        .get("balances")
                        .get(0)
                        .get("available")
                        .asString())
                .isEqualTo("12.00");

        // Legacy leave.approved without the snapshot is skipped, never guessed.
        deliver("leave.approved", Map.of("requestId", UUID.randomUUID(), "employeeId", ANN));
        assertThat(dashboard(ANN).get("leave").get("upcomingApproved").asInt()).isEqualTo(1);

        // Claims: submit, then the new withdrawn event clears it; timesheet decisions too.
        UUID claimId = UUID.randomUUID();
        deliver("claim.submitted", claim(claimId, ANN, "SUBMITTED", "10.00", 1, List.of(MGR)));
        assertThat(dashboard(MGR).get("reviews").get("claims").asInt()).isEqualTo(1);
        deliver("claim.withdrawn", claim(claimId, ANN, "WITHDRAWN", "10.00", 2, List.of()));
        assertThat(dashboard(MGR).get("reviews").get("claims").asInt()).isZero();
        assertThat(dashboard(ANN).get("claims").get("submitted").asInt()).isZero();
        UUID sheetId = UUID.randomUUID();
        deliver("timesheet.submitted", sheet(sheetId, ANN, "SUBMITTED", 1, List.of(MGR)));
        deliver(
                "timesheet.decided",
                Map.of(
                        "sheetId",
                        sheetId,
                        "employeeId",
                        ANN,
                        "weekStart",
                        "2026-12-21",
                        "outcome",
                        "APPROVED",
                        "version",
                        2));
        assertThat(dashboard(ANN).get("timesheets").get("submitted").asInt()).isZero();
        assertThat(dashboard(MGR).get("reviews").get("timesheets").asInt()).isZero();

        // Malformed payloads fail (and go to retry/parking) instead of being half-applied.
        assertThatThrownBy(() -> deliver(
                        "claim.submitted", Map.of("id", UUID.randomUUID(), "status", "SUBMITTED", "version", 1)))
                .hasMessageContaining("employeeId");
        assertThatThrownBy(() -> deliver(
                        "leave.balance.changed",
                        Map.of("balance", Map.of("id", "x", "employeeId", ANN), "version", "1")))
                .hasMessageContaining("version");
    }

    @Test
    void stoppedProducerIsReportedStaleWhileReadsKeepWorking() throws Exception {
        initializeAll();
        deliver("claim.submitted", claim(UUID.randomUUID(), ANN, "SUBMITTED", "40.00", 1, List.of(MGR)));
        // The claim service stops: its last heartbeat ages past the window; others keep beating.
        jdbc.update(
                "UPDATE dashboard_source SET last_heard_at=? WHERE source='claim'",
                java.sql.Timestamp.from(Instant.now().minus(10, ChronoUnit.MINUTES)));
        var d = dashboard(ANN);
        var statuses = new HashMap<String, String>();
        for (JsonNode s : d.get("sources"))
            statuses.put(s.get("source").asString(), s.get("status").asString());
        assertThat(statuses)
                .containsEntry("claim", "STALE")
                .containsEntry("leave", "FRESH")
                .containsEntry("timesheet", "FRESH")
                .containsEntry("recruitment", "FRESH");
        // Last known values are still served, flagged by the source status, not replaced by zero.
        assertThat(d.get("claims").get("submitted").asInt()).isEqualTo(1);
        assertThat(d.get("sources").get(0).get("lastHeardAt").isNull()).isFalse();
        // A heartbeat brings it back; an older heartbeat never moves the clock backwards.
        beat("claim", Instant.now());
        beat("claim", Instant.now().minus(1, ChronoUnit.HOURS));
        var again = dashboard(ANN);
        for (JsonNode s : again.get("sources"))
            assertThat(s.get("status").asString()).isEqualTo("FRESH");
        // Unknown heartbeat sources are ignored.
        beat("payroll", Instant.now());
    }

    @Test
    void localEventAndGoalCardsAreUserScoped() throws Exception {
        UUID event = UUID.randomUUID();
        Instant starts = Instant.now().plus(2, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
        jdbc.update(
                "INSERT INTO company_event(id,title,description,starts_at,ends_at,location,organizer,status,attending,version,"
                        + "created_by,created_at,updated_at) VALUES (?,?,'',?,?,'Hall','HR','PUBLISHED',1,0,?,now(),now())",
                event,
                "Town hall",
                java.sql.Timestamp.from(starts),
                java.sql.Timestamp.from(starts.plus(1, ChronoUnit.HOURS)),
                HR);
        jdbc.update(
                "INSERT INTO event_rsvp(event_id,user_id,status,created_at,updated_at) VALUES (?,?,'GOING',now(),now())",
                event,
                ANN);
        jdbc.update(
                "INSERT INTO todo(id,owner_user_id,title,due_date,created_at,updated_at) VALUES (?,?,?,?,now(),now())",
                UUID.randomUUID(),
                ANN,
                "Overdue",
                java.sql.Date.valueOf(today().minusDays(1)));
        jdbc.update(
                "INSERT INTO todo(id,owner_user_id,title,due_date,created_at,updated_at) VALUES (?,?,?,?,now(),now())",
                UUID.randomUUID(),
                ANN,
                "Today",
                java.sql.Date.valueOf(today()));
        var ann = dashboard(ANN);
        assertThat(ann.get("events").get("upcoming").asInt()).isEqualTo(1);
        assertThat(ann.get("events").get("going").asInt()).isEqualTo(1);
        assertThat(ann.get("events").get("next").get(0).get("going").asBoolean())
                .isTrue();
        assertThat(ann.get("goals").get("openTodos").asInt()).isEqualTo(2);
        assertThat(ann.get("goals").get("overdueTodos").asInt()).isEqualTo(1);
        assertThat(ann.get("goals").get("dueToday").asInt()).isEqualTo(1);
        var ben = dashboard(BEN);
        assertThat(ben.get("events").get("going").asInt()).isZero();
        assertThat(ben.get("events").get("next").get(0).get("going").asBoolean())
                .isFalse();
        assertThat(ben.get("goals").get("openTodos").asInt()).isZero();
    }
}
