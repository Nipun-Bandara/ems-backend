package com.ems.notification_service.recruitment;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.ems.common.event.EventEnvelope;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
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
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(
        properties = {
            "ems.messaging.enabled=false",
            "management.health.mail.enabled=false",
            "ems.storage.enabled=false",
            "ems.claim-notification.poll-ms=3600000",
            "ems.timesheet-notification.poll-ms=3600000",
            "ems.leave-notification.poll-ms=3600000",
            "ems.recruitment-notification.poll-ms=3600000"
        })
@ActiveProfiles("test")
@Testcontainers
class RecruitmentNotificationIntegrationTest {
    @Container
    static final PostgreSQLContainer DB = new PostgreSQLContainer("postgres:17");

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry p) {
        p.add("spring.datasource.url", DB::getJdbcUrl);
        p.add("spring.datasource.username", DB::getUsername);
        p.add("spring.datasource.password", DB::getPassword);
    }

    @Autowired
    RecruitmentNotificationConsumer consumer;

    @Autowired
    RecruitmentNotificationDelivery delivery;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    JsonMapper json;

    @MockitoBean
    JavaMailSender sender;

    private EventEnvelope<tools.jackson.databind.JsonNode> event(String type, UUID referral, String status) {
        var payload = new LinkedHashMap<String, Object>();
        payload.put("referralId", referral);
        payload.put("vacancyId", UUID.randomUUID());
        payload.put("vacancyTitle", "Backend engineer");
        payload.put("referrerUserId", 901);
        payload.put("status", status);
        payload.put("version", 0);
        return EventEnvelope.of(type, json.valueToTree(payload));
    }

    @Test
    void referrerIsNotifiedOncePerOutcomeAndRetriesUntilDelivered() throws Exception {
        UUID referral = UUID.randomUUID();
        var submitted = event("referral.submitted", referral, "SUBMITTED");
        consumer.accept(submitted);
        consumer.accept(submitted);
        consumer.accept(event("referral.submitted", referral, "SUBMITTED"));
        consumer.accept(event("referral.status-changed", referral, "ACCEPTED"));
        assertThat(jdbc.queryForObject(
                        "SELECT count(*) FROM recruitment_notification_delivery WHERE referral_id=?",
                        Long.class,
                        referral))
                .isEqualTo(2);
        assertThatThrownBy(() -> consumer.accept(event("referral.status-changed", referral, "SUBMITTED")))
                .isInstanceOf(IllegalArgumentException.class);

        // No contact yet: nothing is sent and the row backs off.
        delivery.recover();
        verifyNoInteractions(sender);
        consumer.accept(EventEnvelope.of(
                "user.verified",
                json.valueToTree(Map.of(
                        "userId", 901, "email", "referrer@example.test", "verifiedAt", "2026-10-01T00:00:00Z"))));
        when(sender.createMimeMessage()).thenAnswer(i -> new MimeMessage(Session.getInstance(new Properties())));
        doThrow(new MailSendException("offline")).doNothing().when(sender).send(any(MimeMessage.class));
        for (int round = 0; round < 3; round++) {
            jdbc.update("UPDATE recruitment_notification_delivery SET next_attempt=now() WHERE sent_at IS NULL");
            delivery.recover();
        }
        var messages = org.mockito.ArgumentCaptor.forClass(MimeMessage.class);
        verify(sender, times(3)).send(messages.capture());
        assertThat(jdbc.queryForObject(
                        "SELECT count(*) FROM recruitment_notification_delivery WHERE sent_at IS NULL", Long.class))
                .isZero();
        var bodies = new ArrayList<String>();
        for (var message : messages.getAllValues()) {
            assertThat(message.getAllRecipients()[0].toString()).isEqualTo("referrer@example.test");
            assertThat(message.getMessageID()).startsWith("<referral-");
            bodies.add(message.getSubject() + "\n" + message.getContent());
        }
        assertThat(bodies)
                .anySatisfy(b -> assertThat(b).contains("submitted", "Backend engineer", referral.toString()))
                .anySatisfy(b -> assertThat(b).contains("accepted", "recruitment decision only"));
    }
}
