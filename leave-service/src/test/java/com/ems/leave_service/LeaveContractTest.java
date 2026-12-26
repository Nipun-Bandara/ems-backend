package com.ems.leave_service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.ems.common.contract.Contracts;
import com.ems.common.contract.EventContract;
import com.ems.common.contract.OpenApiContract;
import com.ems.leave_service.balance.LeaveBalanceService;
import com.ems.leave_service.balance.LeaveModels;
import com.ems.leave_service.request.LeaveRequestService;
import com.ems.leave_service.request.LeaveWorkflowService;
import com.ems.leave_service.request.RequestModels;
import com.ems.leave_service.request.WorkflowFaults;
import com.ems.leave_service.request.WorkflowModels;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.UUID;
import java.util.stream.StreamSupport;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.support.converter.MessageConverter;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.rabbitmq.RabbitMQContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Provider side of leave-service's contracts (docs/contracts.md): real HTTP responses against
 * leave.openapi.json, and the leave.approved / leave.balance.restored events, as the outbox puts
 * them on the broker, against contracts/events.
 */
@SpringBootTest(
        properties = {
            "spring.jpa.hibernate.ddl-auto=validate",
            "spring.flyway.enabled=true",
            "ems.leave.workflow.recovery-enabled=false",
            "ems.leave.workflow.commands-enabled=false"
        })
@ActiveProfiles("test")
@AutoConfigureMockMvc
@Testcontainers
class LeaveContractTest {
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

    static final OpenApiContract API = OpenApiContract.of("leave");

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    JsonMapper json;

    @Autowired
    MessageConverter converter;

    @Autowired
    LeaveBalanceService balances;

    @Autowired
    LeaveRequestService requests;

    @Autowired
    LeaveWorkflowService workflows;

    @Autowired
    WorkflowFaults faults;

    @Autowired
    com.ems.leave_service.projection.EmployeeProjectionHandler projection;

    // ---- HTTP provider verification ----------------------------------------------------------

    @Test
    void requestReadsApprovalAndErrorsMatchTheContract() throws Exception {
        long employee = 9101;
        var r = submit(employee, "2026-12-14");

        verify(as(get("/api/leaves/requests/" + r.id()), employee, "EMPLOYEE"), 200);
        verify(as(get("/api/leaves/requests/me"), employee, "EMPLOYEE"), 200);
        verify(as(get("/api/leaves/balances/me?year=2026"), employee, "EMPLOYEE"), 200);
        verify(as(get("/api/leaves/requests/inbox"), employee + 100, "EMPLOYEE"), 200);

        // Errors share ems-common's ErrorResponse; each status must be one the contract declares.
        verify(get("/api/leaves/requests/" + r.id()), 401);
        verify(as(get("/api/leaves/requests/" + UUID.randomUUID()), employee, "EMPLOYEE"), 404);
        verify(as(get("/api/leaves/requests/" + r.id()), 9999, "EMPLOYEE"), 403);
        verify(approve(r.id(), employee + 100, 7), 409);
        verify(
                as(post("/api/leaves/requests"), employee, "EMPLOYEE")
                        .contentType("application/json")
                        .content("{\"typeId\":\"not-a-uuid\"}"),
                400);

        var accepted = verify(approve(r.id(), employee + 100, 0), 202);
        UUID workflow = UUID.fromString(json.readTree(accepted.getResponse().getContentAsString())
                .path("id")
                .asString());
        verify(as(get("/api/leaves/workflows/" + workflow), employee + 100, "EMPLOYEE"), 200);
    }

    // ---- Event producer verification ---------------------------------------------------------

    @Test
    void approvalPublishesLeaveApprovedV1OnTheWire() throws Exception {
        long employee = 9201;
        var r = submit(employee, "2026-12-15");
        complete(workflows.start(r.id(), employee + 100, start(), false).id());

        var envelope = EventContract.fromOutbox(jdbc, "leave.approved", r.id().toString());
        JsonNode wire = EventContract.of("leave.approved", 1).assertOnWire(converter, envelope);

        assertThat(wire.path("eventId").asString()).isEqualTo(envelope.eventId().toString());
        assertThat(wire.at("/payload/request/status").asString()).isEqualTo("APPROVED");
        assertThat(wire.at("/payload/employeeId").asLong()).isEqualTo(employee);
        // The consumer side reads these bytes back with the same envelope type.
        var received = EventContract.fromWire(converter, EventContract.bytes(wire));
        assertThat(received.eventId()).isEqualTo(envelope.eventId());
        assertThat(received.payload().path("requestId").asString()).isEqualTo(r.id().toString());
    }

    @Test
    void failedApprovalPublishesLeaveBalanceRestoredV1OnTheWire() {
        long employee = 9301;
        var r = submit(employee, "2026-12-16");
        faults.failCalendar(r.id());
        complete(workflows.start(r.id(), employee + 100, start(), false).id());

        var envelope = EventContract.fromOutbox(jdbc, "leave.balance.restored", r.id().toString());
        JsonNode wire = EventContract.of("leave.balance.restored", 1).assertOnWire(converter, envelope);
        assertThat(wire.at("/payload/outcome").asString()).isEqualTo("APPROVAL_FAILED");
        assertThat(wire.at("/payload/request/status").asString()).isEqualTo("APPROVAL_FAILED");
    }

    /** Every status and fraction the producer can emit is one the v1 schema allows, and back. */
    @Test
    void producerEnumsMatchTheEventSchema() {
        JsonNode snapshot = Contracts.read(Contracts.eventsDir().resolve("leave-request.v1.schema.json"));
        assertThat(enumOf(snapshot.at("/properties/status/enum")))
                .containsExactlyInAnyOrder(names(RequestModels.Status.values()));
        assertThat(enumOf(snapshot.at("/properties/dayFraction/enum")))
                .containsExactlyInAnyOrder(names(RequestModels.Fraction.values()));
        // The compensation outcome is the request's terminal state for CANCEL vs a failed APPROVE.
        assertThat(enumOf(EventContract.of("leave.balance.restored", 1)
                        .schemaJson()
                        .at("/properties/payload/properties/outcome/enum")))
                .containsExactlyInAnyOrder("CANCELLED", "APPROVAL_FAILED")
                .allSatisfy(s -> RequestModels.Status.valueOf(s));
    }

    /**
     * Consumer side of user.assignment.updated (contracts/consumers/leave-service.assignment.json):
     * every fixture, from its broker bytes, delivered twice, projects once.
     */
    @Test
    void assignmentConsumerProjectsEveryFixtureExactlyOnce() {
        EventContract.of("user.assignment.updated", 1).fixtures().forEach((name, fixture) -> {
            long user = fixture.at("/payload/userId").asLong();
            UUID eventId = UUID.fromString(fixture.path("eventId").asString());
            jdbc.update("DELETE FROM employee_projection WHERE user_id=?", user);
            jdbc.update("DELETE FROM processed_event WHERE event_id=?", eventId);
            byte[] wire = EventContract.bytes(fixture);
            projection.apply(EventContract.fromWire(converter, wire));
            projection.apply(EventContract.fromWire(converter, wire));
            JsonNode department = fixture.at("/payload/departmentId");
            assertThat(jdbc.queryForObject(
                            "SELECT department_id FROM employee_projection WHERE user_id=?", Long.class, user))
                    .as(name)
                    .isEqualTo(department.isNull() ? null : department.asLong());
            assertThat(jdbc.queryForObject(
                            "SELECT count(*) FROM processed_event WHERE consumer='leave.employee-projection' AND event_id=?",
                            Integer.class,
                            eventId))
                    .as(name)
                    .isEqualTo(1);
        });
    }

    // ---- helpers -----------------------------------------------------------------------------

    private MvcResult verify(MockHttpServletRequestBuilder request, int expectedStatus) throws Exception {
        MvcResult result = mvc.perform(request).andReturn();
        assertThat(result.getResponse().getStatus())
                .as(result.getRequest().getMethod() + " " + result.getRequest().getRequestURI() + ": "
                        + result.getResponse().getContentAsString())
                .isEqualTo(expectedStatus);
        API.assertResponse(result);
        return result;
    }

    private static MockHttpServletRequestBuilder as(MockHttpServletRequestBuilder r, long user, String role) {
        return r.header("X-User-Id", user).header("X-User-Roles", role);
    }

    private MockHttpServletRequestBuilder approve(UUID request, long actor, long version) {
        return as(post("/api/leaves/requests/" + request + "/approve"), actor, "EMPLOYEE")
                .contentType("application/json")
                .content(json.writeValueAsString(new WorkflowModels.Start(version, "contract", "Approved")));
    }

    private static WorkflowModels.Start start() {
        return new WorkflowModels.Start(0L, "contract", "Approved");
    }

    /** An employee with an allocation and a reporting manager (employee + 100), and one request. */
    private RequestModels.LeaveRequest submit(long employee, String day) {
        jdbc.update(
                "INSERT INTO employee_projection(user_id,active,department_id) VALUES (?,true,77) ON CONFLICT DO NOTHING",
                employee + 100);
        jdbc.update(
                "INSERT INTO employee_projection(user_id,active,department_id,reporting_manager_user_id)"
                        + " VALUES (?,true,77,?) ON CONFLICT DO NOTHING",
                employee,
                employee + 100);
        var type = balances.saveType(null, new LeaveModels.TypeInput("C" + employee, "Contract " + employee, true));
        balances.allocate(
                new LeaveModels.Allocation(employee, type.id(), 2026, new BigDecimal("10.00"), "Contract allocation"),
                1);
        return requests.submit(
                employee,
                new RequestModels.Submit(
                        type.id(),
                        LocalDate.parse(day),
                        LocalDate.parse(day),
                        RequestModels.Fraction.FULL,
                        "Contract check",
                        "contract-" + employee));
    }

    private void complete(UUID workflow) {
        for (int i = 0;
                i < 12
                        && !LeaveWorkflowService.terminal(
                                workflows.load(workflow).state());
                i++) {
            var w = workflows.load(workflow);
            workflows.advance(workflow, w.stepId());
        }
        assertThat(LeaveWorkflowService.terminal(workflows.load(workflow).state()))
                .isTrue();
    }

    private static String[] enumOf(JsonNode values) {
        return StreamSupport.stream(values.spliterator(), false)
                .map(JsonNode::asString)
                .toArray(String[]::new);
    }

    private static String[] names(Enum<?>[] values) {
        return Arrays.stream(values).map(Enum::name).toArray(String[]::new);
    }
}
