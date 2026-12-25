package com.ems.recruitment_service;

import java.nio.file.*;
import java.time.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** Opt-in, disposable backend plus object storage for referral browser checks. Never uses shared data. */
@EnabledIfEnvironmentVariable(named = "REFERRAL_BROWSER_FIXTURE", matches = "true")
class ReferralBrowserFixtureTest {
    @Test
    void serve() throws Exception {
        try (var db = new PostgreSQLContainer("postgres:17").withDatabaseName("referral_browser_fixture");
                var minio = new GenericContainer<>("minio/minio:latest")
                        .withEnv("MINIO_ROOT_USER", "ems_minio")
                        .withEnv("MINIO_ROOT_PASSWORD", "ems_local_dev")
                        .withEnv("MINIO_API_CORS_ALLOW_ORIGIN", "*")
                        .withCommand("server", "/data")
                        .withExposedPorts(9000)
                        .waitingFor(Wait.forHttp("/minio/health/ready").forPort(9000))) {
            db.start();
            minio.start();
            String endpoint = "http://localhost:" + minio.getMappedPort(9000);
            try (var ctx = new SpringApplication(RecruitmentServiceApplication.class)
                    .run(
                            "--spring.profiles.active=test",
                            "--spring.config.import=",
                            "--server.port=0",
                            "--ems.messaging.enabled=false",
                            "--ems.storage.enabled=true",
                            "--ems.storage.endpoint=" + endpoint,
                            "--ems.storage.public-endpoint=" + endpoint,
                            "--ems.storage.access-key=ems_minio",
                            "--ems.storage.secret-key=ems_local_dev",
                            "--ems.storage.path-style-access=true",
                            "--spring.datasource.url=" + db.getJdbcUrl(),
                            "--spring.datasource.username=" + db.getUsername(),
                            "--spring.datasource.password=" + db.getPassword())) {
                ctx.getBean(DepartmentProjection.class).upsert(10, "Engineering", Instant.now());
                var referrers = ctx.getBean(ReferrerProjection.class);
                for (long user : new long[] {7, 8, 9}) referrers.upsert(user, true, Instant.now());
                var vacancies = ctx.getBean(VacancyService.class);
                var draft = vacancies.create(
                        7,
                        new Models.VacancyInput(
                                null,
                                "Platform engineer",
                                "Run the platform",
                                10L,
                                "Colombo",
                                Models.EmploymentType.FULL_TIME,
                                1,
                                LocalDate.now().plusDays(30)));
                vacancies.open(7, draft.id(), 0);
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
