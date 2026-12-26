package com.ems.notification_service.inbox;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.ems.common.event.EventEnvelope;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.test.context.*;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(
        properties = {
            "ems.messaging.enabled=false",
            "management.health.mail.enabled=false",
            // No broker in this test; health is probed only for the permitAll rule.
            "management.health.rabbit.enabled=false",
            "ems.leave-notification.poll-ms=3600000",
            "ems.timesheet-notification.poll-ms=3600000",
            "ems.claim-notification.poll-ms=3600000",
            "ems.recruitment-notification.poll-ms=3600000",
            "ems.event-notification.poll-ms=3600000"
        })
@ActiveProfiles("test")
@AutoConfigureMockMvc
@Testcontainers
class InboxIntegrationTest {
    @Container
    static final PostgreSQLContainer DB = new PostgreSQLContainer("postgres:17");

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry p) {
        p.add("spring.datasource.url", DB::getJdbcUrl);
        p.add("spring.datasource.username", DB::getUsername);
        p.add("spring.datasource.password", DB::getPassword);
    }

    static final long ANN = 801, BEN = 802, MGR = 803, HR = 804;

    @Autowired
    InboxConsumer consumer;

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    JsonMapper json;

    @MockitoBean
    JavaMailSender sender;

    @BeforeEach
    void clean() {
        jdbc.execute("TRUNCATE user_notification, processed_event");
    }

    private EventEnvelope<JsonNode> event(String type, Object payload) {
        return EventEnvelope.of(type, (JsonNode) json.valueToTree(payload));
    }

    private ResultActions call(MockHttpServletRequestBuilder request, long user) throws Exception {
        return mvc.perform(request.header("X-User-Id", String.valueOf(user)).header("X-User-Roles", "EMPLOYEE"));
    }

    private JsonNode read(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsString());
    }

    private long unread(long user) throws Exception {
        return read(call(get("/api/notifications/unread-count"), user).andExpect(status().isOk()))
                .path("unread")
                .asLong();
    }

    static Map<String, Object> approved(UUID request) {
        var r = new LinkedHashMap<String, Object>();
        r.put("id", request);
        r.put("employeeId", ANN);
        r.put("approverId", MGR);
        r.put("startDate", "2027-01-04");
        r.put("endDate", "2027-01-05");
        r.put("reason", "Private reason that must not be copied");
        r.put("status", "APPROVED");
        r.put("version", 3);
        return Map.of(
                "workflowId",
                UUID.randomUUID(),
                "requestId",
                request,
                "employeeId",
                ANN,
                "startDate",
                "2027-01-04",
                "endDate",
                "2027-01-05",
                "request",
                r);
    }

    @Test
    void leaveApprovalIsOneRecordOnReplayWithAccurateUnreadCountAndOwnerOnlyAccess() throws Exception {
        UUID request = UUID.randomUUID();
        var original = event("leave.approved", approved(request));
        consumer.accept(original);
        consumer.accept(original); // redelivery: same event id
        consumer.accept(event("leave.approved", approved(request))); // republished: new event id, same fact

        assertThat(unread(ANN)).isEqualTo(1);
        assertThat(unread(BEN)).isZero();
        var page = read(call(get("/api/notifications/me"), ANN).andExpect(status().isOk()));
        assertThat(page.path("total").asLong()).isEqualTo(1);
        var item = page.path("items").get(0);
        assertThat(item.path("kind").asString()).isEqualTo("LEAVE_APPROVED");
        assertThat(item.path("title").asString()).isEqualTo("Leave approved");
        assertThat(item.path("body").asString()).isEqualTo("Your leave from 2027-01-04 to 2027-01-05 is approved.");
        assertThat(item.path("targetPath").asString()).isEqualTo("/leave-management");
        assertThat(item.path("readAt").isNull()).isTrue();
        assertThat(page.toString()).doesNotContain("Private reason", "workflowId", "payload");
        String id = item.path("id").asString();

        // Another user can neither see nor change it, and learns nothing about its existence.
        assertThat(read(call(get("/api/notifications/me"), BEN)).path("total").asLong())
                .isZero();
        call(patch("/api/notifications/" + id + "/read"), BEN).andExpect(status().isNotFound());
        call(post("/api/notifications/read-all"), BEN)
                .andExpect(jsonPath("$.updated").value(0));
        assertThat(unread(ANN)).isEqualTo(1);

        // Mark read persists; repeating it keeps the first time.
        var first = read(call(patch("/api/notifications/" + id + "/read"), ANN).andExpect(status().isOk()));
        assertThat(first.path("readAt").isNull()).isFalse();
        var again = read(call(patch("/api/notifications/" + id + "/read"), ANN).andExpect(status().isOk()));
        assertThat(again.path("readAt").asString())
                .isEqualTo(first.path("readAt").asString());
        assertThat(unread(ANN)).isZero();
        assertThat(jdbc.queryForObject(
                        "SELECT read_at IS NOT NULL FROM user_notification WHERE id=?::uuid", Boolean.class, id))
                .isTrue();
        assertThat(read(call(get("/api/notifications/me?unreadOnly=true"), ANN))
                        .path("total")
                        .asLong())
                .isZero();

        call(patch("/api/notifications/" + UUID.randomUUID() + "/read"), ANN).andExpect(status().isNotFound());
        call(patch("/api/notifications/not-a-uuid/read"), ANN).andExpect(status().isBadRequest());
    }

    @Test
    void reviewersAndOwnersGetTheRightNoticesAndPagesAndReadAllWork() throws Exception {
        UUID leave = UUID.randomUUID();
        var request = new LinkedHashMap<String, Object>(Map.of(
                "id",
                leave,
                "employeeId",
                ANN,
                "approverId",
                MGR,
                "startDate",
                "2027-02-01",
                "endDate",
                "2027-02-01",
                "status",
                "PENDING",
                "version",
                0));
        consumer.accept(event(
                "leave.request.changed",
                Map.of("request", request, "action", "SUBMITTED", "actorId", ANN, "reason", "x")));
        UUID sheet = UUID.randomUUID();
        consumer.accept(event(
                "timesheet.submitted",
                Map.of(
                        "id",
                        sheet,
                        "employeeId",
                        ANN,
                        "weekStart",
                        "2026-12-21",
                        "status",
                        "SUBMITTED",
                        "version",
                        1,
                        "reviewerIds",
                        List.of(MGR, HR, ANN))));
        UUID claim = UUID.randomUUID();
        consumer.accept(event(
                "claim.submitted",
                Map.of(
                        "id",
                        claim,
                        "employeeId",
                        ANN,
                        "currency",
                        "LKR",
                        "total",
                        "1500.5",
                        "status",
                        "SUBMITTED",
                        "version",
                        1,
                        "reviewerIds",
                        List.of(MGR))));
        consumer.accept(event(
                "claim.rejected",
                Map.of(
                        "id",
                        claim,
                        "employeeId",
                        ANN,
                        "currency",
                        "LKR",
                        "total",
                        "1500.50",
                        "status",
                        "REJECTED",
                        "version",
                        2,
                        "reviewerIds",
                        List.of())));
        consumer.accept(event(
                "timesheet.decided",
                Map.of(
                        "decisionId",
                        UUID.randomUUID(),
                        "sheetId",
                        sheet,
                        "employeeId",
                        ANN,
                        "weekStart",
                        "2026-12-21",
                        "outcome",
                        "APPROVED",
                        "version",
                        2)));
        consumer.accept(event(
                "referral.status-changed",
                Map.of(
                        "referralId",
                        UUID.randomUUID(),
                        "referrerUserId",
                        BEN,
                        "status",
                        "ACCEPTED",
                        "vacancyTitle",
                        "Backend engineer")));
        consumer.accept(event(
                "event.cancellation-notice",
                Map.of(
                        "eventId",
                        UUID.randomUUID(),
                        "recipientUserId",
                        BEN,
                        "status",
                        "CANCELLED",
                        "title",
                        "Town hall")));
        // Not handled: a withdrawal, a cancellation by the employee, and an unrelated event.
        consumer.accept(
                event("leave.balance.restored", Map.of("requestId", leave, "employeeId", ANN, "outcome", "CANCELLED")));
        consumer.accept(event("vacancy.opened", Map.of("vacancyId", UUID.randomUUID())));
        consumer.accept(event("unknown.event", Map.of()));

        assertThat(unread(MGR)).isEqualTo(3); // leave, timesheet and claim to review
        assertThat(unread(HR)).isEqualTo(1); // timesheet only
        assertThat(unread(ANN)).isEqualTo(2); // claim rejected and timesheet approved; never her own review items
        assertThat(unread(BEN)).isEqualTo(2);
        var paths = jdbc.queryForList(
                "SELECT target_path FROM user_notification WHERE recipient_user_id=? ORDER BY target_path",
                String.class,
                MGR);
        assertThat(paths).containsExactly("/claims/review", "/leave-management", "/timesheets/review");
        assertThat(jdbc.queryForObject("SELECT body FROM user_notification WHERE kind='CLAIM_REVIEW'", String.class))
                .isEqualTo("An expense claim for LKR 1500.50 is waiting for your review.");

        var first = read(call(get("/api/notifications/me?limit=2&page=0"), MGR));
        assertThat(first.path("items").size()).isEqualTo(2);
        assertThat(first.path("hasNext").asBoolean()).isTrue();
        var second = read(call(get("/api/notifications/me?limit=2&page=1"), MGR));
        assertThat(second.path("items").size()).isEqualTo(1);
        assertThat(second.path("hasNext").asBoolean()).isFalse();
        call(get("/api/notifications/me?limit=500"), MGR).andExpect(status().isBadRequest());

        // read-all only up to what the caller had loaded.
        call(post("/api/notifications/read-all?before=" + Instant.now().minusSeconds(3600)), MGR)
                .andExpect(jsonPath("$.updated").value(0));
        call(post("/api/notifications/read-all"), MGR)
                .andExpect(jsonPath("$.updated").value(3));
        assertThat(unread(MGR)).isZero();
        assertThat(unread(HR)).isEqualTo(1);
    }

    @Test
    void malformedKnownEventsFailWholeAndUnsafeValuesNeverLand() {
        UUID claim = UUID.randomUUID();
        assertThatThrownBy(() -> consumer.accept(event(
                        "claim.approved",
                        Map.of(
                                "id",
                                claim,
                                "employeeId",
                                0,
                                "currency",
                                "LKR",
                                "total",
                                "1",
                                "status",
                                "APPROVED",
                                "version",
                                1))))
                .hasMessageContaining("employeeId");
        assertThatThrownBy(() -> consumer.accept(event(
                        "timesheet.submitted",
                        Map.of(
                                "id",
                                UUID.randomUUID(),
                                "employeeId",
                                ANN,
                                "weekStart",
                                "2026-12-21",
                                "status",
                                "SUBMITTED",
                                "version",
                                1,
                                "reviewerIds",
                                List.of(MGR, "javascript:alert(1)")))))
                .hasMessageContaining("reviewer");
        assertThatThrownBy(() -> new InboxConsumer.Notice(ANN, "k", "KIND", "t", "b", "https://evil.example/x"))
                .hasMessageContaining("Unsafe");
        assertThatThrownBy(() -> new InboxConsumer.Notice(ANN, "k", "KIND", "t", "b", "//evil.example"))
                .hasMessageContaining("Unsafe");
        assertThatThrownBy(
                        () -> jdbc.update(
                                "INSERT INTO user_notification(id,recipient_user_id,event_id,dedupe_key,kind,title,body,target_path,occurred_at)"
                                        + " VALUES (gen_random_uuid(),1,gen_random_uuid(),'k','K','t','b','//evil.example',now())"))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM user_notification", Integer.class))
                .isZero();
    }

    @Test
    void onlyTheInboxApiAndHealthAreServed() throws Exception {
        mvc.perform(get("/api/notifications/me")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/notifications/unread-count")).andExpect(status().isUnauthorized());
        call(get("/api/audit"), ANN).andExpect(status().isForbidden());
        call(get("/internal/audit-log"), ANN).andExpect(status().isForbidden());
        call(get("/actuator/env"), ANN).andExpect(status().isForbidden());
        // Health and metrics are on the private management port only (item 48).
        mvc.perform(get("/actuator/health")).andExpect(status().isNotFound());
    }
}
