package com.ems.notification_service.recruitment;

import com.ems.common.event.EventEnvelope;
import com.ems.common.messaging.QueueFactory;
import com.ems.common.outbox.IdempotentConsumer;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import org.springframework.amqp.core.Declarables;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

/** Records referral notifications for the referrer; SMTP happens later in the delivery worker. */
@Component
public class RecruitmentNotificationConsumer {
    private static final Set<String> OUTCOMES = Set.of("SUBMITTED", "IN_REVIEW", "ACCEPTED", "REJECTED");

    private final JdbcTemplate jdbc;

    public RecruitmentNotificationConsumer(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnProperty(name = "ems.messaging.enabled", havingValue = "true", matchIfMissing = true)
    static class Topology {
        @Bean
        Declarables recruitmentNotificationTopology() {
            return QueueFactory.declare(
                    "notification.recruitment",
                    List.of("referral.submitted", "referral.status-changed", "user.verified"));
        }

        @Bean
        Listener recruitmentNotificationListener(RecruitmentNotificationConsumer consumer) {
            return new Listener(consumer);
        }
    }

    static class Listener {
        private final RecruitmentNotificationConsumer consumer;

        Listener(RecruitmentNotificationConsumer consumer) {
            this.consumer = consumer;
        }

        @RabbitListener(queues = "notification.recruitment.q")
        public void receive(EventEnvelope<JsonNode> event) {
            consumer.accept(event);
        }
    }

    @Transactional
    @IdempotentConsumer("notification.recruitment")
    public void accept(EventEnvelope<JsonNode> event) {
        var p = event.payload();
        switch (event.type()) {
            case "user.verified" -> {
                long user = p.path("userId").asLong();
                String email = p.path("email").asString("");
                if (user <= 0 || !email.contains("@") || email.length() > 320)
                    throw new IllegalArgumentException("Invalid referral recipient");
                jdbc.update(
                        "INSERT INTO recruitment_notification_contact(user_id,email,as_of) VALUES (?,?,?)"
                                + " ON CONFLICT(user_id) DO UPDATE SET email=excluded.email,as_of=excluded.as_of"
                                + " WHERE recruitment_notification_contact.as_of<excluded.as_of",
                        user,
                        email,
                        Timestamp.from(Instant.parse(p.path("verifiedAt").asString())));
            }
            case "referral.submitted", "referral.status-changed" -> {
                long referrer = p.path("referrerUserId").asLong();
                String outcome = p.path("status").asString("");
                String title = p.path("vacancyTitle").asString("");
                if (referrer <= 0 || !OUTCOMES.contains(outcome) || title.isBlank() || title.length() > 200)
                    throw new IllegalArgumentException("Invalid referral notification");
                if (event.type().equals("referral.submitted") != outcome.equals("SUBMITTED"))
                    throw new IllegalArgumentException("Referral event and status disagree");
                jdbc.update(
                        "INSERT INTO recruitment_notification_delivery(delivery_id,event_id,referrer_user_id,referral_id,"
                                + "vacancy_title,outcome) VALUES (?,?,?,?,?,?) ON CONFLICT(referral_id,outcome) DO NOTHING",
                        UUID.randomUUID(),
                        event.eventId(),
                        referrer,
                        UUID.fromString(p.path("referralId").asString()),
                        title,
                        outcome);
            }
            default -> {}
        }
    }
}
