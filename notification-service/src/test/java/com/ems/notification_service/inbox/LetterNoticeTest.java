package com.ems.notification_service.inbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The letter-request notice templates: who is told, what they read and where it links. */
class LetterNoticeTest {
    final JsonMapper json = JsonMapper.builder().build();
    final UUID id = UUID.randomUUID();

    JsonNode payload(Map<String, Object> extra) {
        var p = new LinkedHashMap<String, Object>();
        p.put("requestId", id.toString());
        p.put("employeeId", 8);
        p.put("letterType", "EMPLOYMENT_CONFIRMATION");
        p.put("version", 0);
        p.putAll(extra);
        return json.valueToTree(p);
    }

    @Test
    void newRequestsNotifyActiveReviewersButNeverTheRequester() {
        var notices = InboxConsumer.notices(
                "letter.requested", payload(Map.of("status", "REQUESTED", "reviewerIds", List.of(7, 8, 11))));
        assertThat(notices).extracting(InboxConsumer.Notice::recipient).containsExactly(7L, 11L);
        assertThat(notices).allSatisfy(n -> {
            assertThat(n.kind()).isEqualTo("LETTER_REVIEW");
            assertThat(n.path()).isEqualTo("/letters/review");
            assertThat(n.body()).contains("employment confirmation letter");
            assertThat(n.dedupe()).isEqualTo("letter.review:" + id + ":v0");
        });
        assertThat(InboxConsumer.notices("letter.requested", payload(Map.of("status", "REQUESTED"))))
                .isEmpty();
    }

    @Test
    void reviewOutcomesNotifyTheOwnerWithoutTheReason() {
        var approved = InboxConsumer.notices(
                "letter.reviewed",
                payload(Map.of("outcome", "APPROVED", "status", "APPROVED_FOR_GENERATION", "version", 1)));
        assertThat(approved).singleElement().satisfies(n -> {
            assertThat(n.recipient()).isEqualTo(8L);
            assertThat(n.kind()).isEqualTo("LETTER_APPROVED");
            assertThat(n.path()).isEqualTo("/letters");
        });
        var rejected = InboxConsumer.notices(
                "letter.reviewed",
                payload(Map.of(
                        "outcome",
                        "REJECTED",
                        "status",
                        "REJECTED",
                        "version",
                        1,
                        "letterType",
                        "SERVICE_LETTER",
                        "rejectionReason",
                        "private text")));
        assertThat(rejected).singleElement().satisfies(n -> {
            assertThat(n.kind()).isEqualTo("LETTER_REJECTED");
            assertThat(n.body()).contains("service letter").doesNotContain("private text");
            assertThat(n.dedupe()).isEqualTo("letter.reviewed:" + id);
        });
    }

    @Test
    void anIssuedLetterNotifiesTheOwnerOnce() {
        var docId = UUID.randomUUID().toString();
        var issued = InboxConsumer.notices(
                "document.letter.issued",
                payload(Map.of(
                        "status", "ISSUED", "version", 7, "documentId", docId, "issuedAt", "2026-12-25T10:00:00Z")));
        assertThat(issued).singleElement().satisfies(n -> {
            assertThat(n.recipient()).isEqualTo(8L);
            assertThat(n.kind()).isEqualTo("LETTER_ISSUED");
            assertThat(n.title()).isEqualTo("Your letter is ready");
            assertThat(n.body()).contains("employment confirmation letter").doesNotContain(docId);
            assertThat(n.path()).isEqualTo("/letters");
            assertThat(n.dedupe()).isEqualTo("letter.issued:" + id);
        });
        assertThatThrownBy(() -> InboxConsumer.notices(
                        "document.letter.issued", payload(Map.of("status", "DRAFT_READY", "documentId", docId))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> InboxConsumer.notices("document.letter.issued", payload(Map.of("status", "ISSUED"))))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void contradictoryOrUnknownValuesAreRejected() {
        assertThatThrownBy(() -> InboxConsumer.notices(
                        "letter.reviewed", payload(Map.of("outcome", "APPROVED", "status", "REJECTED"))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> InboxConsumer.notices(
                        "letter.requested",
                        payload(Map.of("status", "REQUESTED", "letterType", "NOPE", "reviewerIds", List.of(7)))))
                .isInstanceOf(IllegalArgumentException.class);
        // Cancellations are not bound to the inbox: no notice.
        assertThat(InboxConsumer.notices("letter.cancelled", payload(Map.of("status", "CANCELLED"))))
                .isNull();
    }
}
