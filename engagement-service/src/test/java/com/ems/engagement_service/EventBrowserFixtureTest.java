package com.ems.engagement_service;

import java.nio.file.*;
import java.time.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** Opt-in, disposable backend for event browser checks. Never uses shared data. */
@EnabledIfEnvironmentVariable(named = "EVENT_BROWSER_FIXTURE", matches = "true")
class EventBrowserFixtureTest {
    @Test
    void serve() throws Exception {
        try (var db = new PostgreSQLContainer("postgres:17").withDatabaseName("event_browser_fixture")) {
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
                var events = ctx.getBean(EventService.class);
                // 18:00–21:00 Colombo time, a week from now.
                var day = LocalDate.now(ZoneId.of("Asia/Colombo")).plusDays(7);
                var start = day.atTime(18, 0).atZone(ZoneId.of("Asia/Colombo")).toInstant();
                events.create(
                        7,
                        new Models.EventInput(
                                "Year-end party",
                                "Dinner, music and a quiz.\nBring a friend from another team.",
                                start,
                                start.plus(Duration.ofHours(3)),
                                "Rooftop",
                                30,
                                "People team"));
                events.create(
                        7,
                        new Models.EventInput(
                                "Leadership lunch",
                                "",
                                start.plus(Duration.ofDays(2)),
                                start.plus(Duration.ofDays(2)).plus(Duration.ofHours(1)),
                                "Board room",
                                1,
                                "CEO office"));
                events.create(
                        7,
                        new Models.EventInput(
                                "Town hall",
                                "Quarterly update.",
                                start.plus(Duration.ofDays(10)),
                                start.plus(Duration.ofDays(10)).plus(Duration.ofHours(1)),
                                "Auditorium",
                                null,
                                "Executive team"));
                Path directory = Path.of("target/browser-fixture");
                Files.createDirectories(directory);
                Files.deleteIfExists(directory.resolve("stop"));
                Files.writeString(
                        directory.resolve("port"),
                        Integer.toString(((WebServerApplicationContext) ctx)
                                .getWebServer()
                                .getPort()));
                long deadline = System.nanoTime() + Duration.ofMinutes(40).toNanos();
                while (!Files.exists(directory.resolve("stop")) && System.nanoTime() < deadline) Thread.sleep(500);
            }
        }
    }
}
