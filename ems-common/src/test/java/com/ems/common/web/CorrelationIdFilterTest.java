package com.ems.common.web;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.servlet.http.HttpServletRequest;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class CorrelationIdFilterTest {

    private final CorrelationIdFilter filter = new CorrelationIdFilter();

    private record Seen(String header, java.util.List<String> names, String mdc) {}

    private Seen run(MockHttpServletRequest request, MockHttpServletResponse response) throws Exception {
        AtomicReference<Seen> seen = new AtomicReference<>();
        filter.doFilter(request, response, new MockFilterChain() {
            @Override
            public void doFilter(jakarta.servlet.ServletRequest req, jakarta.servlet.ServletResponse res) {
                HttpServletRequest http = (HttpServletRequest) req;
                seen.set(new Seen(
                        http.getHeader(CorrelationIdFilter.CORRELATION_ID_HEADER),
                        Collections.list(http.getHeaderNames()),
                        MDC.get(CorrelationIdFilter.CORRELATION_ID_MDC_KEY)));
            }
        });
        return seen.get();
    }

    @Test
    void aMintedIdIsPassedOnAsARequestHeaderSoAProxyForwardsIt() throws Exception {
        var response = new MockHttpServletResponse();
        Seen seen = run(new MockHttpServletRequest("GET", "/api/leaves"), response);
        assertThat(seen.header()).isNotBlank().isEqualTo(seen.mdc());
        assertThat(seen.names()).containsOnlyOnce(CorrelationIdFilter.CORRELATION_ID_HEADER);
        assertThat(response.getHeader(CorrelationIdFilter.CORRELATION_ID_HEADER))
                .isEqualTo(seen.header());
        assertThat(MDC.get(CorrelationIdFilter.CORRELATION_ID_MDC_KEY)).isNull();
    }

    @Test
    void aWellFormedInboundIdIsKept() throws Exception {
        var request = new MockHttpServletRequest("GET", "/api/leaves");
        request.addHeader("x-correlation-id", "leave-approval_42.a");
        Seen seen = run(request, new MockHttpServletResponse());
        assertThat(seen.header()).isEqualTo("leave-approval_42.a");
        assertThat(seen.mdc()).isEqualTo("leave-approval_42.a");
    }

    @Test
    void freeTextIsNotTrustedIntoLogsOrMessages() throws Exception {
        for (String hostile : new String[] {"a b", "id\nFAKE LOG LINE", "x".repeat(65), "{\"json\":1}"}) {
            var request = new MockHttpServletRequest("GET", "/api/leaves");
            request.addHeader(CorrelationIdFilter.CORRELATION_ID_HEADER, hostile);
            Seen seen = run(request, new MockHttpServletResponse());
            assertThat(seen.header()).isNotEqualTo(hostile).matches("[0-9a-f-]{36}");
        }
    }
}
