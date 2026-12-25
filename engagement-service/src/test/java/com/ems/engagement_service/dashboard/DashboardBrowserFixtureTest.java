package com.ems.engagement_service.dashboard;

import static com.ems.engagement_service.dashboard.DashboardIntegrationTest.*;

import com.ems.common.event.EventEnvelope;
import com.ems.engagement_service.EngagementServiceApplication;
import java.nio.file.*;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.json.JsonMapper;

/**
 * Opt-in, disposable backend for dashboard browser checks. Never uses shared data. Seeds
 * history for users 8 (employee) and 9 through the snapshot path, leaves recruitment
 * uninitialized, and reacts to control files in target/browser-fixture: {@code approve}
 * (finalize user 8's in-progress leave), {@code stale-claim}, {@code fresh-claim}, {@code stop}.
 */
@EnabledIfEnvironmentVariable(named = "DASHBOARD_BROWSER_FIXTURE", matches = "true")
class DashboardBrowserFixtureTest {
    static final long EMP = 8, EMP2 = 9, HR_USER = 7;

    @Test
    void serve() throws Exception {
        try (var db = new PostgreSQLContainer("postgres:17").withDatabaseName("dashboard_browser_fixture")) {
            db.start();
            try (var ctx = new SpringApplication(EngagementServiceApplication.class)
                    .run(
                            "--spring.profiles.active=test",
                            "--spring.config.import=",
                            "--server.port=0",
                            "--ems.messaging.enabled=false",
                            "--spring.datasource.url=" + db.getJdbcUrl(),
                            "--spring.datasource.username=" + db.getUsername(),
                            "--spring.datasource.password=" + db.getPassword())) {
                var fixture = new Fixture(ctx);
                fixture.seed();
                Path directory = Path.of("target/browser-fixture");
                Files.createDirectories(directory);
                for (String f : List.of("stop", "approve", "stale-claim", "fresh-claim"))
                    Files.deleteIfExists(directory.resolve(f));
                Files.writeString(
                        directory.resolve("port"),
                        Integer.toString(((WebServerApplicationContext) ctx)
                                .getWebServer()
                                .getPort()));
                long deadline = System.nanoTime() + Duration.ofMinutes(40).toNanos();
                while (!Files.exists(directory.resolve("stop")) && System.nanoTime() < deadline) {
                    if (Files.deleteIfExists(directory.resolve("approve"))) fixture.approve();
                    if (Files.deleteIfExists(directory.resolve("stale-claim"))) fixture.heard("claim", 15);
                    if (Files.deleteIfExists(directory.resolve("fresh-claim"))) fixture.heard("claim", 0);
                    // Producers that are "running" keep beating.
                    for (String s : List.of("leave", "timesheet")) fixture.beat(s);
                    if (!fixture.claimStopped) fixture.beat("claim");
                    Thread.sleep(500);
                }
            }
        }
    }

    static final class Fixture {
        final DashboardProjector projector;
        final DashboardRebuilds rebuilds;
        final JdbcTemplate jdbc;
        final JsonMapper json;
        final UUID leaveRequest = UUID.randomUUID();
        boolean claimStopped;

        Fixture(ConfigurableApplicationContext ctx) {
            projector = ctx.getBean(DashboardProjector.class);
            rebuilds = ctx.getBean(DashboardRebuilds.class);
            jdbc = ctx.getBean(JdbcTemplate.class);
            json = ctx.getBean(JsonMapper.class);
        }

        void deliver(String type, Object payload) {
            projector.apply(
                    new EventEnvelope<>(UUID.randomUUID(), type, Instant.now(), null, json.valueToTree(payload)));
        }

        void beat(String source) {
            projector.heartbeat(new EventEnvelope<>(
                    UUID.randomUUID(),
                    "dashboard.heartbeat",
                    Instant.now(),
                    null,
                    json.valueToTree(Map.of("source", source))));
        }

        void heard(String source, int minutesAgo) {
            claimStopped = minutesAgo > 0;
            jdbc.update(
                    "UPDATE dashboard_source SET last_heard_at=? WHERE source=?",
                    java.sql.Timestamp.from(Instant.now().minus(minutesAgo, ChronoUnit.MINUTES)),
                    source);
        }

        void page(UUID rebuild, String source, List<Map<String, Object>> items) {
            var p = new LinkedHashMap<String, Object>();
            p.put("rebuildId", rebuild);
            p.put("source", source);
            p.put("items", items);
            p.put("cursor", null);
            p.put("sent", items.size());
            p.put("total", items.size());
            p.put("done", true);
            deliver("dashboard.snapshot", p);
        }

        void seed() {
            var rebuild = rebuilds.request(0, List.of("leave", "timesheet", "claim"), "MANUAL");
            page(
                    rebuild.id(),
                    "leave",
                    List.of(
                            Map.of(
                                    "kind",
                                    "leave.balance",
                                    "data",
                                    balance(UUID.randomUUID(), EMP, "Annual", "11.50", 2)),
                            Map.of("kind", "leave.balance", "data", balance(UUID.randomUUID(), EMP, "Sick", "7.00", 0)),
                            Map.of(
                                    "kind",
                                    "leave.balance",
                                    "data",
                                    balance(UUID.randomUUID(), EMP2, "Annual", "14.00", 0)),
                            Map.of(
                                    "kind",
                                    "leave.request",
                                    "data",
                                    request(UUID.randomUUID(), EMP, HR_USER, "PENDING", 0, 20)),
                            Map.of(
                                    "kind",
                                    "leave.request",
                                    "data",
                                    request(leaveRequest, EMP, HR_USER, "APPROVAL_IN_PROGRESS", 1, 6)),
                            Map.of(
                                    "kind",
                                    "leave.request",
                                    "data",
                                    request(UUID.randomUUID(), EMP2, HR_USER, "PENDING", 0, 9))));
            page(
                    rebuild.id(),
                    "timesheet",
                    List.of(
                            Map.of(
                                    "kind",
                                    "timesheet",
                                    "data",
                                    sheet(UUID.randomUUID(), EMP, "SUBMITTED", 1, List.of(HR_USER))),
                            Map.of(
                                    "kind",
                                    "timesheet",
                                    "data",
                                    sheet(UUID.randomUUID(), EMP, "REJECTED", 2, List.of()))));
            page(
                    rebuild.id(),
                    "claim",
                    List.of(
                            Map.of(
                                    "kind",
                                    "claim",
                                    "data",
                                    claim(UUID.randomUUID(), EMP, "SUBMITTED", "4500.00", 1, List.of(HR_USER))),
                            Map.of(
                                    "kind",
                                    "claim",
                                    "data",
                                    claim(UUID.randomUUID(), EMP2, "SUBMITTED", "300.00", 1, List.of(HR_USER)))));
            for (String s : List.of("leave", "timesheet", "claim")) beat(s);
            Instant starts = Instant.now().plus(3, ChronoUnit.DAYS).truncatedTo(ChronoUnit.HOURS);
            UUID event = UUID.randomUUID();
            jdbc.update(
                    "INSERT INTO company_event(id,title,description,starts_at,ends_at,location,organizer,status,attending,"
                            + "version,created_by,created_at,updated_at) VALUES (?,?,'',?,?,'Main hall','HR','PUBLISHED',1,0,?,now(),now())",
                    event,
                    "Year-end town hall",
                    java.sql.Timestamp.from(starts),
                    java.sql.Timestamp.from(starts.plus(1, ChronoUnit.HOURS)),
                    HR_USER);
            jdbc.update(
                    "INSERT INTO event_rsvp(event_id,user_id,status,created_at,updated_at) VALUES (?,?,'GOING',now(),now())",
                    event,
                    EMP);
            jdbc.update(
                    "INSERT INTO goal(id,owner_user_id,title,progress,status,created_at,updated_at) VALUES (?,?,?,40,'ACTIVE',now(),now())",
                    UUID.randomUUID(),
                    EMP,
                    "Finish certification");
            jdbc.update(
                    "INSERT INTO todo(id,owner_user_id,title,due_date,created_at,updated_at) VALUES (?,?,?,current_date,now(),now())",
                    UUID.randomUUID(),
                    EMP,
                    "Submit expense receipts");
        }

        void approve() {
            deliver(
                    "leave.approved",
                    Map.of(
                            "requestId",
                            leaveRequest,
                            "employeeId",
                            EMP,
                            "request",
                            request(leaveRequest, EMP, HR_USER, "APPROVED", 2, 6)));
        }
    }
}
