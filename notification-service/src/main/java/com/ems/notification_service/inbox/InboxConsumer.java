package com.ems.notification_service.inbox;

import com.ems.common.event.EventEnvelope;
import com.ems.common.messaging.QueueFactory;
import com.ems.common.outbox.IdempotentConsumer;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Declarables;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

/**
 * Turns workflow events into in-app notifications on its own queue, {@code
 * notification.inbox.q}. A queue hands each message to one consumer, so the audit log keeps
 * {@code notification.q} and the e-mail consumers keep theirs; binding this queue to the same
 * routing keys is what gives every one of them its own copy of the event.
 *
 * <p>Recipients come only from the event itself (owner, approver, reviewer list, referrer,
 * attendee) -- the same event-derived facts the e-mail consumers use. Text is composed here from
 * a few validated fields; nothing else from the payload is kept. Every target is one of {@link
 * #PATHS}: fixed relative frontend paths, never a value taken from the event.
 *
 * <p>An event type this consumer has nothing for is acknowledged and ignored. A known event
 * with an invalid payload throws, so ems-common's retry queue and then {@code
 * notification.inbox.parked} take it, without blocking the messages behind it.
 */
@Component
public class InboxConsumer {
    private static final Logger log = LoggerFactory.getLogger(InboxConsumer.class);

    static final String SERVICE = "notification.inbox";
    static final String QUEUE = SERVICE + ".q";

    public static final List<String> EVENTS = List.of(
            "leave.request.changed",
            "leave.approved",
            "leave.balance.restored",
            "timesheet.submitted",
            "timesheet.decided",
            "claim.submitted",
            "claim.approved",
            "claim.rejected",
            "referral.status-changed",
            "event.cancellation-notice",
            "letter.requested",
            "letter.reviewed",
            "document.letter.issued");

    /** Every link a notification can carry. Checked again by the database constraint. */
    public static final Set<String> PATHS = Set.of(
            "/leave-management",
            "/timesheets",
            "/timesheets/review",
            "/claims",
            "/claims/review",
            "/referrals",
            "/events",
            "/letters",
            "/letters/review");

    private static final int MAX_REVIEWERS = 500;

    record Notice(long recipient, String dedupe, String kind, String title, String body, String path) {
        Notice {
            if (recipient <= 0) throw new IllegalArgumentException("Invalid recipient");
            if (!PATHS.contains(path)) throw new IllegalArgumentException("Unsafe target path");
            if (title.length() > 200 || body.length() > 500 || dedupe.length() > 200)
                throw new IllegalArgumentException("Notification text too long");
        }
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnProperty(name = "ems.messaging.enabled", havingValue = "true", matchIfMissing = true)
    static class Topology {
        @Bean
        Declarables inboxNotificationTopology() {
            return QueueFactory.declare(SERVICE, EVENTS);
        }

        @Bean
        Listener inboxNotificationListener(InboxConsumer consumer) {
            return new Listener(consumer);
        }
    }

    static class Listener {
        private final InboxConsumer consumer;

        Listener(InboxConsumer consumer) {
            this.consumer = consumer;
        }

        @RabbitListener(queues = QUEUE)
        public void receive(EventEnvelope<JsonNode> event) {
            consumer.accept(event);
        }
    }

    private final JdbcTemplate jdbc;

    public InboxConsumer(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Idempotent twice over: a redelivered event id is skipped by the aspect, and the unique keys
     * (recipient, event, channel) and (recipient, business fact, channel) make the insert a no-op
     * for a replay under the same or a new event id.
     */
    @Transactional
    @IdempotentConsumer("notification.inbox")
    public void accept(EventEnvelope<JsonNode> event) {
        List<Notice> notices = notices(event.type(), event.payload());
        if (notices == null) {
            log.debug("No in-app notification for {}; acknowledging {}", event.type(), event.eventId());
            return;
        }
        Timestamp at = Timestamp.from(event.occurredAt());
        for (Notice n : notices) {
            jdbc.update(
                    "INSERT INTO user_notification(id,recipient_user_id,event_id,channel,dedupe_key,kind,title,body,"
                            + "target_path,occurred_at) VALUES (?,?,?,'IN_APP',?,?,?,?,?,?) ON CONFLICT DO NOTHING",
                    UUID.randomUUID(),
                    n.recipient(),
                    event.eventId(),
                    n.dedupe(),
                    n.kind(),
                    n.title(),
                    n.body(),
                    n.path(),
                    at);
        }
    }

    /** null: not an event this consumer handles. Empty: handled, nobody to tell. */
    static List<Notice> notices(String type, JsonNode p) {
        return switch (type) {
            case "leave.request.changed" -> leaveChanged(p);
            case "leave.approved" -> {
                var r = p.path("request");
                UUID id = uuid(p, "requestId");
                yield List.of(new Notice(
                        id(p, "employeeId"),
                        "leave.approved:" + id,
                        "LEAVE_APPROVED",
                        "Leave approved",
                        "Your leave from %s to %s is approved."
                                .formatted(
                                        date(r.isMissingNode() ? p : r, "startDate"),
                                        date(r.isMissingNode() ? p : r, "endDate")),
                        "/leave-management"));
            }
            case "leave.balance.restored" -> {
                // CANCELLED is the employee's own action; only a failed approval needs telling.
                if (!"APPROVAL_FAILED".equals(p.path("outcome").asString(""))) yield List.of();
                UUID id = uuid(p, "requestId");
                yield List.of(new Notice(
                        id(p, "employeeId"),
                        "leave.failed:" + id + ":" + uuid(p, "workflowId"),
                        "LEAVE_FAILED",
                        "Leave approval could not be completed",
                        "Your approved leave request could not be finalized and its days were returned. Please submit it again or contact HR.",
                        "/leave-management"));
            }
            case "timesheet.submitted" -> {
                if (!"SUBMITTED".equals(p.path("status").asString(""))) yield List.of();
                UUID id = uuid(p, "id");
                long owner = id(p, "employeeId");
                String week = date(p, "weekStart");
                yield reviewers(p, owner).stream()
                        .map(reviewer -> new Notice(
                                reviewer,
                                "timesheet.review:" + id + ":v" + version(p),
                                "TIMESHEET_REVIEW",
                                "Timesheet to review",
                                "A timesheet for the week of %s is waiting for your review.".formatted(week),
                                "/timesheets/review"))
                        .toList();
            }
            case "timesheet.decided" -> {
                String outcome = p.path("outcome").asString("");
                if (!Set.of("APPROVED", "REJECTED").contains(outcome))
                    throw new IllegalArgumentException("Invalid timesheet outcome");
                boolean approved = outcome.equals("APPROVED");
                String week = date(p, "weekStart");
                yield List.of(new Notice(
                        id(p, "employeeId"),
                        "timesheet.decided:" + uuid(p, "decisionId"),
                        approved ? "TIMESHEET_APPROVED" : "TIMESHEET_REJECTED",
                        approved ? "Timesheet approved" : "Timesheet needs changes",
                        approved
                                ? "Your timesheet for the week of %s is approved.".formatted(week)
                                : "Your timesheet for the week of %s was returned. Open it to see the reason and resubmit."
                                        .formatted(week),
                        "/timesheets"));
            }
            case "claim.submitted" -> {
                if (!"SUBMITTED".equals(p.path("status").asString(""))) yield List.of();
                UUID id = uuid(p, "id");
                long owner = id(p, "employeeId");
                String amount = amount(p);
                yield reviewers(p, owner).stream()
                        .map(reviewer -> new Notice(
                                reviewer,
                                "claim.review:" + id + ":v" + version(p),
                                "CLAIM_REVIEW",
                                "Expense claim to review",
                                "An expense claim for %s is waiting for your review.".formatted(amount),
                                "/claims/review"))
                        .toList();
            }
            case "claim.approved", "claim.rejected" -> {
                String outcome = type.substring("claim.".length()).toUpperCase(Locale.ROOT);
                if (!outcome.equals(p.path("status").asString("")))
                    throw new IllegalArgumentException("Claim event and status disagree");
                boolean approved = outcome.equals("APPROVED");
                UUID id = uuid(p, "id");
                String amount = amount(p);
                yield List.of(new Notice(
                        id(p, "employeeId"),
                        "claim." + outcome.toLowerCase(Locale.ROOT) + ":" + id + ":v" + version(p),
                        approved ? "CLAIM_APPROVED" : "CLAIM_REJECTED",
                        approved ? "Expense claim approved" : "Expense claim rejected",
                        approved
                                ? "Your claim for %s is approved for reimbursement. This does not confirm payment."
                                        .formatted(amount)
                                : "Your claim for %s was rejected. Open it to see the reason.".formatted(amount),
                        "/claims"));
            }
            case "referral.status-changed" -> {
                String status = p.path("status").asString("");
                if (!Set.of("IN_REVIEW", "ACCEPTED", "REJECTED").contains(status))
                    throw new IllegalArgumentException("Invalid referral status");
                String title = text(p, "vacancyTitle", 200);
                yield List.of(new Notice(
                        id(p, "referrerUserId"),
                        "referral:" + uuid(p, "referralId") + ":" + status,
                        "REFERRAL_" + status,
                        switch (status) {
                            case "IN_REVIEW" -> "Referral in review";
                            case "ACCEPTED" -> "Referral accepted";
                            default -> "Referral update";
                        },
                        switch (status) {
                            case "IN_REVIEW" -> "HR is reviewing your referral for \"%s\".".formatted(clip(title, 120));
                            case "ACCEPTED" -> "HR accepted your referral for \"%s\".".formatted(clip(title, 120));
                            default ->
                                "Your referral for \"%s\" will not go further. Thank you for referring."
                                        .formatted(clip(title, 120));
                        },
                        "/referrals"));
            }
            case "event.cancellation-notice" -> {
                if (!"CANCELLED".equals(p.path("status").asString("")))
                    throw new IllegalArgumentException("Invalid event cancellation notice");
                String title = text(p, "title", 200);
                yield List.of(new Notice(
                        id(p, "recipientUserId"),
                        "event.cancelled:" + uuid(p, "eventId"),
                        "EVENT_CANCELLED",
                        "Event cancelled",
                        "\"%s\", which you were attending, has been cancelled.".formatted(clip(title, 150)),
                        "/events"));
            }
            case "letter.requested" -> {
                if (!"REQUESTED".equals(p.path("status").asString(""))) yield List.of();
                UUID id = uuid(p, "requestId");
                String label = letterLabel(p);
                yield reviewers(p, id(p, "employeeId")).stream()
                        .map(reviewer -> new Notice(
                                reviewer,
                                "letter.review:" + id + ":v" + version(p),
                                "LETTER_REVIEW",
                                "Letter request to review",
                                "A %s request is waiting for HR review.".formatted(label),
                                "/letters/review"))
                        .toList();
            }
            case "letter.reviewed" -> {
                String outcome = p.path("outcome").asString("");
                String status = p.path("status").asString("");
                boolean approved = outcome.equals("APPROVED") && status.equals("APPROVED_FOR_GENERATION");
                if (!approved && !(outcome.equals("REJECTED") && status.equals("REJECTED")))
                    throw new IllegalArgumentException("Invalid letter review outcome");
                UUID id = uuid(p, "requestId");
                String label = letterLabel(p);
                yield List.of(new Notice(
                        id(p, "employeeId"),
                        "letter.reviewed:" + id,
                        approved ? "LETTER_APPROVED" : "LETTER_REJECTED",
                        approved ? "Letter request approved" : "Letter request rejected",
                        approved
                                ? "Your %s request is approved. The letter is prepared next; track it under Letters."
                                        .formatted(label)
                                : "Your %s request was rejected. Open it to see the reason.".formatted(label),
                        "/letters"));
            }
            case "document.letter.issued" -> {
                if (!"ISSUED".equals(p.path("status").asString("")))
                    throw new IllegalArgumentException("Invalid issued letter status");
                UUID id = uuid(p, "requestId");
                uuid(p, "documentId");
                yield List.of(new Notice(
                        id(p, "employeeId"),
                        "letter.issued:" + id,
                        "LETTER_ISSUED",
                        "Your letter is ready",
                        "Your %s has been issued. Download it under Letters.".formatted(letterLabel(p)),
                        "/letters"));
            }
            default -> null;
        };
    }

    private static String letterLabel(JsonNode p) {
        return switch (p.path("letterType").asString("")) {
            case "EMPLOYMENT_CONFIRMATION" -> "employment confirmation letter";
            case "SERVICE_LETTER" -> "service letter";
            default -> throw new IllegalArgumentException("Invalid letterType");
        };
    }

    private static List<Notice> leaveChanged(JsonNode p) {
        var r = p.path("request");
        UUID id = uuid(r, "id");
        long owner = id(r, "employeeId");
        String action = p.path("action").asString("");
        String status = r.path("status").asString("");
        String range = "%s to %s".formatted(date(r, "startDate"), date(r, "endDate"));
        return switch (action) {
            case "SUBMITTED", "ROUTED" -> {
                if (!"PENDING".equals(status)) yield List.of();
                long approver = id(r, "approverId");
                if (approver == owner) yield List.of();
                yield List.of(new Notice(
                        approver,
                        "leave.review:" + id + ":v" + version(r),
                        "LEAVE_REVIEW",
                        "Leave request to review",
                        "A leave request for %s is waiting for your approval.".formatted(range),
                        "/leave-management"));
            }
            case "REJECTED" ->
                List.of(new Notice(
                        owner,
                        "leave.rejected:" + id,
                        "LEAVE_REJECTED",
                        "Leave request rejected",
                        "Your leave request for %s was rejected. Open it to see the reason.".formatted(range),
                        "/leave-management"));
            default -> List.of();
        };
    }

    private static List<Long> reviewers(JsonNode p, long owner) {
        var node = p.path("reviewerIds");
        if (!node.isArray()) return List.of(); // events from before item 42 name no reviewers
        if (node.size() > MAX_REVIEWERS) throw new IllegalArgumentException("Too many reviewers");
        var out = new LinkedHashSet<Long>();
        for (var n : node) {
            if (!n.isIntegralNumber() || n.asLong() <= 0) throw new IllegalArgumentException("Invalid reviewer");
            if (n.asLong() != owner) out.add(n.asLong());
        }
        return List.copyOf(out);
    }

    private static long id(JsonNode p, String field) {
        var n = p.path(field);
        long v = n.isIntegralNumber()
                ? n.asLong()
                : n.isString() && n.asString().matches("\\d{1,18}") ? Long.parseLong(n.asString()) : 0;
        if (v <= 0) throw new IllegalArgumentException("Invalid " + field);
        return v;
    }

    private static UUID uuid(JsonNode p, String field) {
        try {
            return UUID.fromString(p.path(field).asString(""));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Invalid " + field);
        }
    }

    private static long version(JsonNode p) {
        var n = p.path("version");
        if (!n.isIntegralNumber() || n.asLong() < 0) throw new IllegalArgumentException("Invalid version");
        return n.asLong();
    }

    private static String date(JsonNode p, String field) {
        return LocalDate.parse(p.path(field).asString("")).toString();
    }

    private static String amount(JsonNode p) {
        String currency = p.path("currency").asString("");
        if (!currency.matches("[A-Z]{3}")) throw new IllegalArgumentException("Invalid currency");
        var total = new java.math.BigDecimal(p.path("total").asString(""));
        if (total.signum() <= 0) throw new IllegalArgumentException("Invalid total");
        return currency + " "
                + total.setScale(2, java.math.RoundingMode.HALF_UP).toPlainString();
    }

    private static String text(JsonNode p, String field, int max) {
        String v = p.path(field).asString("").strip();
        if (v.isEmpty() || v.length() > max) throw new IllegalArgumentException("Invalid " + field);
        // Plain text only; control characters are dropped rather than rendered.
        return v.replaceAll("\\p{Cntrl}", " ");
    }

    private static String clip(String v, int max) {
        return v.length() <= max ? v : v.substring(0, max - 1) + "…";
    }
}
