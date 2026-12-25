package com.ems.engagement_service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.ems.common.event.EventEnvelope;
import com.ems.common.messaging.RabbitTopologyConfig;
import com.ems.common.outbox.OutboxPublisher;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.amqp.core.*;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.rabbitmq.RabbitMQContainer;
import tools.jackson.databind.json.JsonMapper;

/** Real PostgreSQL and RabbitMQ: transactional outbox, broker outage recovery and the retry path. */
@SpringBootTest(
        properties = {
            "spring.config.import=",
            "ems.outbox.poll-interval=200ms",
            "ems.outbox.backoff-initial=200ms",
            "ems.outbox.backoff-max=1s",
            // These tests read engagement.q directly; the dashboard listener and its startup
            // bootstrap are exercised by DashboardMessagingIntegrationTest.
            "ems.dashboard.listener-auto-startup=false",
            "ems.dashboard.auto-bootstrap=false"
        })
@ActiveProfiles("test")
@Testcontainers
@org.springframework.test.annotation.DirtiesContext(
        classMode = org.springframework.test.annotation.DirtiesContext.ClassMode.AFTER_CLASS)
class EngagementMessagingIntegrationTest {
    @Container
    static final PostgreSQLContainer DB = new PostgreSQLContainer("postgres:17").withDatabaseName("engagement_events");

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

    static final String PROBE = "engagement.test-events";

    @Autowired
    RabbitTemplate rabbit;

    @Autowired
    RabbitAdmin admin;

    @Autowired
    OutboxPublisher outbox;

    @Autowired
    TransactionTemplate transactions;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    JsonMapper json;

    @Autowired
    EventService events;

    @BeforeEach
    void probe() {
        // Durable, so it survives the broker application restart below.
        admin.declareQueue(new Queue(PROBE, true));
        admin.declareBinding(BindingBuilder.bind(new Queue(PROBE))
                .to(new TopicExchange(RabbitTopologyConfig.EVENTS_EXCHANGE))
                .with("engagement-test.*"));
        admin.purgeQueue(PROBE, false);
        jdbc.update("DELETE FROM outbox_event");
    }

    private UUID publish(String type, String correlationId) {
        return transactions.execute(status -> {
            MDC.put("correlationId", correlationId);
            try {
                return outbox.publish("engagement-test", "a1", type, Map.of("startsAt", "2026-12-25T04:30:00Z"));
            } finally {
                MDC.remove("correlationId");
            }
        });
    }

    @Test
    void topologyIsDeclaredOnTheBroker() {
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> {
            assertThat(admin.getQueueProperties("engagement.q")).isNotNull();
            assertThat(admin.getQueueProperties("engagement.retry")).isNotNull();
            assertThat(admin.getQueueProperties("engagement.parked")).isNotNull();
        });
    }

    @Test
    void committedEventsArePublishedAndRolledBackOnesAreNot() throws Exception {
        transactions.executeWithoutResult(status -> {
            outbox.publish("engagement-test", "rolled-back", "engagement-test.discarded", Map.of());
            status.setRollbackOnly();
        });
        UUID id = publish("engagement-test.created", "engagement-outbox");
        var message = rabbit.receive(PROBE, 15_000);
        assertThat(message).isNotNull();
        var envelope = json.readTree(message.getBody());
        assertThat(envelope.path("eventId").asString()).isEqualTo(id.toString());
        assertThat(envelope.path("type").asString()).isEqualTo("engagement-test.created");
        assertThat(envelope.path("correlationId").asString()).isEqualTo("engagement-outbox");
        assertThat(envelope.path("payload").path("startsAt").asString()).isEqualTo("2026-12-25T04:30:00Z");
        assertThat(rabbit.receive(PROBE, 1_000)).as("rolled-back event").isNull();
    }

    @Test
    void outboxKeepsEventsThroughABrokerOutageAndDeliversThemAfterwards() throws Exception {
        assertThat(RABBIT.execInContainer("rabbitmqctl", "stop_app").getExitCode())
                .isZero();
        UUID id;
        try {
            id = publish("engagement-test.during-outage", "engagement-outage");
            await().atMost(Duration.ofSeconds(30))
                    .untilAsserted(() -> assertThat(
                                    jdbc.queryForMap("SELECT attempts, sent_at FROM outbox_event WHERE id=?", id))
                            .satisfies(row -> {
                                assertThat(((Number) row.get("attempts")).intValue())
                                        .isPositive();
                                assertThat(row.get("sent_at")).isNull();
                            }));
        } finally {
            assertThat(RABBIT.execInContainer("rabbitmqctl", "start_app").getExitCode())
                    .isZero();
        }
        await().atMost(Duration.ofSeconds(60))
                .untilAsserted(() -> assertThat(jdbc.queryForObject(
                                "SELECT sent_at IS NOT NULL FROM outbox_event WHERE id=?", Boolean.class, id))
                        .isTrue());
        var message = rabbit.receive(PROBE, 15_000);
        assertThat(message).isNotNull();
        assertThat(new String(message.getBody())).contains(id.toString(), "engagement-outage");
    }

    @Test
    void retryRoutingReturnsDeadLetteredMessagesToTheWorkQueue() throws Exception {
        await().atMost(Duration.ofSeconds(30))
                .untilAsserted(() ->
                        assertThat(admin.getQueueProperties("engagement.q")).isNotNull());
        admin.purgeQueue("engagement.q", false);
        var event = EventEnvelope.of("engagement-test.retried", Map.of("goalId", "g1"));
        // The retry queue dead-letters back to ems.events with the service's retry key.
        rabbit.convertAndSend(RabbitTopologyConfig.EVENTS_EXCHANGE, "engagement.retry", event);
        var message = rabbit.receive("engagement.q", 15_000);
        assertThat(message).isNotNull();
        assertThat(new String(message.getBody())).contains(event.eventId().toString(), "engagement-test.retried");
        // Other services' retry keys never reach engagement.q.
        rabbit.convertAndSend(RabbitTopologyConfig.EVENTS_EXCHANGE, "recruitment.retry", event);
        assertThat(rabbit.receive("engagement.q", 1_000)).isNull();
    }

    @Test
    void cancellationSendsOneTargetedNoticePerCurrentAttendeeThroughTheBroker() throws Exception {
        String notices = "engagement.test-notices";
        admin.declareQueue(new Queue(notices, true));
        admin.declareBinding(BindingBuilder.bind(new Queue(notices))
                .to(new TopicExchange(RabbitTopologyConfig.EVENTS_EXCHANGE))
                .with("event.cancellation-notice"));
        admin.purgeQueue(notices, false);
        var start = java.time.Instant.now().plus(java.time.Duration.ofDays(3));
        var event = events.create(
                7,
                new Models.EventInput(
                        "Quiz night", "", start, start.plus(java.time.Duration.ofHours(2)), "Hall", 10, "People team"));
        events.attend(301, event.id());
        events.attend(302, event.id());
        events.attend(303, event.id());
        events.withdraw(303, event.id());
        events.cancel(7, event.id(), new Models.CancelInput(0L, "Hall flooded"));
        var recipients = new java.util.HashSet<Long>();
        for (int i = 0; i < 2; i++) {
            var message = rabbit.receive(notices, 15_000);
            assertThat(message).isNotNull();
            var envelope = json.readTree(message.getBody());
            assertThat(envelope.path("type").asString()).isEqualTo("event.cancellation-notice");
            recipients.add(envelope.path("payload").path("recipientUserId").asLong());
        }
        assertThat(recipients).containsExactlyInAnyOrder(301L, 302L);
        assertThat(rabbit.receive(notices, 1_000)).isNull();
    }
}
