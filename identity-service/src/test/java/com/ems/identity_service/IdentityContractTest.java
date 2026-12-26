package com.ems.identity_service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import com.ems.common.contract.EventContract;
import com.ems.common.contract.OpenApiContract;
import com.ems.identity_service.event.UserAssignmentUpdatedPayload;
import java.util.UUID;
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
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.rabbitmq.RabbitMQContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Provider side of identity-service's contracts (docs/contracts.md): the auth/session and user
 * responses the frontend BFF depends on, checked against identity-service/api/openapi.json, and
 * user.assignment.updated as it leaves the outbox.
 */
@SpringBootTest(
        properties = {
            "spring.config.import=",
            "app.security.jwt.private-key-path=",
            "app.security.jwt.public-key-path=",
            "app.security.jwt.expiration=900000",
            "app.security.jwt.refresh-expiration=604800000",
            "spring.datasource.hikari.maximum-pool-size=5",
            "spring.datasource.hikari.minimum-idle=1"
        })
@ActiveProfiles("development")
@AutoConfigureMockMvc
@Testcontainers
class IdentityContractTest {

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17");

    @Container
    static final RabbitMQContainer RABBIT = new RabbitMQContainer("rabbitmq:4-management");

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        properties.add("spring.datasource.username", POSTGRES::getUsername);
        properties.add("spring.datasource.password", POSTGRES::getPassword);
        properties.add("spring.rabbitmq.host", RABBIT::getHost);
        properties.add("spring.rabbitmq.port", RABBIT::getAmqpPort);
        properties.add("spring.rabbitmq.username", RABBIT::getAdminUsername);
        properties.add("spring.rabbitmq.password", RABBIT::getAdminPassword);
        properties.add("spring.data.redis.host", REDIS::getHost);
        properties.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
    }

    static final OpenApiContract API = OpenApiContract.of("identity");

    /** Throwaway, generated per run: these accounts exist only in the test container. */
    static final String PASSWORD = "Contract-" + UUID.randomUUID();

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    JsonMapper json;

    @Autowired
    MessageConverter converter;

    @Test
    void sessionLifecycleMatchesTheContract() throws Exception {
        String email = "contract-" + UUID.randomUUID() + "@ems.test";
        JsonNode registered = body(verify(register(email, "contract-user"), 201));
        assertThat(registered.path("token").isNull()).isTrue();
        long userId = registered.path("userId").asLong();

        // Unverified, wrong password, malformed body: all declared error statuses with ErrorResponse.
        JsonNode unverified = body(verify(login(email, PASSWORD), 403));
        assertThat(unverified.path("code").asString()).isEqualTo("EMAIL_NOT_VERIFIED");
        jdbc.update("UPDATE users SET email_verified_at=now() WHERE user_id=?", userId);
        verify(login(email, PASSWORD + "x"), 400);
        verify(post("/api/auth/login").contentType("application/json").content("{\"email\":\"nope\"}"), 400);
        verify(register(email, "duplicate"), 400);

        JsonNode session = body(verify(login(email, PASSWORD), 200));
        assertThat(session.path("token").asString()).isNotBlank();
        String refresh = session.path("refreshToken").asString();

        JsonNode rotated = body(verify(refresh(refresh), 200));
        assertThat(rotated.path("refreshToken").asString()).isNotEqualTo(refresh);
        JsonNode reuse = body(verify(refresh(refresh), 401));
        assertThat(reuse.path("code").asString()).isEqualTo("TOKEN_REUSE_DETECTED");

        JsonNode me = body(verify(as(get("/api/auth/me"), userId, "USER"), 200));
        assertThat(me.path("token").isNull()).isTrue();
        assertThat(me.path("email").asString()).isEqualTo(email);
        verify(get("/api/auth/me"), 401);

        verify(
                post("/api/auth/forgot-password")
                        .contentType("application/json")
                        .content("{\"email\":\"" + email + "\"}"),
                200);
        verify(as(post("/api/auth/logout-all"), userId, "USER"), 204);
    }

    @Test
    void userPaginationAndAssignmentMatchTheContract() throws Exception {
        long first = body(verify(register("page-a-" + UUID.randomUUID() + "@ems.test", "page-a"), 201))
                .path("userId")
                .asLong();
        body(verify(register("page-b-" + UUID.randomUUID() + "@ems.test", "page-b"), 201));

        JsonNode page0 = body(verify(as(get("/api/users?assigned=false&page=0&limit=1"), 1, "SYSTEM_ADMIN"), 200));
        assertThat(page0.path("users")).hasSize(1);
        assertThat(page0.path("hasNext").asBoolean()).isTrue();
        assertThat(page0.path("hasPrevious").asBoolean()).isFalse();
        JsonNode page1 = body(verify(as(get("/api/users?assigned=false&page=1&limit=1"), 1, "SYSTEM_ADMIN"), 200));
        assertThat(page1.path("hasPrevious").asBoolean()).isTrue();
        verify(as(get("/api/users?limit=101"), 1, "SYSTEM_ADMIN"), 400);
        verify(as(get("/api/users"), first, "EMPLOYEE"), 403);

        verify(as(get("/api/users/" + first), first, "USER"), 200);
        verify(as(get("/api/users/" + first), first + 1000, "USER"), 403);

        // Assignment needs an admin row to exist as the actor; the endpoint then publishes the
        // event consumers project from.
        jdbc.update("INSERT INTO department_replica(department_id,department_name) VALUES (77,'Contract')"
                + " ON CONFLICT DO NOTHING");
        verify(
                as(put("/api/users/" + first + "/assignment"), first, "SYSTEM_ADMIN")
                        .contentType("application/json")
                        .content("{\"departmentId\":77}"),
                200);
        var envelope = EventContract.fromOutbox(jdbc, UserAssignmentUpdatedPayload.TYPE, String.valueOf(first));
        JsonNode wire = EventContract.of(UserAssignmentUpdatedPayload.TYPE, 1).assertOnWire(converter, envelope);
        assertThat(wire.at("/payload/departmentId").asLong()).isEqualTo(77);
        assertThat(wire.at("/payload/userId").asLong()).isEqualTo(first);
    }

    private MvcResult verify(MockHttpServletRequestBuilder request, int expectedStatus) throws Exception {
        MvcResult result = mvc.perform(request).andReturn();
        assertThat(result.getResponse().getStatus())
                .as(result.getRequest().getMethod() + " " + result.getRequest().getRequestURI() + ": "
                        + result.getResponse().getContentAsString())
                .isEqualTo(expectedStatus);
        API.assertResponse(result);
        return result;
    }

    private JsonNode body(MvcResult result) throws Exception {
        return json.readTree(result.getResponse().getContentAsString());
    }

    private static MockHttpServletRequestBuilder as(MockHttpServletRequestBuilder r, long user, String roles) {
        return r.header("X-User-Id", user).header("X-User-Roles", roles);
    }

    private MockHttpServletRequestBuilder register(String email, String username) {
        return post("/api/auth/register")
                .contentType("application/json")
                .content(json.writeValueAsString(java.util.Map.of(
                        "email", email, "username", username + "-" + UUID.randomUUID(), "password", PASSWORD)));
    }

    private MockHttpServletRequestBuilder login(String email, String password) {
        return post("/api/auth/login")
                .contentType("application/json")
                .content(json.writeValueAsString(java.util.Map.of("email", email, "password", password)));
    }

    private MockHttpServletRequestBuilder refresh(String token) {
        return post("/api/auth/refresh")
                .contentType("application/json")
                .content(json.writeValueAsString(java.util.Map.of("refreshToken", token)));
    }
}
