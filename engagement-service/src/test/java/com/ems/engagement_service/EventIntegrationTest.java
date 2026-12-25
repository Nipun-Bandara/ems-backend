package com.ems.engagement_service;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.*;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.web.server.ResponseStatusException;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(properties = {"ems.messaging.enabled=false", "spring.config.import="})
@ActiveProfiles("test")
@AutoConfigureMockMvc
@Testcontainers
class EventIntegrationTest {
    @Container
    static final PostgreSQLContainer DB = new PostgreSQLContainer("postgres:17").withDatabaseName("events_test");

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry p) {
        p.add("spring.datasource.url", DB::getJdbcUrl);
        p.add("spring.datasource.username", DB::getUsername);
        p.add("spring.datasource.password", DB::getPassword);
    }

    static final long HR = 7, ANN = 101, BEN = 102, CAT = 103, DAN = 104;

    @Autowired
    MockMvc mvc;

    @Autowired
    JsonMapper json;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    EventService events;

    @BeforeEach
    void clean() {
        jdbc.execute("TRUNCATE event_history, event_rsvp, company_event, outbox_event");
    }

    private ResultActions call(MockHttpServletRequestBuilder request, long user, String role, Object body)
            throws Exception {
        request.header("X-User-Id", String.valueOf(user)).header("X-User-Roles", role);
        if (body != null)
            request.contentType(MediaType.APPLICATION_JSON)
                    .content(body instanceof String text ? text : json.writeValueAsString(body));
        return mvc.perform(request);
    }

    private JsonNode read(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsString());
    }

    private static Instant inDays(int days) {
        return Instant.now().plus(days, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
    }

    private Map<String, Object> input(String title, Instant start, Instant end, Integer capacity) {
        var body = new LinkedHashMap<String, Object>();
        body.put("title", title);
        body.put("description", "Food, music\nand a quiz");
        body.put("startsAt", start.toString());
        body.put("endsAt", end.toString());
        body.put("location", "Rooftop");
        body.put("capacity", capacity);
        body.put("organizer", "People team");
        return body;
    }

    private String create(String title, int day, Integer capacity) throws Exception {
        return read(call(
                                post("/api/engagement/events"),
                                HR,
                                "HR_MANAGER",
                                input(title, inDays(day), inDays(day).plus(3, ChronoUnit.HOURS), capacity))
                        .andExpect(status().isCreated()))
                .get("id")
                .asString();
    }

    private ResultActions rsvp(String id, long user, boolean going) throws Exception {
        var path = "/api/engagement/events/" + id + "/rsvp";
        return call(going ? post(path) : delete(path), user, "EMPLOYEE", null);
    }

    private List<String> outboxTypes() {
        return jdbc.queryForList("SELECT type FROM outbox_event ORDER BY created_at, type", String.class);
    }

    @Test
    void employeesBrowseRsvpAndWithdrawIdempotently() throws Exception {
        String id = create("Year-end party", 10, 2);
        call(get("/api/engagement/events"), ANN, "EMPLOYEE", null)
                .andExpect(jsonPath("$.items[0].id").value(id))
                .andExpect(jsonPath("$.items[0].remaining").value(2))
                .andExpect(jsonPath("$.items[0].rsvpOpen").value(true))
                .andExpect(jsonPath("$.items[0].myRsvp").doesNotExist());

        for (int retry = 0; retry < 3; retry++)
            rsvp(id, ANN, true)
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("GOING"))
                    .andExpect(jsonPath("$.attending").value(1))
                    .andExpect(jsonPath("$.remaining").value(1));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM event_rsvp", Integer.class))
                .isOne();
        call(get("/api/engagement/events/" + id), ANN, "EMPLOYEE", null)
                .andExpect(jsonPath("$.myRsvp").value("GOING"))
                .andExpect(jsonPath("$.attending").value(1));
        call(get("/api/engagement/events/" + id), BEN, "EMPLOYEE", null)
                .andExpect(jsonPath("$.myRsvp").doesNotExist())
                .andExpect(jsonPath("$.remaining").value(1));

        for (int retry = 0; retry < 3; retry++)
            rsvp(id, ANN, false)
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("WITHDRAWN"))
                    .andExpect(jsonPath("$.attending").value(0));
        // Never answered: withdrawing is a harmless no-op.
        rsvp(id, BEN, false)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").doesNotExist());
        rsvp(id, ANN, true).andExpect(jsonPath("$.status").value("GOING"));
        call(get("/api/engagement/events/" + id + "/rsvp"), ANN, "EMPLOYEE", null)
                .andExpect(jsonPath("$.status").value("GOING"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM event_rsvp", Integer.class))
                .isOne();
        // Retries emit nothing: one event per real change.
        assertThat(outboxTypes())
                .containsExactly(
                        "event.created", "event.rsvp-confirmed", "event.rsvp-withdrawn", "event.rsvp-confirmed");

        // Attendee identities are for HR only; employees see counts.
        call(get("/api/engagement/admin/events/" + id + "/attendees"), BEN, "EMPLOYEE", null)
                .andExpect(status().isForbidden());
        call(get("/api/engagement/admin/events/" + id + "/attendees"), HR, "HR_MANAGER", null)
                .andExpect(jsonPath("$.attending").value(1))
                .andExpect(jsonPath("$.items[0].userId").value(ANN));
        String detail = call(get("/api/engagement/events/" + id), BEN, "EMPLOYEE", null)
                .andReturn()
                .getResponse()
                .getContentAsString();
        assertThat(detail).doesNotContain(String.valueOf(ANN));
        call(get("/api/engagement/events/" + UUID.randomUUID()), BEN, "EMPLOYEE", null)
                .andExpect(status().isNotFound());
        rsvp(UUID.randomUUID().toString(), BEN, true).andExpect(status().isNotFound());
    }

    @Test
    void concurrentRsvpsForTheLastPlaceAllowExactlyOne() throws Exception {
        var pool = Executors.newFixedThreadPool(8);
        try {
            for (int round = 0; round < 5; round++) {
                UUID id = UUID.fromString(create("Workshop " + round, 5, 2));
                events.attend(ANN, id); // One place left.
                var start = new CountDownLatch(1);
                var attempts = new ArrayList<Future<Models.Rsvp>>();
                for (long user = 200; user < 208; user++) {
                    long who = user;
                    attempts.add(pool.submit(() -> {
                        start.await();
                        return events.attend(who, id);
                    }));
                }
                start.countDown();
                int won = 0, full = 0;
                for (var attempt : attempts) {
                    try {
                        attempt.get(30, TimeUnit.SECONDS);
                        won++;
                    } catch (ExecutionException failure) {
                        assertThat(failure.getCause())
                                .isInstanceOf(ResponseStatusException.class)
                                .hasMessageContaining("full");
                        full++;
                    }
                }
                assertThat(won).isOne();
                assertThat(full).isEqualTo(7);
                assertThat(jdbc.queryForObject("SELECT attending FROM company_event WHERE id=?", Integer.class, id))
                        .isEqualTo(2);
                assertThat(jdbc.queryForObject(
                                "SELECT count(*) FROM event_rsvp WHERE event_id=? AND status='GOING'",
                                Integer.class,
                                id))
                        .isEqualTo(2);
            }
        } finally {
            pool.shutdownNow();
        }
        // Once full, a withdrawal frees the place again.
        String id = create("Small", 6, 1);
        rsvp(id, ANN, true).andExpect(status().isOk());
        rsvp(id, BEN, true)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value("This event is full"));
        call(get("/api/engagement/events/" + id), BEN, "EMPLOYEE", null)
                .andExpect(jsonPath("$.remaining").value(0))
                .andExpect(jsonPath("$.rsvpOpen").value(false));
        rsvp(id, ANN, false).andExpect(status().isOk());
        rsvp(id, BEN, true).andExpect(status().isOk());
    }

    @Test
    void cancellingFreezesRsvpsKeepsHistoryAndTargetsEachAttendee() throws Exception {
        String id = create("Offsite", 20, null);
        for (long user : new long[] {ANN, BEN, CAT, DAN}) rsvp(id, user, true).andExpect(status().isOk());
        rsvp(id, DAN, false).andExpect(status().isOk());
        var edit = new LinkedHashMap<>(
                input("Offsite (updated)", inDays(21), inDays(21).plus(4, ChronoUnit.HOURS), null));
        edit.put("version", 0);
        call(put("/api/engagement/events/" + id), HR, "HR_MANAGER", edit)
                .andExpect(jsonPath("$.version").value(1))
                .andExpect(jsonPath("$.attending").value(3));

        call(post("/api/engagement/events/" + id + "/cancel"), ANN, "EMPLOYEE", Map.of("version", 1, "reason", "x"))
                .andExpect(status().isForbidden());
        call(post("/api/engagement/events/" + id + "/cancel"), HR, "HR_MANAGER", Map.of("version", 1, "reason", " "))
                .andExpect(status().isBadRequest());
        call(post("/api/engagement/events/" + id + "/cancel"), HR, "HR_MANAGER", Map.of("version", 0, "reason", "x"))
                .andExpect(status().isConflict());
        call(
                        post("/api/engagement/events/" + id + "/cancel"),
                        HR,
                        "HR_MANAGER",
                        Map.of("version", 1, "reason", "Venue unavailable"))
                .andExpect(jsonPath("$.status").value("CANCELLED"))
                .andExpect(jsonPath("$.rsvpOpen").value(false))
                .andExpect(jsonPath("$.cancellationReason").value("Venue unavailable"));

        rsvp(id, DAN, true)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value("This event was cancelled"));
        rsvp(id, ANN, false).andExpect(status().isConflict());
        rsvp(id, ANN, true).andExpect(status().isConflict());
        // Frozen as it was: Ann is still recorded as going.
        call(get("/api/engagement/events/" + id + "/rsvp"), ANN, "EMPLOYEE", null)
                .andExpect(jsonPath("$.status").value("GOING"));
        call(
                        post("/api/engagement/events/" + id + "/cancel"),
                        HR,
                        "HR_MANAGER",
                        Map.of("version", 2, "reason", "again"))
                .andExpect(status().isConflict());
        edit.put("version", 2);
        call(put("/api/engagement/events/" + id), HR, "HR_MANAGER", edit).andExpect(status().isConflict());

        call(get("/api/engagement/admin/events/" + id + "/history"), HR, "HR_MANAGER", null)
                .andExpect(jsonPath("$[*].action")
                        .value(org.hamcrest.Matchers.contains("CREATED", "UPDATED", "CANCELLED")))
                .andExpect(jsonPath("$[2].reason").value("Venue unavailable"))
                .andExpect(jsonPath("$[2].actorUserId").value(HR));
        call(get("/api/engagement/admin/events/" + id + "/history"), ANN, "EMPLOYEE", null)
                .andExpect(status().isForbidden());

        var cancelled = jdbc.queryForObject(
                "SELECT payload::text FROM outbox_event WHERE type='event.cancelled'", String.class);
        assertThat(cancelled).contains(id, "Venue unavailable", "Asia/Colombo");
        // The broadcast names no people: only the event's own fields.
        var keys = new TreeSet<String>();
        json.readTree(cancelled).propertyNames().forEach(keys::add);
        assertThat(keys)
                .containsExactlyInAnyOrder(
                        "eventId",
                        "title",
                        "startsAt",
                        "endsAt",
                        "location",
                        "capacity",
                        "status",
                        "version",
                        "timezone",
                        "reason");
        var notices = jdbc.queryForList(
                "SELECT payload FROM outbox_event WHERE type='event.cancellation-notice'", String.class);
        assertThat(notices).hasSize(3);
        var recipients = new HashSet<Long>();
        for (String notice : notices) {
            var payload = json.readTree(notice);
            recipients.add(payload.path("recipientUserId").asLong());
            assertThat(payload.path("eventId").asString()).isEqualTo(id);
            assertThat(notice).doesNotContain("description");
        }
        // Current attendees only: Dan withdrew before the cancellation.
        assertThat(recipients).containsExactlyInAnyOrder(ANN, BEN, CAT);
    }

    @Test
    void validatesScheduleAndCapacity() throws Exception {
        Instant start = inDays(3);
        call(post("/api/engagement/events"), ANN, "EMPLOYEE", input("x", start, start.plusSeconds(60), null))
                .andExpect(status().isForbidden());
        call(post("/api/engagement/events"), HR, "HR_MANAGER", input("x", start, start, null))
                .andExpect(status().isBadRequest());
        call(post("/api/engagement/events"), HR, "HR_MANAGER", input("x", start, start.minusSeconds(60), null))
                .andExpect(status().isBadRequest());
        call(post("/api/engagement/events"), HR, "HR_MANAGER", input("x", inDays(-1), inDays(1), null))
                .andExpect(status().isBadRequest());
        call(post("/api/engagement/events"), HR, "HR_MANAGER", input("x", start, start.plus(15, ChronoUnit.DAYS), null))
                .andExpect(status().isBadRequest());
        call(post("/api/engagement/events"), HR, "HR_MANAGER", input("x", start, start.plusSeconds(60), 0))
                .andExpect(status().isBadRequest());
        var bad = input("x", start, start.plusSeconds(60), null);
        bad.put("title", "bell\u0007");
        call(post("/api/engagement/events"), HR, "HR_MANAGER", bad).andExpect(status().isBadRequest());

        // An instant needs an offset; one with an offset is normalised to UTC.
        var local = input("x", start, start.plusSeconds(3600), null);
        local.put("startsAt", "2027-01-10T10:00:00");
        call(post("/api/engagement/events"), HR, "HR_MANAGER", local).andExpect(status().isBadRequest());
        int year = LocalDate.now(ZoneOffset.UTC).getYear() + 1;
        var offset = input("Offset", start, start.plusSeconds(3600), null);
        offset.put("startsAt", year + "-01-10T10:00:00+05:30");
        offset.put("endsAt", year + "-01-10T12:00:00+05:30");
        call(post("/api/engagement/events"), HR, "HR_MANAGER", offset)
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.startsAt").value(year + "-01-10T04:30:00Z"))
                .andExpect(jsonPath("$.endsAt").value(year + "-01-10T06:30:00Z"));

        String id = create("Capped", 4, 3);
        rsvp(id, ANN, true);
        rsvp(id, BEN, true);
        var shrink = new LinkedHashMap<>(input("Capped", inDays(4), inDays(4).plus(3, ChronoUnit.HOURS), 1));
        shrink.put("version", 0);
        call(put("/api/engagement/events/" + id), HR, "HR_MANAGER", shrink).andExpect(status().isConflict());
        shrink.put("capacity", 2);
        call(put("/api/engagement/events/" + id), HR, "HR_MANAGER", shrink)
                .andExpect(jsonPath("$.remaining").value(0));

        // Started events refuse RSVPs, withdrawals and edits.
        jdbc.update(
                "UPDATE company_event SET starts_at=now()-interval '1 hour', ends_at=now()+interval '1 hour' WHERE id=?::uuid",
                id);
        rsvp(id, CAT, true)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value("This event has already started"));
        rsvp(id, ANN, false).andExpect(status().isConflict());
        shrink.put("version", 1);
        call(put("/api/engagement/events/" + id), HR, "HR_MANAGER", shrink).andExpect(status().isConflict());
    }

    @Test
    void listsUpcomingByDefaultAndFiltersByWindowStatusAndPage() throws Exception {
        String past = create("Past", 2, null);
        jdbc.update(
                "UPDATE company_event SET starts_at=now()-interval '3 days', ends_at=now()-interval '2 days' WHERE id=?::uuid",
                past);
        String soon = create("Soon", 1, null);
        String later = create("Later", 30, null);
        String cancelled = create("Called off", 15, null);
        events.cancel(HR, UUID.fromString(cancelled), new Models.CancelInput(0L, "Weather"));

        call(get("/api/engagement/events"), ANN, "EMPLOYEE", null)
                .andExpect(jsonPath("$.items[*].id").value(org.hamcrest.Matchers.contains(soon, cancelled, later)));
        call(get("/api/engagement/events?status=PUBLISHED&limit=1"), ANN, "EMPLOYEE", null)
                .andExpect(jsonPath("$.items[*].id").value(org.hamcrest.Matchers.contains(soon)))
                .andExpect(jsonPath("$.hasNext").value(true))
                .andExpect(jsonPath("$.hasPrevious").value(false));
        call(get("/api/engagement/events?status=PUBLISHED&limit=1&page=1"), ANN, "EMPLOYEE", null)
                .andExpect(jsonPath("$.items[*].id").value(org.hamcrest.Matchers.contains(later)))
                .andExpect(jsonPath("$.hasNext").value(false))
                .andExpect(jsonPath("$.hasPrevious").value(true));
        // A window overlapping the past event (and nothing else).
        Instant from = Instant.now().minus(4, ChronoUnit.DAYS),
                to = Instant.now().minus(1, ChronoUnit.DAYS);
        call(get("/api/engagement/events?from=" + from + "&to=" + to), ANN, "EMPLOYEE", null)
                .andExpect(jsonPath("$.items[*].id").value(org.hamcrest.Matchers.contains(past)));
        call(get("/api/engagement/events?upcoming=false"), ANN, "EMPLOYEE", null)
                .andExpect(jsonPath("$.items.length()").value(4));
        call(get("/api/engagement/events?from=" + from), ANN, "EMPLOYEE", null).andExpect(status().isBadRequest());
        call(get("/api/engagement/events?from=" + to + "&to=" + from), ANN, "EMPLOYEE", null)
                .andExpect(status().isBadRequest());
        call(
                        get("/api/engagement/events?from=" + from + "&to=" + from.plus(367, ChronoUnit.DAYS)),
                        ANN,
                        "EMPLOYEE",
                        null)
                .andExpect(status().isBadRequest());
        call(get("/api/engagement/events?limit=101"), ANN, "EMPLOYEE", null).andExpect(status().isBadRequest());
        call(get("/api/engagement/events?status=DRAFT"), ANN, "EMPLOYEE", null).andExpect(status().isBadRequest());
        call(get("/api/engagement/events"), 0, "", null).andExpect(status().isOk());
        mvc.perform(get("/api/engagement/events")).andExpect(status().isUnauthorized());
    }
}
