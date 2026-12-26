package com.ems.notification_service.inbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ems.common.contract.EventContract;
import com.ems.common.event.EventEnvelope;
import com.ems.notification_service.leave.LeaveNotificationConsumer;
import java.util.UUID;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.support.converter.JacksonJsonMessageConverter;
import org.springframework.amqp.support.converter.MessageConverter;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Consumer side of the event contracts notification-service relies on (contracts/consumers/
 * notification-service.*.json): every checked-in fixture, minimal and additive, goes through the
 * broker's byte form and the listener's envelope type into the real {@code @IdempotentConsumer}
 * handlers, twice, and is processed exactly once.
 */
@SpringBootTest(
        properties = {
            "ems.messaging.enabled=false",
            "management.health.mail.enabled=false",
            "management.health.rabbit.enabled=false",
            "ems.leave-notification.poll-ms=3600000",
            "ems.timesheet-notification.poll-ms=3600000",
            "ems.claim-notification.poll-ms=3600000",
            "ems.recruitment-notification.poll-ms=3600000",
            "ems.event-notification.poll-ms=3600000"
        })
@ActiveProfiles("test")
@Testcontainers
class NotificationConsumerContractTest {
    @Container
    static final PostgreSQLContainer DB = new PostgreSQLContainer("postgres:17");

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry p) {
        p.add("spring.datasource.url", DB::getJdbcUrl);
        p.add("spring.datasource.username", DB::getUsername);
        p.add("spring.datasource.password", DB::getPassword);
    }

    @Autowired
    InboxConsumer inbox;

    @Autowired
    LeaveNotificationConsumer leave;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    JsonMapper json;

    @MockitoBean
    JavaMailSender sender;

    MessageConverter converter;

    @BeforeEach
    void clean() {
        // The converter RabbitTopologyConfig builds from the service's JsonMapper.
        converter = new JacksonJsonMessageConverter(json);
        jdbc.execute("TRUNCATE user_notification, processed_event, leave_notification_delivery");
    }

    @Test
    void inboxConsumesEveryFixtureOnceAndToleratesAdditiveFields() {
        for (String type : new String[] {"leave.approved", "leave.balance.restored", "document.letter.issued"}) {
            EventContract.of(type, 1).fixtures().forEach((name, fixture) -> {
                jdbc.execute("TRUNCATE user_notification, processed_event");
                var event = deliverTwice(fixture, inbox::accept);
                int expected = "CANCELLED".equals(fixture.at("/payload/outcome").asString(null)) ? 0 : 1;
                assertThat(notifications(event))
                        .as("%s/%s notifications", type, name)
                        .isEqualTo(expected);
                assertThat(processed("notification.inbox", event))
                        .as("%s/%s processed", type, name)
                        .isEqualTo(1);
                if (expected == 1)
                    assertThat(jdbc.queryForObject(
                                    "SELECT recipient_user_id FROM user_notification WHERE event_id=?",
                                    Long.class,
                                    event.eventId()))
                            .isEqualTo(fixture.at("/payload/employeeId").asLong());
            });
        }
    }

    @Test
    void leaveDeliveryConsumesEveryLeaveApprovedFixtureOnce() {
        EventContract.of("leave.approved", 1).fixtures().forEach((name, fixture) -> {
            jdbc.execute("TRUNCATE processed_event, leave_notification_delivery");
            var event = deliverTwice(fixture, leave::accept);
            assertThat(jdbc.queryForObject(
                            "SELECT count(*) FROM leave_notification_delivery WHERE workflow_id=?",
                            Integer.class,
                            UUID.fromString(fixture.at("/payload/workflowId").asString())))
                    .as(name)
                    .isEqualTo(1);
            assertThat(processed("notification.leave", event)).as(name).isEqualTo(1);
        });
    }

    /**
     * Enum compatibility. Unknown outcomes are ignored (only APPROVAL_FAILED is acted on), so a
     * new outcome is additive. An unknown letterType is rejected and rolled back, so adding one
     * is a breaking change: this consumer must ship support first (docs/contracts.md).
     */
    @Test
    void unknownEnumValuesAreIgnoredOrRejectedWithoutBeingMarkedProcessed() {
        ObjectNode outcome = (ObjectNode) EventContract.of("leave.balance.restored", 1)
                .fixture("v1-minimal")
                .deepCopy();
        outcome.put("eventId", UUID.randomUUID().toString());
        ((ObjectNode) outcome.get("payload")).put("outcome", "PARTIALLY_RESTORED");
        var ignored = deliverTwice(outcome, inbox::accept);
        assertThat(notifications(ignored)).isZero();

        ObjectNode letter = (ObjectNode) EventContract.of("document.letter.issued", 1)
                .fixture("v1-minimal")
                .deepCopy();
        letter.put("eventId", UUID.randomUUID().toString());
        ((ObjectNode) letter.get("payload")).put("letterType", "SALARY_CERTIFICATE");
        var event = EventContract.fromWire(converter, EventContract.bytes(letter));
        assertThatThrownBy(() -> inbox.accept(event)).isInstanceOf(IllegalArgumentException.class);
        assertThat(processed("notification.inbox", event))
                .as("a rejected event is not recorded, so a fixed consumer can still process it")
                .isZero();
    }

    private EventEnvelope<JsonNode> deliverTwice(JsonNode fixture, Consumer<EventEnvelope<JsonNode>> handler) {
        byte[] wire = EventContract.bytes(fixture);
        var first = EventContract.fromWire(converter, wire);
        assertThat(first.eventId().toString()).isEqualTo(fixture.path("eventId").asString());
        handler.accept(first);
        // A redelivery is the same bytes, so the same eventId.
        handler.accept(EventContract.fromWire(converter, wire));
        return first;
    }

    private int notifications(EventEnvelope<JsonNode> event) {
        return jdbc.queryForObject(
                "SELECT count(*) FROM user_notification WHERE event_id=?", Integer.class, event.eventId());
    }

    private int processed(String consumer, EventEnvelope<JsonNode> event) {
        return jdbc.queryForObject(
                "SELECT count(*) FROM processed_event WHERE consumer=? AND event_id=?",
                Integer.class,
                consumer,
                event.eventId());
    }
}
