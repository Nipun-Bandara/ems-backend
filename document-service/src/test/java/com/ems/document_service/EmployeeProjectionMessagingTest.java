package com.ems.document_service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.ems.common.event.EventEnvelope;
import com.ems.common.messaging.RabbitTopologyConfig;
import com.ems.document_service.employee.EmployeeProjection;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.rabbitmq.RabbitMQContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Real PostgreSQL and RabbitMQ: the source events reach document.q and maintain the employee
 * projection; duplicates are skipped, older events never overwrite newer facts, the stale
 * profile departmentId is ignored, and a malformed event parks without blocking later ones.
 * Storage is off here: this test needs no bucket.
 */
@SpringBootTest(properties = {"spring.config.import=", "ems.storage.enabled=false"})
@ActiveProfiles("test")
@Testcontainers
@org.springframework.test.annotation.DirtiesContext(
        classMode = org.springframework.test.annotation.DirtiesContext.ClassMode.AFTER_CLASS)
class EmployeeProjectionMessagingTest {
    @Container
    static final PostgreSQLContainer DB = new PostgreSQLContainer("postgres:17");

    @Container
    static final RabbitMQContainer RABBIT = new RabbitMQContainer("rabbitmq:4-management");

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry p) {
        p.add("spring.datasource.url", DB::getJdbcUrl);
        p.add("spring.datasource.username", DB::getUsername);
        p.add("spring.datasource.password", DB::getPassword);
        p.add("spring.rabbitmq.host", RABBIT::getHost);
        p.add("spring.rabbitmq.port", RABBIT::getAmqpPort);
        p.add("spring.rabbitmq.username", RABBIT::getAdminUsername);
        p.add("spring.rabbitmq.password", RABBIT::getAdminPassword);
    }

    @Autowired
    RabbitTemplate rabbit;

    @Autowired
    RabbitAdmin admin;

    @Autowired
    JsonMapper json;

    @Autowired
    EmployeeProjection projection;

    @Autowired
    JdbcTemplate jdbc;

    private EventEnvelope<JsonNode> envelope(String type, Instant occurredAt, Object payload) {
        return new EventEnvelope<>(UUID.randomUUID(), type, occurredAt, "doc-test", json.valueToTree(payload));
    }

    private void send(EventEnvelope<JsonNode> e) {
        rabbit.convertAndSend(RabbitTopologyConfig.EVENTS_EXCHANGE, e.type(), e);
    }

    private int processed(EventEnvelope<JsonNode> e) {
        return jdbc.queryForObject("SELECT count(*) FROM processed_event WHERE event_id=?", Integer.class, e.eventId());
    }

    private static Map<String, Object> profile(long user, String first, Long department) {
        var p = new LinkedHashMap<String, Object>();
        p.put("userId", user);
        p.put("firstName", first);
        p.put("lastName", "Perera");
        p.put("phone", "+94 77 000 0000");
        p.put("designationId", 5);
        p.put("joinDate", "2024-03-01");
        p.put("reportingManagerUserId", null);
        p.put("departmentId", department);
        p.put("avatarObjectKey", "avatars/" + user + "/a.png");
        p.put("cvObjectKey", null);
        return p;
    }

    @Test
    void sourceEventsMaintainTheProjectionInVersionOrder() {
        Instant t = Instant.parse("2026-06-01T00:00:00Z");
        var verified = envelope(
                "user.verified",
                t,
                Map.of("userId", 41, "email", "nimal@test.local", "username", "nimal", "verifiedAt", t.toString()));
        var assigned = envelope(
                "user.assignment.updated",
                t.plusSeconds(10),
                Map.of(
                        "userId",
                        41,
                        "departmentId",
                        7,
                        "assignedAt",
                        t.plusSeconds(10).toString()));
        var profileNew = envelope("employee.profile.updated", t.plusSeconds(20), profile(41, "Nimal", 99L));
        send(verified);
        send(assigned);
        send(profileNew);
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> {
            var e = projection.find(41).orElseThrow();
            assertThat(e.email()).isEqualTo("nimal@test.local");
            assertThat(e.active()).isTrue();
            assertThat(e.departmentId()).isEqualTo(7L);
            assertThat(e.firstName()).isEqualTo("Nimal");
            assertThat(e.joinDate()).hasToString("2024-03-01");
        });

        // Late, older events (delivered out of order) and a redelivered duplicate.
        var oldAssignment = envelope(
                "user.assignment.updated",
                t.plusSeconds(30),
                Map.of(
                        "userId",
                        41,
                        "departmentId",
                        2,
                        "assignedAt",
                        t.minusSeconds(60).toString()));
        var oldProfile = envelope("employee.profile.updated", t.minusSeconds(60), profile(41, "Stale", 2L));
        send(oldAssignment);
        send(oldProfile);
        send(profileNew);
        // A malformed event parks; a later valid one still applies.
        var malformed = envelope("user.assignment.updated", t, Map.of("userId", "not-a-number"));
        send(malformed);
        var newer = envelope(
                "user.assignment.updated",
                t.plusSeconds(40),
                Map.of(
                        "userId",
                        41,
                        "departmentId",
                        8,
                        "assignedAt",
                        t.plusSeconds(40).toString()));
        send(newer);
        await().atMost(Duration.ofSeconds(60)).untilAsserted(() -> {
            assertThat(processed(oldAssignment)).isEqualTo(1);
            assertThat(processed(oldProfile)).isEqualTo(1);
            var e = projection.find(41).orElseThrow();
            assertThat(e.departmentId()).isEqualTo(8L);
            assertThat(e.firstName()).isEqualTo("Nimal");
            var parked = admin.getQueueInfo("document.parked");
            assertThat(parked).isNotNull();
            assertThat(parked.getMessageCount()).isGreaterThanOrEqualTo(1);
        });
        assertThat(processed(profileNew)).isEqualTo(1);
        assertThat(processed(malformed)).isZero();
        // The profile snapshot's departmentId (99, then 2) never replaced identity's assignment.
        assertThat(projection.find(41).orElseThrow().departmentId()).isEqualTo(8L);
        // No document facts came from these events: object keys are never copied.
        assertThat(jdbc.queryForObject(
                        "SELECT count(*) FROM information_schema.columns WHERE table_name='employee_projection' AND column_name LIKE '%object_key%'",
                        Integer.class))
                .isZero();
    }
}
