package com.ems.common.observability;

import java.util.HashMap;
import java.util.Map;
import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.util.StringUtils;

/**
 * Telemetry defaults every EMS service shares, so that metrics, traces and logs look the same
 * whichever service produced them. Added last: anything a service or a test sets explicitly
 * still wins. See {@code docs/observability.md}.
 *
 * <p>Three environment variables drive it, all optional:
 *
 * <ul>
 *   <li>{@code EMS_ENVIRONMENT} (default {@code local}): the {@code environment} metric tag,
 *       the ECS {@code service.environment} log field and the {@code deployment.environment.name}
 *       resource attribute on spans.
 *   <li>{@code EMS_OTLP_ENDPOINT}, e.g. {@code http://localhost:4318}: where spans are sent over
 *       OTLP/HTTP. Unset, trace and span ids are still created and logged, but nothing is
 *       exported, so tests and CI never try to reach a collector.
 *   <li>{@code EMS_LOG_DIR}: also write ECS JSON logs to {@code <dir>/<application>.json} for the
 *       collector to ship to Loki. Unset, logs go to the console only.
 * </ul>
 *
 * <p>Telemetry is best effort by construction: spans are exported from a background batch
 * processor with a bounded queue, and a collector that is down only costs dropped spans and a
 * warning, never a failed request.
 */
public class ObservabilityDefaultsEnvironmentPostProcessor implements EnvironmentPostProcessor {

    static final String PROPERTY_SOURCE_NAME = "emsObservabilityDefaults";

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        String deployment = environment.getProperty("EMS_ENVIRONMENT", "local");
        Map<String, Object> defaults = new HashMap<>();

        // Actuator: health and the Prometheus scrape only; nothing else is exposed at all. Each service puts these on
        // its own
        // management port (management.server.port), which the gateway never routes.
        defaults.put("management.endpoints.web.exposure.include", "health,prometheus");
        defaults.put("management.endpoint.health.show-details", "never");
        defaults.put("management.endpoint.health.probes.enabled", "true");

        // Metrics. Tags are bounded on purpose: service and environment, never user or event
        // ids. Histogram buckets let Prometheus compute latency quantiles across instances.
        defaults.put("management.metrics.tags.application", "${spring.application.name:unknown}");
        defaults.put("management.metrics.tags.environment", deployment);
        defaults.put("management.metrics.distribution.percentiles-histogram.http.server.requests", "true");
        defaults.put("management.metrics.distribution.percentiles-histogram.http.client.requests", "true");

        // Tracing: W3C traceparent in and out. Every local request is sampled; production
        // lowers this with EMS_TRACING_SAMPLING_PROBABILITY.
        defaults.put("management.tracing.sampling.probability", "${EMS_TRACING_SAMPLING_PROBABILITY:1.0}");
        defaults.put("management.tracing.propagation.produce", "W3C");
        defaults.put("management.opentelemetry.resource-attributes.deployment.environment.name", deployment);
        // Pollers (outbox, workflow recovery, render/generation workers) run every second or
        // two. A trace per poll would bury the traces that matter; the outbox poller opens
        // its own span under the request that wrote each row instead (OutboxPoller).
        defaults.put("management.observations.enable.tasks.scheduled", "false");

        String otlp = environment.getProperty("EMS_OTLP_ENDPOINT");
        if (StringUtils.hasText(otlp)) {
            defaults.put(
                    "management.opentelemetry.tracing.export.otlp.endpoint", otlp.replaceAll("/+$", "") + "/v1/traces");
        } else {
            defaults.put("management.tracing.export.otlp.enabled", "false");
        }

        // Logs. The console keeps the readable pattern, with the ids needed to jump from a log
        // line to its trace; the optional file is ECS JSON with service, environment, the MDC
        // (correlationId, traceId, spanId) and nothing from request or message bodies.
        defaults.put("logging.pattern.correlation", "[%X{correlationId:-},%X{traceId:-},%X{spanId:-}] ");
        defaults.put("logging.structured.ecs.service.name", "${spring.application.name:unknown}");
        defaults.put("logging.structured.ecs.service.environment", deployment);
        String logDir = environment.getProperty("EMS_LOG_DIR");
        if (StringUtils.hasText(logDir)) {
            defaults.put("logging.file.name", logDir.replaceAll("/+$", "") + "/${spring.application.name:app}.json");
            defaults.put("logging.structured.format.file", "ecs");
        }

        environment.getPropertySources().addLast(new MapPropertySource(PROPERTY_SOURCE_NAME, defaults));
    }
}
