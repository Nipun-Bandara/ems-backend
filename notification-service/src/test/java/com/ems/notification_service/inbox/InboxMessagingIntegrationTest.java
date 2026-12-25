package com.ems.notification_service.inbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.ems.common.event.EventEnvelope;
import com.ems.common.messaging.RabbitTopologyConfig;
import java.time.Duration;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.test.context.*;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.rabbitmq.RabbitMQContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Real PostgreSQL and RabbitMQ: one published event reaches the audit dispatcher, the leave
 * e-mail consumer and the inbox consumer, each on its own queue; an unknown event is
 * acknowledged; a malformed one parks on the inbox's parked queue without blocking later events.
 */
@SpringBootTest(
        properties = {
            "management.health.mail.enabled=false",
            "ems.leave-notification.poll-ms=3600000",
            "ems.timesheet-notification.poll-ms=3600000",
            "ems.claim-notification.poll-ms=3600000",
            "ems.recruitment-notification.poll-ms=3600000",
            "ems.event-notification.poll-ms=3600000"
        })
@ActiveProfiles("test")
@Testcontainers
@org.springframework.test.annotation.DirtiesContext(
        classMode = org.springframework.test.annotation.DirtiesContext.ClassMode.AFTER_CLASS)
class InboxMessagingIntegrationTest {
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
    JdbcTemplate jdbc;

    @Autowired
    JsonMapper json;

    @MockitoBean
    JavaMailSender sender;

    private EventEnvelope<JsonNode> send(String type, Object payload) {
        EventEnvelope<JsonNode> event = EventEnvelope.of(type, (JsonNode) json.valueToTree(payload));
        rabbit.convertAndSend(RabbitTopologyConfig.EVENTS_EXCHANGE, type, event);
        return event;
    }

    private int count(String sql, Object... args) {
        return jdbc.queryForObject(sql, Integer.class, args);
    }

    @Test
    void auditEmailAndInAppEffectsAllOccurAndBadMessagesDoNotPoisonTheQueue() {
        UUID request = UUID.randomUUID();
        var approval = send("leave.approved", InboxIntegrationTest.approved(request));
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> {
            assertThat(count("SELECT count(*) FROM audit_log WHERE event_id=?", approval.eventId()))
                    .isEqualTo(1);
            assertThat(count("SELECT count(*) FROM user_notification WHERE event_id=?", approval.eventId()))
                    .isEqualTo(1);
            assertThat(count("SELECT count(*) FROM leave_notification_delivery WHERE event_id=?", approval.eventId()))
                    .isEqualTo(1);
        });

        // Unknown types and a malformed known one, followed by a valid event.
        var unknown = send("leave.something-new", Map.of("x", 1));
        var malformed = send("leave.approved", Map.of("requestId", UUID.randomUUID(), "employeeId", -1));
        send(approval.type(), approval.payload()); // replay of the same fact under a new id
        UUID claim = UUID.randomUUID();
        var claimEvent = send(
                "claim.submitted",
                Map.of(
                        "id",
                        claim,
                        "employeeId",
                        801,
                        "currency",
                        "LKR",
                        "total",
                        "20.00",
                        "status",
                        "SUBMITTED",
                        "version",
                        1,
                        "reviewerIds",
                        List.of(803)));
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> {
            assertThat(count("SELECT count(*) FROM user_notification WHERE event_id=?", claimEvent.eventId()))
                    .isEqualTo(1);
            assertThat(count("SELECT count(*) FROM audit_log WHERE event_id=?", unknown.eventId()))
                    .isEqualTo(1);
            assertThat(count("SELECT count(*) FROM audit_log WHERE event_id=?", malformed.eventId()))
                    .isEqualTo(1);
        });
        assertThat(count("SELECT count(*) FROM user_notification WHERE recipient_user_id=801"))
                .isEqualTo(1);
        assertThat(count("SELECT count(*) FROM user_notification WHERE event_id=?", unknown.eventId()))
                .isZero();

        // The malformed message ends on the inbox's parked queue after its retries.
        await().atMost(Duration.ofSeconds(90))
                .untilAsserted(() -> assertThat(
                                admin.getQueueInfo("notification.inbox.parked").getMessageCount())
                        .isEqualTo(1));
        assertThat(admin.getQueueInfo("notification.inbox.q").getMessageCount()).isZero();
    }
}
