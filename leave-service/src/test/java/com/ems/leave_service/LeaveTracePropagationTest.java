package com.ems.leave_service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.ems.leave_service.balance.LeaveBalanceService;
import com.ems.leave_service.balance.LeaveModels;
import com.ems.leave_service.request.LeaveRequestService;
import com.ems.leave_service.request.LeaveWorkflowService;
import com.ems.leave_service.request.RequestModels;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.data.SpanData;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.rabbitmq.RabbitMQContainer;

/**
 * Item 48: one leave approval, driven over real HTTP with an incoming W3C {@code traceparent}
 * and correlation id, is followed through every hop it takes inside leave-service — the HTTP
 * server span, the outbox rows it commits, each delayed publish from the outbox poller, the
 * RabbitMQ send, and the listener that consumes each step command — and all of it stays in the
 * caller's trace. Step commands travel through the real broker here (commands on, recovery
 * poller off); {@link LeaveWorkflowRecoveryTraceTest} covers steps the recovery poller advances.
 *
 * <p>The OTLP exporter is pointed at a port nothing listens on, so the same run shows that a
 * collector that is down costs nothing but dropped spans: the approval still completes.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.jpa.hibernate.ddl-auto=validate",
            "spring.flyway.enabled=true",
            "ems.leave.workflow.recovery-enabled=false",
            "ems.leave.workflow.commands-enabled=true",
            "ems.outbox.poll-interval=200ms",
            // Spans go to the in-memory exporter below and to an OTLP endpoint that is down.
            "management.tracing.export.otlp.enabled=true",
            "management.opentelemetry.tracing.export.otlp.endpoint=http://127.0.0.1:9/v1/traces",
            "management.opentelemetry.tracing.export.otlp.timeout=200ms",
            "management.opentelemetry.tracing.export.schedule-delay=100ms"
        })
@ActiveProfiles("test")
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class LeaveTracePropagationTest {

    private static final String TRACE_ID = "4bf92f3577b34da6a3ce929d0e0e4736";
    private static final String CALLER_SPAN = "00f067aa0ba902b7";
    private static final String CORRELATION_ID = "trace-test-approval";
    private static final String REASON = "Coverage arranged with the support rota";

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17").withDatabaseName("leave_db");

    @Container
    static final RabbitMQContainer RABBIT = new RabbitMQContainer("rabbitmq:4-management");

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        properties.add("spring.datasource.username", POSTGRES::getUsername);
        properties.add("spring.datasource.password", POSTGRES::getPassword);
        properties.add("spring.rabbitmq.host", RABBIT::getHost);
        properties.add("spring.rabbitmq.port", RABBIT::getAmqpPort);
        properties.add("spring.rabbitmq.username", RABBIT::getAdminUsername);
        properties.add("spring.rabbitmq.password", RABBIT::getAdminPassword);
    }

    @TestConfiguration
    static class Spans {
        @Bean
        InMemorySpanExporter inMemorySpanExporter() {
            return InMemorySpanExporter.create();
        }
    }

    @Autowired
    InMemorySpanExporter spans;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    LeaveBalanceService balances;

    @Autowired
    LeaveRequestService requests;

    @Autowired
    LeaveWorkflowService workflows;

    @LocalServerPort
    int port;

    @LocalManagementPort
    int managementPort;

    private final HttpClient http = HttpClient.newHttpClient();

    @Test
    void approvalTraceRunsFromHttpThroughOutboxAndBrokerToTheConsumer(CapturedOutput output) throws Exception {
        long employee = 9301, manager = 9401;
        UUID entitlement = entitlement(employee, manager);
        var request = requests.submit(
                employee,
                new RequestModels.Submit(
                        balances.balance(entitlement).typeId(),
                        LocalDate.parse("2026-12-14"),
                        LocalDate.parse("2026-12-14"),
                        RequestModels.Fraction.FULL,
                        "Family leave",
                        "trace-submit"));

        // Rows written from here on belong to the approval (the submit above ran outside HTTP).
        var approvalStarted = jdbc.queryForObject("SELECT clock_timestamp()", java.sql.Timestamp.class);
        HttpResponse<String> response = http.send(
                HttpRequest.newBuilder(URI.create(
                                "http://localhost:" + port + "/api/leaves/requests/" + request.id() + "/approve"))
                        .header("Content-Type", "application/json")
                        .header("X-User-Id", String.valueOf(manager))
                        .header("X-User-Roles", "EMPLOYEE")
                        .header("X-Correlation-Id", CORRELATION_ID)
                        .header("traceparent", "00-" + TRACE_ID + "-" + CALLER_SPAN + "-01")
                        .POST(HttpRequest.BodyPublishers.ofString(
                                "{\"version\":0,\"idempotencyKey\":\"trace-approve\",\"reason\":\"" + REASON + "\"}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(202);
        assertThat(response.headers().firstValue("X-Correlation-Id")).hasValue(CORRELATION_ID);

        // Each step command goes HTTP/listener -> outbox -> poller -> broker -> listener.
        await().atMost(Duration.ofSeconds(30))
                .untilAsserted(() -> assertThat(
                                requests.load(request.id(), false).status().name())
                        .isEqualTo("APPROVED"));

        // Every row the approval wrote remembers the caller's trace and correlation id, and
        // has been published. The last event is committed with the APPROVED status, so its publish may still be
        // pending when the status flips, so wait until the poller has sent every row.
        var rowsRef = new java.util.concurrent.atomic.AtomicReference<List<Map<String, Object>>>();
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> {
            List<Map<String, Object>> found = jdbc.queryForList(
                    """
                    SELECT type, trace_parent, correlation_id, sent_at FROM outbox_event
                    WHERE created_at >= ?
                      AND (aggregate_id IN (?, ?) OR aggregate_id IN (SELECT id::text FROM leave_workflow WHERE request_id = ?))
                    """, approvalStarted, request.id().toString(), entitlement.toString(), request.id());
            assertThat(found)
                    .extracting(r -> r.get("type"))
                    .contains("leave.workflow.step", "leave.approved", "leave.balance.changed");
            assertThat(found).allSatisfy(r -> {
                assertThat((String) r.get("trace_parent")).startsWith("00-" + TRACE_ID + "-");
                assertThat(r.get("correlation_id")).isEqualTo(CORRELATION_ID);
                assertThat(r.get("sent_at")).isNotNull();
            });
            rowsRef.set(found);
        });
        List<Map<String, Object>> rows = rowsRef.get();

        // The exported spans of that trace cover every hop: the HTTP server span under the
        // caller, an outbox publish span per row, the broker send inside each, and a consumer
        // span for each step command that came back through RabbitMQ.
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            List<SpanData> trace = spans.getFinishedSpanItems().stream()
                    .filter(s -> s.getTraceId().equals(TRACE_ID))
                    .toList();
            assertThat(trace)
                    .anySatisfy(s -> {
                        assertThat(s.getKind()).isEqualTo(SpanKind.SERVER);
                        assertThat(s.getParentSpanId()).isEqualTo(CALLER_SPAN);
                        // Searchable in Tempo by the id the caller quotes.
                        assertThat(s.getAttributes().get(AttributeKey.stringKey("ems.correlation_id")))
                                .isEqualTo(CORRELATION_ID);
                    })
                    .anySatisfy(s -> assertThat(s.getName()).isEqualTo("outbox publish"))
                    .anySatisfy(s -> assertThat(s.getKind()).isEqualTo(SpanKind.PRODUCER))
                    .anySatisfy(s -> {
                        assertThat(s.getKind()).isEqualTo(SpanKind.CONSUMER);
                        assertThat(s.getAttributes().get(AttributeKey.stringKey("ems.correlation_id")))
                                .isEqualTo(CORRELATION_ID);
                    });
            long publishes = trace.stream()
                    .filter(s -> s.getName().equals("outbox publish"))
                    .count();
            assertThat(publishes).isGreaterThanOrEqualTo(rows.size());
            // Every send is the child of an outbox publish span, never a new root.
            var publishSpanIds = trace.stream()
                    .filter(s -> s.getName().equals("outbox publish"))
                    .map(SpanData::getSpanId)
                    .toList();
            assertThat(trace.stream().filter(s -> s.getKind() == SpanKind.PRODUCER))
                    .allSatisfy(s -> assertThat(publishSpanIds).contains(s.getParentSpanId()));
        });
        // Logs carry the ids, never the request body or event payloads.
        assertThat(output.getAll()).doesNotContain(REASON).doesNotContain("\"payload\"");
    }

    @Test
    void metricsAndHealthAreOnThePrivateManagementPortOnly() throws Exception {
        HttpResponse<String> scrape = get(managementPort, "/actuator/prometheus");
        assertThat(scrape.statusCode()).isEqualTo(200);
        assertThat(scrape.body())
                .contains("ems_outbox_oldest_age_seconds{")
                .contains("ems_outbox_pending{")
                .contains("ems_leave_workflow_timeouts_total{")
                .contains("ems_leave_workflow_overdue{")
                .contains("application=\"leave-service\"")
                .contains("hikaricp_connections_active{")
                .doesNotContain("userId")
                .doesNotContain("eventId");
        assertThat(get(managementPort, "/actuator/health").statusCode()).isEqualTo(200);
        // Only health and the scrape are exposed; anything else on that port is refused.
        assertThat(get(managementPort, "/actuator/env").statusCode()).isIn(401, 403, 404);
        assertThat(get(managementPort, "/api/leaves/requests").statusCode()).isIn(401, 403, 404);
        // The public port serves none of it.
        assertThat(get(port, "/actuator/prometheus").statusCode()).isIn(401, 403, 404);
    }

    private HttpResponse<String> get(int on, String path) throws Exception {
        return http.send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + on + path))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private UUID entitlement(long employee, long manager) {
        jdbc.update("INSERT INTO employee_projection(user_id,active) VALUES (?,true) ON CONFLICT DO NOTHING", employee);
        jdbc.update(
                "INSERT INTO employee_projection(user_id,active,department_id) VALUES (?,true,77) ON CONFLICT DO NOTHING",
                manager);
        jdbc.update(
                "UPDATE employee_projection SET reporting_manager_user_id=?,department_id=77 WHERE user_id=?",
                manager,
                employee);
        var type = balances.saveType(null, new LeaveModels.TypeInput("TR" + employee, "Annual " + employee, true));
        return balances.allocate(
                        new LeaveModels.Allocation(employee, type.id(), 2026, new BigDecimal("10.00"), "Annual"), 1)
                .id();
    }
}
