package com.ems.common.observability;

import static org.assertj.core.api.Assertions.assertThat;

import com.ems.common.web.CorrelationIdFilter;
import io.micrometer.common.KeyValue;
import io.micrometer.observation.Observation;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.support.micrometer.RabbitMessageReceiverContext;
import org.springframework.http.server.observation.ServerRequestObservationContext;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class CorrelationIdObservationFilterTest {

    private final CorrelationIdObservationFilter filter = new CorrelationIdObservationFilter();

    @AfterEach
    void clear() {
        MDC.clear();
    }

    private static String tag(Observation.Context context) {
        KeyValue kv = context.getHighCardinalityKeyValue(CorrelationIdObservationFilter.KEY);
        return kv == null ? null : kv.getValue();
    }

    @Test
    void anHttpServerSpanTakesTheIdTheResponseCarried() {
        var response = new MockHttpServletResponse();
        response.setHeader(CorrelationIdFilter.CORRELATION_ID_HEADER, "minted-by-gateway");
        var context = new ServerRequestObservationContext(new MockHttpServletRequest(), response);
        assertThat(tag(filter.map(context))).isEqualTo("minted-by-gateway");
        assertThat(context.getLowCardinalityKeyValue(CorrelationIdObservationFilter.KEY))
                .as("never a metric label")
                .isNull();
    }

    @Test
    void aConsumerSpanTakesTheIdFromTheMessage() {
        var properties = new MessageProperties();
        properties.setHeader(CorrelationIdFilter.CORRELATION_ID_HEADER, "approval-1");
        var context = new RabbitMessageReceiverContext(new Message(new byte[0], properties), "leave.q");
        assertThat(tag(filter.map(context))).isEqualTo("approval-1");
    }

    @Test
    void anyOtherSpanTakesTheIdInScopeAndJunkIsIgnored() {
        MDC.put(CorrelationIdFilter.CORRELATION_ID_MDC_KEY, "approval-1");
        assertThat(tag(filter.map(new Observation.Context()))).isEqualTo("approval-1");
        MDC.put(CorrelationIdFilter.CORRELATION_ID_MDC_KEY, "not\nan id");
        assertThat(tag(filter.map(new Observation.Context()))).isNull();
        MDC.clear();
        assertThat(tag(filter.map(new Observation.Context()))).isNull();
    }
}
