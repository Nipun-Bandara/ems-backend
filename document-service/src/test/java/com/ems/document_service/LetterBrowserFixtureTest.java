package com.ems.document_service;

import com.ems.document_service.employee.EmployeeProjection;
import com.ems.document_service.letter.LetterService;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Opt-in, disposable backend (PostgreSQL and MinIO; messaging off) for letter browser checks. Users: 7 = HR (reviewer), 8 = employee with a complete record, 9 = employee whose
 * profile never arrived (join date and name missing).
 *
 * <p>With {@code LETTER_BROWSER_AI=true} the AI drafting adapter is on and pointed at a local
 * stub of the Messages API (no external call; first answer is slow, to show the job status).
 */
@EnabledIfEnvironmentVariable(named = "LETTER_BROWSER_FIXTURE", matches = "true")
class LetterBrowserFixtureTest {
    @Test
    void serve() throws Exception {
        try (var db = new PostgreSQLContainer("postgres:17").withDatabaseName("letter_browser_fixture");
                var minio = new GenericContainer<>(
                                "dappros/minio:RELEASE.2025-09-07T16-13-09Z@sha256:624bad2fe79a8613aa3c5c9b765ebcab365080b8445cf1b05c357cc7753725f0")
                        .withEnv("MINIO_ROOT_USER", "ems_minio")
                        .withEnv("MINIO_ROOT_PASSWORD", "ems_local_dev")
                        .withCommand("server", "/data")
                        .withExposedPorts(9000)
                        .waitingFor(Wait.forHttp("/minio/health/ready").forPort(9000))) {
            db.start();
            minio.start();
            String storage = "http://" + minio.getHost() + ":" + minio.getMappedPort(9000);
            HttpServer stub = "true".equals(System.getenv("LETTER_BROWSER_AI")) ? aiStub() : null;
            var args = new ArrayList<>(
                    List.of("--spring.profiles.active=test", "--ems.letters.generation.poll-interval=1s"));
            if (stub != null)
                args.addAll(List.of(
                        "--ems.letters.generation.ai.enabled=true",
                        "--ems.letters.generation.ai.api-key=fixture-key",
                        "--ems.letters.generation.ai.base-url=http://127.0.0.1:"
                                + stub.getAddress().getPort()));
            try (var ctx = new SpringApplication(DocumentServiceApplication.class)
                    .run(concat(
                            args,
                            "--spring.config.import=",
                            "--server.port=0",
                            "--ems.messaging.enabled=false",
                            "--ems.storage.endpoint=" + storage,
                            "--ems.storage.public-endpoint=" + storage,
                            "--ems.storage.access-key=ems_minio",
                            "--ems.storage.secret-key=ems_local_dev",
                            "--ems.storage.path-style-access=true",
                            "--ems.letters.render.poll-interval=1s",
                            "--ems.letters.render.organisation-name=Ceylon Software (Pvt) Ltd",
                            "--management.health.rabbit.enabled=false",
                            "--spring.datasource.url=" + db.getJdbcUrl(),
                            "--spring.datasource.username=" + db.getUsername(),
                            "--spring.datasource.password=" + db.getPassword()))) {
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
            } finally {
                if (stub != null) stub.stop(0);
            }
        }
    }

    private static String[] concat(List<String> first, String... rest) {
        var all = new ArrayList<>(first);
        all.addAll(List.of(rest));
        return all.toArray(String[]::new);
    }

    private static HttpServer aiStub() throws java.io.IOException {
        HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        s.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        s.createContext("/v1/messages", ex -> {
            ex.getRequestBody().readAllBytes();
            try {
                Thread.sleep(3000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            String draft = "{\"subject\":\"Confirmation of employment\",\"salutation\":\"Dear {{request.recipient}},\","
                    + "\"paragraphs\":[\"{{letter.date}}\",\"We are pleased to confirm that {{employee.fullName}} has been"
                    + " employed with us since {{employee.joinDate}} and is currently {{employee.employmentStatus}}.\","
                    + "\"This letter is provided at the employee's request for the purpose of {{request.purpose}}.\"],"
                    + "\"closing\":\"Yours faithfully, Human Resources\"}";
            String body =
                    "{\"id\":\"msg_fixture\",\"type\":\"message\",\"role\":\"assistant\",\"model\":\"claude-opus-5-6\","
                            + "\"content\":[{\"type\":\"text\",\"text\":"
                            + tools.jackson.databind.json.JsonMapper.builder()
                                    .build()
                                    .writeValueAsString(draft)
                            + "}],\"stop_reason\":\"end_turn\",\"stop_sequence\":null,"
                            + "\"usage\":{\"input_tokens\":10,\"output_tokens\":20}}";
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("content-type", "application/json");
            ex.sendResponseHeaders(200, bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        });
        s.start();
        return s;
    }
}
