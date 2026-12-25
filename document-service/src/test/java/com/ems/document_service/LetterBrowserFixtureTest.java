package com.ems.document_service;

import com.ems.document_service.employee.EmployeeProjection;
import com.ems.document_service.letter.LetterService;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Opt-in, disposable backend (PostgreSQL only; storage and messaging off) for letter browser
 * checks. Users: 7 = HR (reviewer), 8 = employee with a complete record, 9 = employee whose
 * profile never arrived (join date and name missing).
 */
@EnabledIfEnvironmentVariable(named = "LETTER_BROWSER_FIXTURE", matches = "true")
class LetterBrowserFixtureTest {
    @Test
    void serve() throws Exception {
        try (var db = new PostgreSQLContainer("postgres:17").withDatabaseName("letter_browser_fixture")) {
            db.start();
            try (var ctx = new SpringApplication(DocumentServiceApplication.class)
                    .run(
                            "--spring.profiles.active=test",
                            "--spring.config.import=",
                            "--server.port=0",
                            "--ems.messaging.enabled=false",
                            "--ems.storage.enabled=false",
                            "--management.health.rabbit.enabled=false",
                            "--spring.datasource.url=" + db.getJdbcUrl(),
                            "--spring.datasource.username=" + db.getUsername(),
                            "--spring.datasource.password=" + db.getPassword())) {
                var employees = ctx.getBean(EmployeeProjection.class);
                var tx = ctx.getBean(TransactionTemplate.class);
                Instant at = Instant.now().minusSeconds(3600);
                tx.executeWithoutResult(s -> {
                    for (long user : new long[] {7, 8, 9}) {
                        employees.lockAndCreate(user);
                        employees.identity(
                                user,
                                new EmployeeProjection.Identity("u" + user + "@test.local", "u" + user, true),
                                at);
                    }
                    employees.profile(
                            7,
                            new EmployeeProjection.Profile("Hiruni", "Fernando", 2L, LocalDate.of(2019, 6, 1), null),
                            at);
                    employees.profile(
                            8,
                            new EmployeeProjection.Profile("Nimal", "Perera", 5L, LocalDate.of(2021, 3, 15), 7L),
                            at);
                });
                ctx.getBean(LetterService.class).reviewer(7, true, at);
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
