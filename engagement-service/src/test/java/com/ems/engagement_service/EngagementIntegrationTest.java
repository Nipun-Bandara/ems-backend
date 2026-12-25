package com.ems.engagement_service;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"ems.messaging.enabled=false", "spring.config.import="})
@ActiveProfiles("test")
@AutoConfigureMockMvc
@Testcontainers
class EngagementIntegrationTest {
    @Container
    static final PostgreSQLContainer DB = new PostgreSQLContainer("postgres:17").withDatabaseName("engagement_test");

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", DB::getJdbcUrl);
        properties.add("spring.datasource.username", DB::getUsername);
        properties.add("spring.datasource.password", DB::getPassword);
    }

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcTemplate jdbc;

    @org.springframework.boot.test.web.server.LocalServerPort
    int port;

    @Test
    void emptyDatabaseMigratesAndCommonOutboxIsInstalled() {
        assertThat(jdbc.queryForObject("SELECT count(*) FROM flyway_schema_history WHERE success=true", Integer.class))
                .isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_event", Integer.class))
                .isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM processed_event", Integer.class))
                .isZero();
    }

    @Test
    void authenticationAndAdministrationPolicy() throws Exception {
        mvc.perform(get("/api/engagement/ping")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/engagement/admin/ping")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/engagement/ping")
                        .header("X-User-Id", "42")
                        .header("X-User-Roles", "EMPLOYEE")
                        .header("X-Correlation-Id", "engagement-permissions"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.service").value("engagement-service"))
                .andExpect(jsonPath("$.userId").value("42"))
                .andExpect(header().string("X-Correlation-Id", "engagement-permissions"));
        for (String role :
                new String[] {"EMPLOYEE", "DEPARTMENT_HEAD", "FINANCE_MANAGER", "", "HR_MANAGER_LOOKALIKE"}) {
            mvc.perform(get("/api/engagement/admin/ping")
                            .header("X-User-Id", "42")
                            .header("X-User-Roles", role))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.status").value(403));
        }
        for (String role : new String[] {"HR_MANAGER", "SYSTEM_ADMIN", "ROLE_HR_MANAGER", "EMPLOYEE,HR_MANAGER"}) {
            mvc.perform(get("/api/engagement/admin/ping")
                            .header("X-User-Id", "42")
                            .header("X-User-Roles", role))
                    .andExpect(status().isOk());
        }
    }

    @Test
    void employeesCannotWriteSharedEventsEvenBeforeTheRoutesExist() throws Exception {
        var writes = new Object[][] {
            {HttpMethod.POST, "/api/engagement/events"},
            {HttpMethod.POST, "/api/engagement/events/0b6f3c39-5a50-4c7e-9a43-5d2f7f0c1a11/cancel"},
            {HttpMethod.PUT, "/api/engagement/events/0b6f3c39-5a50-4c7e-9a43-5d2f7f0c1a11"},
            {HttpMethod.PATCH, "/api/engagement/events/0b6f3c39-5a50-4c7e-9a43-5d2f7f0c1a11"},
            {HttpMethod.DELETE, "/api/engagement/events/0b6f3c39-5a50-4c7e-9a43-5d2f7f0c1a11"},
        };
        for (var write : writes) {
            var method = (HttpMethod) write[0];
            var path = (String) write[1];
            mvc.perform(request(method, path)).andExpect(status().isUnauthorized());
            for (String role : new String[] {"EMPLOYEE", "DEPARTMENT_HEAD", "FINANCE_MANAGER"}) {
                mvc.perform(request(method, path)
                                .header("X-User-Id", "42")
                                .header("X-User-Roles", role)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("not json"))
                        .andExpect(status().isForbidden())
                        .andExpect(jsonPath("$.status").value(403));
            }
            // HR passes the URL policy and reaches the handlers (which then validate the request).
            int hr = mvc.perform(request(method, path).header("X-User-Id", "7").header("X-User-Roles", "HR_MANAGER"))
                    .andReturn()
                    .getResponse()
                    .getStatus();
            assertThat(hr).as("%s %s as HR", method, path).isNotIn(401, 403).isLessThan(500);
        }
        // Reads and each user's own RSVP are not HR-only.
        mvc.perform(get("/api/engagement/events").header("X-User-Id", "42").header("X-User-Roles", "EMPLOYEE"))
                .andExpect(status().isOk());
        mvc.perform(post("/api/engagement/events/0b6f3c39-5a50-4c7e-9a43-5d2f7f0c1a11/rsvp")
                        .header("X-User-Id", "42")
                        .header("X-User-Roles", "EMPLOYEE"))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/engagement/me/todos").header("X-User-Id", "42").header("X-User-Roles", "EMPLOYEE"))
                .andExpect(status().isNotFound());
    }

    @Test
    void settingsPublishTheDisplayZoneAndUtcInstants() throws Exception {
        String body = mvc.perform(get("/api/engagement/settings")
                        .header("X-User-Id", "42")
                        .header("X-User-Roles", "EMPLOYEE"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.timezone").value("Asia/Colombo"))
                .andExpect(jsonPath("$.serverTime")
                        .value(org.hamcrest.Matchers.matchesPattern(
                                "\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(\\.\\d{1,3})?Z")))
                .andReturn()
                .getResponse()
                .getContentAsString();
        String serverTime = body.replaceAll(".*\"serverTime\":\"([^\"]+)\".*", "$1");
        assertThat(Instant.parse(serverTime)).isBetween(Instant.now().minusSeconds(60), Instant.now());
        mvc.perform(get("/api/engagement/settings")).andExpect(status().isUnauthorized());
    }

    @Test
    void invalidDisplayZoneFailsFast() {
        assertThatThrownBy(() -> new EngagementSettings("Mars/Olympus"))
                .isInstanceOf(java.time.DateTimeException.class);
        assertThat(new EngagementSettings("UTC").zone().getId()).isEqualTo("UTC");
    }

    @Test
    void realGatewayRoutesAuthenticatedPingInEveryProfile() throws Exception {
        EngagementGatewayProbe.verify(port);
    }
}
