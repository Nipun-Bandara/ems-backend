package com.ems.document_service;

import com.ems.document_service.document.DocumentService;
import com.ems.document_service.document.DocumentService.Category;
import com.ems.document_service.document.DocumentService.NewDocument;
import com.ems.document_service.employee.EmployeeProjection;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.testcontainers.postgresql.PostgreSQLContainer;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;

/**
 * Opt-in, disposable real backend (PostgreSQL + MinIO, messaging off) for browser checks. Never
 * uses a development database. Users: 7 = HR, 8 = owner, 9 = another employee.
 */
@EnabledIfEnvironmentVariable(named = "DOCUMENT_BROWSER_FIXTURE", matches = "true")
class DocumentBrowserFixtureTest {
    @Test
    void serve() throws Exception {
        try (var minio = new org.testcontainers.containers.GenericContainer<>(
                                "dappros/minio:RELEASE.2025-09-07T16-13-09Z@sha256:624bad2fe79a8613aa3c5c9b765ebcab365080b8445cf1b05c357cc7753725f0")
                        .withEnv("MINIO_ROOT_USER", "ems_minio")
                        .withEnv("MINIO_ROOT_PASSWORD", "ems_local_dev")
                        .withCommand("server", "/data")
                        .withExposedPorts(9000)
                        .waitingFor(org.testcontainers.containers.wait.strategy.Wait.forHttp("/minio/health/ready")
                                .forPort(9000));
                var db = new PostgreSQLContainer("postgres:17").withDatabaseName("document_browser_fixture")) {
            minio.start();
            db.start();
            try (var ctx = new SpringApplication(DocumentServiceApplication.class)
                    .run(
                            "--spring.profiles.active=test",
                            "--spring.config.import=",
                            "--server.port=0",
                            "--ems.messaging.enabled=false",
                            "--management.health.rabbit.enabled=false",
                            "--ems.storage.enabled=true",
                            "--ems.storage.endpoint=http://127.0.0.1:" + minio.getMappedPort(9000),
                            "--ems.storage.public-endpoint=http://127.0.0.1:" + minio.getMappedPort(9000),
                            "--ems.storage.access-key=ems_minio",
                            "--ems.storage.secret-key=ems_local_dev",
                            "--ems.storage.path-style-access=true",
                            "--spring.datasource.url=" + db.getJdbcUrl(),
                            "--spring.datasource.username=" + db.getUsername(),
                            "--spring.datasource.password=" + db.getPassword())) {
                var employees = ctx.getBean(EmployeeProjection.class);
                var tx = ctx.getBean(org.springframework.transaction.support.TransactionTemplate.class);
                Instant at = Instant.now().minusSeconds(5);
                for (long user : new long[] {7, 8, 9}) {
                    tx.executeWithoutResult(s -> {
                        employees.lockAndCreate(user);
                        employees.identity(
                                user,
                                new EmployeeProjection.Identity("u" + user + "@test.local", "u" + user, true),
                                at);
                        employees.profile(
                                user,
                                new EmployeeProjection.Profile("User", "No" + user, 5L, LocalDate.of(2024, 2, 1), null),
                                at);
                    });
                }
                var s3 = ctx.getBean(S3Client.class);
                var documents = ctx.getBean(DocumentService.class);
                var ids = new StringBuilder();
                Object[][] seeds = {
                    {8L, Category.EMPLOYMENT_LETTER, "Offer letter", "offer-letter.pdf"},
                    {8L, Category.CONTRACT, "Employment contract 2026", "contract-2026.pdf"},
                    {8L, Category.PAYSLIP, "Payslip November 2026", "payslip-2026-11.pdf"},
                    {9L, Category.CERTIFICATE, "Someone else's certificate", "certificate.pdf"},
                };
                for (Object[] seed : seeds) {
                    long owner = (Long) seed[0];
                    String file = (String) seed[3];
                    String key = DocumentService.objectKeyFor(owner, UUID.randomUUID(), file);
                    s3.putObject(
                            r -> r.bucket(DocumentService.BUCKET).key(key).contentType("application/pdf"),
                            RequestBody.fromString(minimalPdf((String) seed[2])));
                    var d = documents.register(
                            new NewDocument(owner, (Category) seed[1], (String) seed[2], file, "application/pdf", key),
                            7);
                    ids.append(owner).append(' ').append(d.id()).append('\n');
                }
                // The payslip is archived so the UI shows that status.
                var payslip = documents.mine(8, 0, 20, Category.PAYSLIP).items().getFirst();
                documents.setStatus(
                        new DocumentService.Actor(7, true, false),
                        payslip.id(),
                        DocumentService.Status.ARCHIVED,
                        payslip.version(),
                        "Superseded by corrected payslip");
                Path directory = Path.of("target/browser-fixture");
                Files.createDirectories(directory);
                Files.deleteIfExists(directory.resolve("stop"));
                Files.writeString(directory.resolve("ids"), ids.toString());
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

    private static String minimalPdf(String text) {
        return "%PDF-1.4\n1 0 obj<</Type/Catalog/Pages 2 0 R>>endobj\n"
                + "2 0 obj<</Type/Pages/Kids[3 0 R]/Count 1>>endobj\n"
                + "3 0 obj<</Type/Page/Parent 2 0 R/MediaBox[0 0 300 100]/Contents 4 0 R"
                + "/Resources<</Font<</F1 5 0 R>>>>>>endobj\n"
                + "4 0 obj<</Length " + (30 + text.length()) + ">>stream\nBT /F1 14 Tf 20 50 Td (" + text
                + ") Tj ET\nendstream endobj\n5 0 obj<</Type/Font/Subtype/Type1/BaseFont/Helvetica>>endobj\n"
                + "trailer<</Root 1 0 R>>\n%%EOF\n";
    }
}
