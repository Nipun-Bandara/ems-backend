package com.ems.engagement_service.dashboard;

import static com.ems.engagement_service.dashboard.DashboardIntegrationTest.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.ems.common.event.EventEnvelope;
import com.ems.common.messaging.RabbitTopologyConfig;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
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
 * Real PostgreSQL and RabbitMQ. The startup bootstrap asks producers to replay; producer
 * replies, lifecycle events and heartbeats are published to ems.events exactly as the
 * producers' outbox pollers do, and the dashboard listener projects them.
 */
@SpringBootTest(
        properties = {
            "spring.config.import=",
            "ems.outbox.poll-interval=200ms",
            "ems.outbox.backoff-initial=200ms",
            "ems.outbox.backoff-max=1s"
        })
@ActiveProfiles("test")
@Testcontainers
@org.springframework.test.annotation.DirtiesContext(
        classMode = org.springframework.test.annotation.DirtiesContext.ClassMode.AFTER_CLASS)
class DashboardMessagingIntegrationTest {
    @Container
    static final PostgreSQLContainer DB = new PostgreSQLContainer("postgres:17").withDatabaseName("dashboard_events");

    @Container
    static final RabbitMQContainer RABBIT = new RabbitMQContainer("rabbitmq:4-management");

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", DB::getJdbcUrl);
        properties.add("spring.datasource.username", DB::getUsername);
        properties.add("spring.datasource.password", DB::getPassword);
        properties.add("spring.rabbitmq.host", RABBIT::getHost);
        properties.add("spring.rabbitmq.port", RABBIT::getAmqpPort);
        properties.add("spring.rabbitmq.username", RABBIT::getAdminUsername);
        properties.add("spring.rabbitmq.password", RABBIT::getAdminPassword);
    }

    @Autowired
    RabbitTemplate rabbit;

    @Autowired
    RabbitAdmin admin;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    JsonMapper json;

    @Autowired
    DashboardQuery query;

    private EventEnvelope<JsonNode> envelope(String type, Object payload) {
        return new EventEnvelope<>(UUID.randomUUID(), type, Instant.now(), null, json.valueToTree(payload));
    }

    private void send(EventEnvelope<JsonNode> event) {
        rabbit.convertAndSend(RabbitTopologyConfig.EVENTS_EXCHANGE, event.type(), event);
    }

    private void send(String type, Object payload) {
        send(envelope(type, payload));
    }

    private static Map<String, Object> page(UUID rebuild, String source, List<Map<String, Object>> items) {
        var p = new LinkedHashMap<String, Object>();
        p.put("rebuildId", rebuild);
        p.put("source", source);
        p.put("items", items);
        p.put("cursor", null);
        p.put("sent", items.size());
        p.put("total", items.size());
        p.put("done", true);
        return p;
    }

    @Test
    void bootstrapThenLiveFinalizationThroughTheBroker() {
        // 1. Startup bootstrap: one rebuild of every uninitialized source, published by the outbox.
        await().atMost(Duration.ofSeconds(30))
                .untilAsserted(() -> assertThat(jdbc.queryForObject(
                                "SELECT count(*) FROM outbox_event WHERE type='dashboard.rebuild.requested' AND sent_at IS NOT NULL",
                                Integer.class))
                        .isEqualTo(1));
        UUID rebuild = jdbc.queryForObject("SELECT id FROM dashboard_rebuild WHERE reason='BOOTSTRAP'", UUID.class);
        assertThat(jdbc.queryForObject(
                        "SELECT count(*) FROM dashboard_rebuild_source WHERE rebuild_id=?", Integer.class, rebuild))
                .isEqualTo(4);

        // 2. Producers answer with their history and start beating.
        UUID requestId = UUID.randomUUID();
        send(
                "dashboard.snapshot",
                page(
                        rebuild,
                        "leave",
                        List.of(
                                Map.of(
                                        "kind",
                                        "leave.balance",
                                        "data",
                                        balance(UUID.randomUUID(), ANN, "Annual", "9.50", 4)),
                                Map.of(
                                        "kind",
                                        "leave.request",
                                        "data",
                                        request(requestId, ANN, MGR, "PENDING", 0, 6)))));
        send("dashboard.snapshot", page(rebuild, "timesheet", List.of()));
        send(
                "dashboard.snapshot",
                page(
                        rebuild,
                        "claim",
                        List.of(Map.of(
                                "kind",
                                "claim",
                                "data",
                                claim(UUID.randomUUID(), ANN, "SUBMITTED", "12.00", 1, List.of(MGR))))));
        send("dashboard.snapshot", page(rebuild, "recruitment", List.of()));
        for (String source : List.of("leave", "timesheet", "claim", "recruitment"))
            send(
                    "dashboard.heartbeat",
                    Map.of("source", source, "sentAt", Instant.now().toString()));

        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> {
            var d = query.forUser(ANN);
            assertThat(d.sources()).allMatch(s -> s.status() == DashboardModels.SourceStatus.FRESH);
            assertThat(d.leave().balances()).hasSize(1);
            assertThat(d.leave().pending()).isEqualTo(1);
            assertThat(d.claims().submitted()).isEqualTo(1);
        });
        assertThat(jdbc.queryForObject(
                        "SELECT completed_at IS NOT NULL FROM dashboard_rebuild WHERE id=?", Boolean.class, rebuild))
                .isTrue();
        assertThat(query.forUser(MGR).reviews().leave()).isEqualTo(1);

        // 3. A malformed event is retried and parked without blocking later events.
        send("claim.submitted", Map.of("id", UUID.randomUUID(), "status", "SUBMITTED", "version", 1));

        // 4. Approval, then finalization; the provisional state is never counted as approved.
        send("leave.request.changed", Map.of("request", request(requestId, ANN, MGR, "APPROVAL_IN_PROGRESS", 1, 6)));
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> {
            var leave = query.forUser(ANN).leave();
            assertThat(leave.finalizing()).isEqualTo(1);
            assertThat(leave.upcomingApproved()).isZero();
        });
        var approved = envelope(
                "leave.approved",
                Map.of(
                        "requestId",
                        requestId,
                        "employeeId",
                        ANN,
                        "request",
                        request(requestId, ANN, MGR, "APPROVED", 2, 6)));
        send(approved);
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> {
            var leave = query.forUser(ANN).leave();
            assertThat(leave.finalizing()).isZero();
            assertThat(leave.upcomingApproved()).isEqualTo(1);
        });

        // 5. Redelivery of the same event and a late older version leave the counts alone.
        send(approved);
        send("leave.request.changed", Map.of("request", request(requestId, ANN, MGR, "PENDING", 0, 6)));
        UUID marker = UUID.randomUUID();
        send("claim.submitted", claim(marker, BEN, "SUBMITTED", "1.00", 1, List.of(ANN)));
        await().atMost(Duration.ofSeconds(30))
                .untilAsserted(
                        () -> assertThat(query.forUser(ANN).reviews().claims()).isEqualTo(1));
        var leave = query.forUser(ANN).leave();
        assertThat(leave.pending()).isZero();
        assertThat(leave.upcomingApproved()).isEqualTo(1);
        assertThat(jdbc.queryForObject(
                        "SELECT count(*) FROM processed_event WHERE event_id=?", Integer.class, approved.eventId()))
                .isEqualTo(1);

        await().atMost(Duration.ofSeconds(60))
                .untilAsserted(
                        () -> assertThat(admin.getQueueInfo("engagement.parked").getMessageCount())
                                .isEqualTo(1));
    }
}
