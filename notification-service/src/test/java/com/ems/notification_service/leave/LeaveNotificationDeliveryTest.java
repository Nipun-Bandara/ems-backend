package com.ems.notification_service.leave;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import java.io.ByteArrayOutputStream;
import java.sql.Date;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.MailSendException;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

class LeaveNotificationDeliveryTest {
    @Test
    void buildsASerializableMessageAndMarksOnlySuccessfulDelivery() throws Exception {
        var jdbc = mock(JdbcTemplate.class);
        var sender = mock(JavaMailSender.class);
        UUID workflow = fixture(jdbc, sender);
        var message = sender.createMimeMessage();
        new LeaveNotificationDelivery(
                        jdbc,
                        new com.ems.notification_service.mail.GuardedMailSender(sender),
                        manager(),
                        "no-reply@example.test")
                .recover();
        verify(sender).send(message);
        assertThat(message.getMessageID()).isEqualTo("<leave-" + workflow + "@ems.local>");
        var bytes = new ByteArrayOutputStream();
        message.writeTo(bytes);
        assertThat(bytes.toString(java.nio.charset.StandardCharsets.UTF_8)).contains("2026-12-15");
        verify(jdbc).update(contains("SET sent_at=now()"), eq(workflow));
        verify(jdbc, never()).update(contains("next_attempt=now()"), any(), any());
    }

    @Test
    void smtpFailurePersistsRetryWithoutMarkingSent() {
        var jdbc = mock(JdbcTemplate.class);
        var sender = mock(JavaMailSender.class);
        UUID workflow = fixture(jdbc, sender);
        doThrow(new MailSendException("SMTP offline")).when(sender).send(any(MimeMessage.class));
        new LeaveNotificationDelivery(
                        jdbc,
                        new com.ems.notification_service.mail.GuardedMailSender(sender),
                        manager(),
                        "no-reply@example.test")
                .recover();
        verify(jdbc).update(contains("next_attempt=now()"), eq("MailSendException"), eq(workflow));
        verify(jdbc, never()).update(contains("SET sent_at=now()"), any(UUID.class));
    }

    @Test
    void openBreakerLeavesTheDeliveryPendingAndItIsSentOnceAfterRecovery() throws Exception {
        var jdbc = mock(JdbcTemplate.class);
        var sender = mock(JavaMailSender.class);
        UUID workflow = fixture(jdbc, sender);
        var guard = new com.ems.notification_service.mail.GuardedMailSender(
                sender,
                new com.ems.notification_service.mail.MailResilienceProperties(
                        50, 10, 5, java.time.Duration.ofMillis(200), 1, 4, java.time.Duration.ofMillis(100)),
                null);
        // Open the breaker, as five failed sends to a dead relay would.
        doThrow(new MailSendException("relay down")).when(sender).send(any(MimeMessage.class));
        for (int i = 0; i < 5; i++) {
            try {
                guard.send(sender.createMimeMessage());
            } catch (MailSendException expected) {
                // counted
            }
        }
        assertThat(guard.state()).isEqualTo(io.github.resilience4j.circuitbreaker.CircuitBreaker.State.OPEN);
        org.mockito.Mockito.clearInvocations(sender);

        var delivery = new LeaveNotificationDelivery(jdbc, guard, manager(), "no-reply@example.test");
        delivery.recover();
        // Refused without touching the relay; the row backs off and stays unsent.
        verify(sender, never()).send(any(MimeMessage.class));
        verify(jdbc).update(contains("next_attempt=now()"), eq("CallNotPermittedException"), eq(workflow));
        verify(jdbc, never()).update(contains("SET sent_at=now()"), any(UUID.class));

        // Relay back, wait over: the next poll sends it once and marks it sent.
        Thread.sleep(300);
        org.mockito.Mockito.doNothing().when(sender).send(any(MimeMessage.class));
        when(jdbc.queryForList(startsWith("SELECT * FROM leave_notification_delivery")))
                .thenReturn(
                        List.of(Map.<String, Object>of(
                                "workflow_id", workflow,
                                "employee_id", 1L,
                                "request_id", UUID.randomUUID(),
                                "start_date", Date.valueOf("2026-12-15"),
                                "end_date", Date.valueOf("2026-12-15"))),
                        List.of());
        delivery.recover();
        verify(sender, org.mockito.Mockito.times(1)).send(any(MimeMessage.class));
        verify(jdbc).update(contains("SET sent_at=now()"), eq(workflow));
    }

    private UUID fixture(JdbcTemplate jdbc, JavaMailSender sender) {
        UUID id = UUID.randomUUID();
        Map<String, Object> row = Map.of(
                "workflow_id",
                id,
                "employee_id",
                1L,
                "request_id",
                UUID.randomUUID(),
                "start_date",
                Date.valueOf("2026-12-15"),
                "end_date",
                Date.valueOf("2026-12-15"));
        when(jdbc.queryForList(startsWith("SELECT * FROM leave_notification_delivery")))
                .thenReturn(List.of(row), List.of());
        when(jdbc.queryForList(startsWith("SELECT email"), eq(String.class), eq(1L)))
                .thenReturn(List.of("employee@example.test"));
        when(jdbc.queryForMap(startsWith("SELECT subject,body")))
                .thenReturn(Map.of(
                        "subject", "Leave approved", "body", "Approved {{startDate}} {{endDate}} {{requestId}}"));
        when(sender.createMimeMessage()).thenReturn(new MimeMessage(Session.getInstance(new Properties())));
        return id;
    }

    private PlatformTransactionManager manager() {
        var manager = mock(PlatformTransactionManager.class);
        when(manager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        return manager;
    }
}
