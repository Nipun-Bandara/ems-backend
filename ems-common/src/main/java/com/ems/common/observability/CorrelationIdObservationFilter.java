package com.ems.common.observability;

import com.ems.common.web.CorrelationIdFilter;
import io.micrometer.common.KeyValue;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationFilter;
import java.util.regex.Pattern;
import org.slf4j.MDC;
import org.springframework.amqp.rabbit.support.micrometer.RabbitMessageReceiverContext;
import org.springframework.amqp.rabbit.support.micrometer.RabbitMessageSenderContext;
import org.springframework.http.server.observation.ServerRequestObservationContext;

/**
 * Tags spans with the request's correlation id, so a request someone quotes ("it failed,
 * correlation id abc") can be found in Tempo with {@code { span.ems.correlation_id = "abc" }}.
 *
 * <p>The id is added as a <em>high-cardinality</em> key value: Micrometer puts those on spans
 * only, never on metrics, so it cannot become an unbounded metric label. It is read from where
 * each kind of observation can still see it when it stops: the response header for an HTTP
 * server span (the filter that set the MDC has already cleared it), the message header for a
 * RabbitMQ send or receive, and the MDC for everything else. Values that do not look like a
 * correlation id are ignored.
 */
public class CorrelationIdObservationFilter implements ObservationFilter {

    static final String KEY = "ems.correlation_id";
    private static final Pattern VALID = Pattern.compile("[A-Za-z0-9._-]{1,64}");

    @Override
    public Observation.Context map(Observation.Context context) {
        try {
            String id = correlationId(context);
            if (id != null && VALID.matcher(id).matches()) {
                context.addHighCardinalityKeyValue(KeyValue.of(KEY, id));
            }
        } catch (RuntimeException ignored) {
            // Telemetry must never fail the work it describes.
        }
        return context;
    }

    private static String correlationId(Observation.Context context) {
        if (context instanceof ServerRequestObservationContext http) {
            String id = http.getResponse() == null
                    ? null
                    : http.getResponse().getHeader(CorrelationIdFilter.CORRELATION_ID_HEADER);
            return id != null ? id : http.getCarrier().getHeader(CorrelationIdFilter.CORRELATION_ID_HEADER);
        }
        if (context instanceof RabbitMessageReceiverContext receive) {
            return header(
                    receive.getCarrier().getMessageProperties().getHeader(CorrelationIdFilter.CORRELATION_ID_HEADER));
        }
        if (context instanceof RabbitMessageSenderContext send) {
            return header(
                    send.getCarrier().getMessageProperties().getHeader(CorrelationIdFilter.CORRELATION_ID_HEADER));
        }
        return MDC.get(CorrelationIdFilter.CORRELATION_ID_MDC_KEY);
    }

    private static String header(Object value) {
        return value == null ? null : value.toString();
    }
}
