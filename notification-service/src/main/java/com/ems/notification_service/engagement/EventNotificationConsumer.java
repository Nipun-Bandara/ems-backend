package com.ems.notification_service.engagement;

import com.ems.common.event.EventEnvelope;
import com.ems.common.messaging.QueueFactory;
import com.ems.common.outbox.IdempotentConsumer;
import java.sql.Timestamp;
import java.time.*;
import java.time.format.DateTimeFormatter;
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

/** Records one cancellation email per attendee; SMTP happens later in the delivery worker. */
@Component
public class EventNotificationConsumer {
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("EEE d MMM yyyy, HH:mm", Locale.ENGLISH);
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm", Locale.ENGLISH);

    private final JdbcTemplate jdbc;

    public EventNotificationConsumer(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnProperty(name = "ems.messaging.enabled", havingValue = "true", matchIfMissing = true)
    static class Topology {
        @Bean
        Declarables eventNotificationTopology() {
            return QueueFactory.declare(
                    "notification.engagement", List.of("event.cancellation-notice", "user.verified"));
        }

        @Bean
        Listener eventNotificationListener(EventNotificationConsumer consumer) {
            return new Listener(consumer);
        }
    }

    static class Listener {
        private final EventNotificationConsumer consumer;

        Listener(EventNotificationConsumer consumer) {
            this.consumer = consumer;
        }

        @RabbitListener(queues = "notification.engagement.q")
        public void receive(EventEnvelope<JsonNode> event) {
            consumer.accept(event);
        }
    }

    /** "Fri 25 Dec 2026, 16:00–18:00 (Asia/Colombo, GMT+05:30)", in the zone the event was published with. */
    static String schedule(Instant startsAt, Instant endsAt, ZoneId zone) {
        var start = startsAt.atZone(zone);
        var end = endsAt.atZone(zone);
        String until = start.toLocalDate().equals(end.toLocalDate()) ? end.format(TIME) : end.format(DAY);
        String offset = start.getOffset().getId().equals("Z")
                ? "GMT"
                : "GMT" + start.getOffset().getId();
        return start.format(DAY) + "–" + until + " (" + zone.getId() + ", " + offset + ")";
    }

    @Transactional
    @IdempotentConsumer("notification.engagement")
    public void accept(EventEnvelope<JsonNode> event) {
        var p = event.payload();
        switch (event.type()) {
            case "user.verified" -> {
                long user = p.path("userId").asLong();
                String email = p.path("email").asString("");
                if (user <= 0 || !email.contains("@") || email.length() > 320)
                    throw new IllegalArgumentException("Invalid event recipient");
                jdbc.update(
                        "INSERT INTO event_notification_contact(user_id,email,as_of) VALUES (?,?,?)"
                                + " ON CONFLICT(user_id) DO UPDATE SET email=excluded.email,as_of=excluded.as_of"
                                + " WHERE event_notification_contact.as_of<excluded.as_of",
                        user,
                        email,
                        Timestamp.from(Instant.parse(p.path("verifiedAt").asString())));
            }
            case "event.cancellation-notice" -> {
                long recipient = p.path("recipientUserId").asLong();
                String title = p.path("title").asString("");
                String location = p.path("location").asString("");
                String reason = p.path("reason").asString("");
                if (recipient <= 0
                        || title.isBlank()
                        || title.length() > 200
                        || location.length() > 200
                        || reason.isBlank()
                        || reason.length() > 500
                        || !"CANCELLED".equals(p.path("status").asString()))
                    throw new IllegalArgumentException("Invalid event cancellation notice");
                String schedule = schedule(
                        Instant.parse(p.path("startsAt").asString()),
                        Instant.parse(p.path("endsAt").asString()),
                        ZoneId.of(p.path("timezone").asString()));
                jdbc.update(
                        "INSERT INTO event_notification_delivery(delivery_id,event_id,company_event_id,recipient_user_id,"
                                + "event_title,schedule,location,reason) VALUES (?,?,?,?,?,?,?,?)"
                                + " ON CONFLICT(company_event_id,recipient_user_id) DO NOTHING",
                        UUID.randomUUID(),
                        event.eventId(),
                        UUID.fromString(p.path("eventId").asString()),
                        recipient,
                        title,
                        schedule,
                        location,
                        reason);
            }
            default -> {}
        }
    }
}
