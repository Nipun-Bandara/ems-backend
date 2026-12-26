package com.ems.common.observability;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

class ObservabilityDefaultsEnvironmentPostProcessorTest {

    private StandardEnvironment environment(Map<String, Object> values) {
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("test", values));
        environment
                .getPropertySources()
                .addFirst(new MapPropertySource("app", Map.of("spring.application.name", "leave-service")));
        new ObservabilityDefaultsEnvironmentPostProcessor()
                .postProcessEnvironment(environment, new SpringApplication());
        return environment;
    }

    @Test
    void withoutACollectorTracesAreCreatedButNotExported() {
        var env = environment(Map.of());
        assertThat(env.getProperty("management.tracing.export.otlp.enabled")).isEqualTo("false");
        assertThat(env.getProperty("management.tracing.sampling.probability")).isEqualTo("1.0");
        assertThat(env.getProperty("management.endpoints.web.exposure.include")).isEqualTo("health,prometheus");
        assertThat(env.getProperty("management.metrics.tags.application")).isEqualTo("leave-service");
        assertThat(env.getProperty("management.metrics.tags.environment")).isEqualTo("local");
        assertThat(env.getProperty("logging.structured.ecs.service.name")).isEqualTo("leave-service");
        assertThat(env.getProperty("logging.file.name")).isNull();
        assertThat(env.getProperty("logging.pattern.correlation")).contains("correlationId", "traceId", "spanId");
    }

    @Test
    void aCollectorEndpointAndLogDirectoryTurnOnExport() {
        var env = environment(Map.of(
                "EMS_OTLP_ENDPOINT", "http://localhost:4318/",
                "EMS_LOG_DIR", "/tmp/ems-logs/",
                "EMS_ENVIRONMENT", "staging"));
        assertThat(env.getProperty("management.opentelemetry.tracing.export.otlp.endpoint"))
                .isEqualTo("http://localhost:4318/v1/traces");
        assertThat(env.getProperty("management.tracing.export.otlp.enabled")).isNull();
        assertThat(env.getProperty("logging.file.name")).isEqualTo("/tmp/ems-logs/leave-service.json");
        assertThat(env.getProperty("logging.structured.format.file")).isEqualTo("ecs");
        assertThat(env.getProperty("logging.structured.ecs.service.environment"))
                .isEqualTo("staging");
        assertThat(env.getProperty("management.opentelemetry.resource-attributes.deployment.environment.name"))
                .isEqualTo("staging");
    }

    @Test
    void anythingAServiceSetsItselfWins() {
        var env = environment(Map.of(
                "management.tracing.sampling.probability", "0.05",
                "management.endpoints.web.exposure.include", "health"));
        assertThat(env.getProperty("management.tracing.sampling.probability")).isEqualTo("0.05");
        assertThat(env.getProperty("management.endpoints.web.exposure.include")).isEqualTo("health");
    }
}
