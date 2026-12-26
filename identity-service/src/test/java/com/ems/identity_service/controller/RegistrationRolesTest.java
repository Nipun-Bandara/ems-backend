package com.ems.identity_service.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.rabbitmq.RabbitMQContainer;
import tools.jackson.databind.json.JsonMapper;

/**
 * Public registration must not let a caller choose their own roles. /api/auth/register is
 * exempt from authentication at the gateway, so any role it accepted would be self-granted;
 * roles come only from an administrator (PUT /api/users/{id}/assignment).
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
class RegistrationRolesTest {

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

    /** Throwaway, generated per run; the accounts exist only in the test container. */
    static final String PASSWORD = "Roles-" + UUID.randomUUID();

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    JsonMapper json;

    @Test
    void registeringWithAnyRoleIsRejectedAndCreatesNoAccount() throws Exception {
        for (String role : List.of("SYSTEM_ADMIN", "DEPARTMENT_HEAD", "HR_MANAGER", "EMPLOYEE")) {
            String email = "escalate-" + UUID.randomUUID() + "@ems.test";
            MvcResult result = register(email, List.of(role));
            assertThat(result.getResponse().getStatus())
                    .as(role + ": " + result.getResponse().getContentAsString())
                    .isEqualTo(400);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM users WHERE email=?", Integer.class, email))
                    .as(role)
                    .isZero();
        }
        assertThat(jdbc.queryForObject(
                        "SELECT count(*) FROM user_roles ur JOIN roles r ON r.role_id=ur.role_id"
                                + " WHERE r.role_name='SYSTEM_ADMIN'",
                        Integer.class))
                .isZero();
    }

    @Test
    void registeringWithoutRolesStillWorksAndGrantsNone() throws Exception {
        for (List<String> roles : java.util.Arrays.asList(null, List.<String>of())) {
            String email = "plain-" + UUID.randomUUID() + "@ems.test";
            MvcResult result = register(email, roles);
            assertThat(result.getResponse().getStatus())
                    .as(result.getResponse().getContentAsString())
                    .isEqualTo(201);
            var body = json.readTree(result.getResponse().getContentAsString());
            assertThat(body.path("roles").size()).isZero();
            assertThat(jdbc.queryForObject(
                            "SELECT count(*) FROM user_roles ur JOIN users u ON u.user_id=ur.user_id WHERE u.email=?",
                            Integer.class,
                            email))
                    .isZero();
        }
    }

    private MvcResult register(String email, List<String> roles) throws Exception {
        var body = new java.util.LinkedHashMap<String, Object>(
                Map.of("email", email, "username", "u-" + UUID.randomUUID(), "password", PASSWORD));
        if (roles != null) body.put("roles", roles);
        return mvc.perform(post("/api/auth/register")
                        .contentType("application/json")
                        .content(json.writeValueAsString(body)))
                .andReturn();
    }
}
