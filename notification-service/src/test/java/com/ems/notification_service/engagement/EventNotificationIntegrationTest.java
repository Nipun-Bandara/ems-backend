package com.ems.notification_service.engagement;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.ems.common.event.EventEnvelope;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import java.time.Instant;
import java.time.ZoneId;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.MailSendException;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.test.context.*;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(
        properties = {
            "ems.messaging.enabled=false",
            "management.health.mail.enabled=false",
            "ems.storage.enabled=false",
            "ems.claim-notification.poll-ms=3600000",
            "ems.timesheet-notification.poll-ms=3600000",
            "ems.leave-notification.poll-ms=3600000",
            "ems.recruitment-notification.poll-ms=3600000",
            "ems.event-notification.poll-ms=3600000"
        })
@ActiveProfiles("test")
@Testcontainers
class EventNotificationIntegrationTest {
    @Container
    static final PostgreSQLContainer DB = new PostgreSQLContainer("postgres:17");

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry p) {
        p.add("spring.datasource.url", DB::getJdbcUrl);
        p.add("spring.datasource.username", DB::getUsername);
        p.add("spring.datasource.password", DB::getPassword);
    }

    @Autowired
    EventNotificationConsumer consumer;

    @Autowired
    EventNotificationDelivery delivery;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    JsonMapper json;

    @MockitoBean
    JavaMailSender sender;

    private EventEnvelope<JsonNode> notice(UUID event, long recipient) {
        var payload = new LinkedHashMap<String, Object>();
        payload.put("eventId", event);
        payload.put("title", "Year-end party");
        payload.put("startsAt", "2026-12-31T12:30:00Z");
        payload.put("endsAt", "2026-12-31T15:30:00Z");
        payload.put("location", "Rooftop");
        payload.put("capacity", 50);
        payload.put("status", "CANCELLED");
        payload.put("version", 2);
        payload.put("timezone", "Asia/Colombo");
        payload.put("reason", "Venue unavailable");
        payload.put("recipientUserId", recipient);
        return EventEnvelope.of("event.cancellation-notice", json.valueToTree(payload));
    }

    private void verified(long user, String email) {
        consumer.accept(EventEnvelope.of(
                "user.verified",
                json.valueToTree(Map.of("userId", user, "email", email, "verifiedAt", "2026-10-01T00:00:00Z"))));
    }

    @Test
    void schedulesAreRenderedInTheEventZone() {
        assertThat(EventNotificationConsumer.schedule(
                        Instant.parse("2026-12-31T12:30:00Z"),
                        Instant.parse("2026-12-31T15:30:00Z"),
                        ZoneId.of("Asia/Colombo")))
                .isEqualTo("Thu 31 Dec 2026, 18:00–21:00 (Asia/Colombo, GMT+05:30)");
        assertThat(EventNotificationConsumer.schedule(
                        Instant.parse("2026-12-31T22:00:00Z"), Instant.parse("2027-01-01T02:00:00Z"), ZoneId.of("UTC")))
                .isEqualTo("Thu 31 Dec 2026, 22:00–Fri 1 Jan 2027, 02:00 (UTC, GMT)");
    }

    @Test
    void eachAttendeeIsNotifiedOnceAndDeliveryRetries() throws Exception {
        UUID event = UUID.randomUUID();
        var first = notice(event, 801);
        consumer.accept(first);
        consumer.accept(first);
        consumer.accept(notice(event, 801));
        consumer.accept(notice(event, 802));
        assertThat(jdbc.queryForObject(
                        "SELECT count(*) FROM event_notification_delivery WHERE company_event_id=?", Long.class, event))
                .isEqualTo(2);
        var invalid = notice(event, 803);
        ((tools.jackson.databind.node.ObjectNode) invalid.payload()).put("status", "PUBLISHED");
        assertThatThrownBy(() -> consumer.accept(invalid)).isInstanceOf(IllegalArgumentException.class);

        // No contact yet: nothing is sent and the rows back off.
        delivery.recover();
        verifyNoInteractions(sender);
        verified(801, "ann@example.test");
        verified(802, "ben@example.test");
        when(sender.createMimeMessage()).thenAnswer(i -> new MimeMessage(Session.getInstance(new Properties())));
        doThrow(new MailSendException("offline")).doNothing().when(sender).send(any(MimeMessage.class));
        for (int round = 0; round < 3; round++) {
            jdbc.update("UPDATE event_notification_delivery SET next_attempt=now() WHERE sent_at IS NULL");
            delivery.recover();
        }
        var messages = org.mockito.ArgumentCaptor.forClass(MimeMessage.class);
        verify(sender, times(3)).send(messages.capture());
        assertThat(jdbc.queryForObject(
                        "SELECT count(*) FROM event_notification_delivery WHERE sent_at IS NULL", Long.class))
                .isZero();
        var recipients = new HashSet<String>();
        for (var message : messages.getAllValues()) {
            assertThat(message.getAllRecipients()).hasSize(1);
            recipients.add(message.getAllRecipients()[0].toString());
            assertThat(message.getMessageID()).startsWith("<event-cancelled-");
            assertThat(message.getSubject()).isEqualTo("Cancelled: Year-end party");
            assertThat(message.getContent().toString())
                    .contains("Thu 31 Dec 2026, 18:00–21:00 (Asia/Colombo, GMT+05:30)", "Rooftop", "Venue unavailable")
                    .doesNotContain("ann@", "ben@");
        }
        assertThat(recipients).containsExactlyInAnyOrder("ann@example.test", "ben@example.test");
    }
}
