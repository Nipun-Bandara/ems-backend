package com.ems.engagement_service;

import java.nio.file.*;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** Opt-in, disposable, empty backend for goals/todos browser checks. Never uses shared data. */
@EnabledIfEnvironmentVariable(named = "GOALS_BROWSER_FIXTURE", matches = "true")
class GoalsBrowserFixtureTest {
    @Test
    void serve() throws Exception {
        try (var db = new PostgreSQLContainer("postgres:17").withDatabaseName("goals_browser_fixture")) {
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
