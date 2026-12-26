package com.ems.leave_service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.ems.leave_service.balance.LeaveBalanceService;
import com.ems.leave_service.balance.LeaveModels;
import com.ems.leave_service.request.LeaveRequestService;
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
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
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
 * Item 48: approval steps that the recovery poller advances — on its scheduler thread, after the
 * request has returned — stay in the trace and under the correlation id of the request that
 * started the workflow. Step commands are off here, so the poller drives every step.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.jpa.hibernate.ddl-auto=validate",
            "spring.flyway.enabled=true",
            "ems.leave.workflow.recovery-enabled=true",
            "ems.leave.workflow.commands-enabled=false",
            "ems.leave.workflow.poll-ms=200",
            "ems.outbox.poll-interval=200ms",
            "management.opentelemetry.tracing.export.schedule-delay=100ms"
        })
@ActiveProfiles("test")
@Testcontainers
class LeaveWorkflowRecoveryTraceTest {

    private static final String TRACE_ID = "0af7651916cd43dd8448eb211c80319c";
    private static final String CALLER_SPAN = "b7ad6b7169203331";
    private static final String CORRELATION_ID = "recovery-trace-approval";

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

    @LocalServerPort
    int port;

    @Test
    void stepsTheRecoveryPollerAdvancesStayInTheApprovalsTraceAndCorrelation() throws Exception {
        long employee = 9501, manager = 9601;
        jdbc.update("INSERT INTO employee_projection(user_id,active,department_id) VALUES (?,true,78)", manager);
        jdbc.update(
                "INSERT INTO employee_projection(user_id,active,department_id,reporting_manager_user_id) VALUES (?,true,78,?)",
                employee,
                manager);
        var type = balances.saveType(null, new LeaveModels.TypeInput("RC" + employee, "Annual " + employee, true));
        UUID entitlement = balances.allocate(
                        new LeaveModels.Allocation(employee, type.id(), 2026, new BigDecimal("10.00"), "Annual"), 1)
                .id();
        var request = requests.submit(
                employee,
                new RequestModels.Submit(
                        type.id(),
                        LocalDate.parse("2026-12-15"),
                        LocalDate.parse("2026-12-15"),
                        RequestModels.Fraction.FULL,
                        "Family leave",
                        "recovery-submit"));
        var approvalStarted = jdbc.queryForObject("SELECT clock_timestamp()", java.sql.Timestamp.class);

        HttpResponse<String> response = HttpClient.newHttpClient()
                .send(
                        HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/leaves/requests/"
                                        + request.id() + "/approve"))
                                .header("Content-Type", "application/json")
                                .header("X-User-Id", String.valueOf(manager))
                                .header("X-User-Roles", "EMPLOYEE")
                                .header("X-Correlation-Id", CORRELATION_ID)
                                .header("traceparent", "00-" + TRACE_ID + "-" + CALLER_SPAN + "-01")
                                .POST(HttpRequest.BodyPublishers.ofString(
                                        "{\"version\":0,\"idempotencyKey\":\"recovery-approve\",\"reason\":\"ok\"}"))
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(202);

        await().atMost(Duration.ofSeconds(30))
                .untilAsserted(() -> assertThat(
                                requests.load(request.id(), false).status().name())
                        .isEqualTo("APPROVED"));

        // The workflow row remembers where it came from.
        Map<String, Object> workflow = jdbc.queryForMap(
                "SELECT trace_parent, correlation_id FROM leave_workflow WHERE request_id=? AND operation='APPROVE'",
                request.id());
        assertThat((String) workflow.get("trace_parent")).startsWith("00-" + TRACE_ID + "-");
        assertThat(workflow.get("correlation_id")).isEqualTo(CORRELATION_ID);

        // Every event of the approval, including the ones the poller wrote after the request
        // returned, carries the approval's trace and correlation id.
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> {
            List<Map<String, Object>> rows = jdbc.queryForList(
                    """
                    SELECT type, trace_parent, correlation_id, sent_at FROM outbox_event
                    WHERE created_at >= ?
                      AND (aggregate_id IN (?, ?) OR aggregate_id IN (SELECT id::text FROM leave_workflow WHERE request_id = ?))
                    """, approvalStarted, request.id().toString(), entitlement.toString(), request.id());
            assertThat(rows).extracting(r -> r.get("type")).contains("leave.balance.changed", "leave.approved");
            assertThat(rows).allSatisfy(r -> {
                assertThat((String) r.get("trace_parent")).startsWith("00-" + TRACE_ID + "-");
                assertThat(r.get("correlation_id")).isEqualTo(CORRELATION_ID);
                assertThat(r.get("sent_at")).isNotNull();
            });
        });

        // The poller's work shows up as recovery spans in that trace, each tagged, and the
        // publish of leave.approved hangs off one of them.
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            List<SpanData> trace = spans.getFinishedSpanItems().stream()
                    .filter(s -> s.getTraceId().equals(TRACE_ID))
                    .toList();
            assertThat(trace)
                    .filteredOn(s -> s.getName().equals("leave workflow recovery"))
                    .isNotEmpty()
                    .allSatisfy(s -> {
                        assertThat(s.getKind()).isEqualTo(SpanKind.INTERNAL);
                        assertThat(s.getAttributes().get(AttributeKey.stringKey("ems.correlation_id")))
                                .isEqualTo(CORRELATION_ID);
                    });
            assertThat(trace)
                    .filteredOn(s -> s.getName().equals("outbox publish"))
                    .anySatisfy(s -> {
                        assertThat(s.getAttributes().get(AttributeKey.stringKey("ems.event.type")))
                                .isEqualTo("leave.approved");
                        assertThat(s.getAttributes().get(AttributeKey.stringKey("ems.correlation_id")))
                                .isEqualTo(CORRELATION_ID);
                    });
        });
    }
}
