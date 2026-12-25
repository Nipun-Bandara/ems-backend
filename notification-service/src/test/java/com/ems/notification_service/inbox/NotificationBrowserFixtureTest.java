package com.ems.notification_service.inbox;

import com.ems.common.event.EventEnvelope;
import com.ems.notification_service.NotificationServiceApplication;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Opt-in, disposable backend for notification-centre browser checks. Never uses shared data.
 * Seeds notices for users 8 and 9 and, on a {@code approve} file in target/browser-fixture,
 * delivers a leave approval for user 8 twice (the second as a replay under a new event id).
 */
@EnabledIfEnvironmentVariable(named = "NOTIFICATION_BROWSER_FIXTURE", matches = "true")
class NotificationBrowserFixtureTest {
    @Test
    void serve() throws Exception {
        try (var db = new PostgreSQLContainer("postgres:17").withDatabaseName("notification_browser_fixture")) {
            db.start();
            try (var ctx = new SpringApplication(NotificationServiceApplication.class)
                    .run(
                            "--spring.profiles.active=test",
                            "--spring.config.import=",
                            "--server.port=0",
                            "--ems.messaging.enabled=false",
                            "--management.health.mail.enabled=false",
                            "--management.health.rabbit.enabled=false",
                            "--spring.datasource.url=" + db.getJdbcUrl(),
                            "--spring.datasource.username=" + db.getUsername(),
                            "--spring.datasource.password=" + db.getPassword())) {
                var consumer = ctx.getBean(InboxConsumer.class);
                var json = ctx.getBean(JsonMapper.class);
                java.util.function.BiConsumer<String, Object> deliver = (type, payload) ->
                        consumer.accept(EventEnvelope.of(type, (JsonNode) json.valueToTree(payload)));
                for (int i = 0; i < 22; i++)
                    deliver.accept(
                            "claim.submitted",
                            Map.of(
                                    "id",
                                    UUID.randomUUID(),
                                    "employeeId",
                                    9,
                                    "currency",
                                    "LKR",
                                    "total",
                                    100 + i + ".00",
                                    "status",
                                    "SUBMITTED",
                                    "version",
                                    1,
                                    "reviewerIds",
                                    List.of(7)));
                deliver.accept(
                        "timesheet.decided",
                        Map.of(
                                "decisionId",
                                UUID.randomUUID(),
                                "sheetId",
                                UUID.randomUUID(),
                                "employeeId",
                                8,
                                "weekStart",
                                "2026-12-21",
                                "outcome",
                                "REJECTED",
                                "version",
                                2));
                deliver.accept(
                        "event.cancellation-notice",
                        Map.of(
                                "eventId",
                                UUID.randomUUID(),
                                "recipientUserId",
                                9,
                                "status",
                                "CANCELLED",
                                "title",
                                "Town hall"));
                Path directory = Path.of("target/browser-fixture");
                Files.createDirectories(directory);
                for (String f : List.of("stop", "approve")) Files.deleteIfExists(directory.resolve(f));
                Files.writeString(
                        directory.resolve("port"),
                        Integer.toString(((WebServerApplicationContext) ctx)
                                .getWebServer()
                                .getPort()));
                UUID request = UUID.randomUUID();
                long deadline = System.nanoTime() + Duration.ofMinutes(40).toNanos();
                while (!Files.exists(directory.resolve("stop")) && System.nanoTime() < deadline) {
                    if (Files.deleteIfExists(directory.resolve("approve"))) {
                        var r = new LinkedHashMap<String, Object>(Map.of(
                                "id",
                                request,
                                "employeeId",
                                8,
                                "approverId",
                                7,
                                "startDate",
                                "2027-01-04",
                                "endDate",
                                "2027-01-05",
                                "status",
                                "APPROVED",
                                "version",
                                3));
                        var payload = Map.of(
                                "workflowId",
                                UUID.randomUUID(),
                                "requestId",
                                request,
                                "employeeId",
                                8,
                                "startDate",
                                "2027-01-04",
                                "endDate",
                                "2027-01-05",
                                "request",
                                r);
                        deliver.accept("leave.approved", payload);
                        deliver.accept("leave.approved", payload); // replay under a new event id
                    }
                    Thread.sleep(500);
                }
            }
        }
    }
}
