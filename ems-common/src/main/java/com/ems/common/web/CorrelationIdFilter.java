package com.ems.common.web;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.MDC;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Propagates a correlation id across services: reuses an inbound {@code X-Correlation-Id}
 * or mints one, exposes it to logging through the SLF4J {@link MDC}, and echoes it back on
 * the response so callers can quote it.
 *
 * <p>The request is passed on with the header set to the id in use, so a proxy (the gateway)
 * forwards the id it minted rather than letting the next service mint a different one. An
 * inbound id that is not a short token of letters, digits, dots, dashes and underscores is
 * replaced: it ends up in every log line and on every message, so it is not free text.
 */
public class CorrelationIdFilter extends OncePerRequestFilter {

    public static final String CORRELATION_ID_HEADER = "X-Correlation-Id";
    public static final String CORRELATION_ID_MDC_KEY = "correlationId";

    private static final Pattern SAFE_ID = Pattern.compile("[A-Za-z0-9._-]{1,64}");

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        String correlationId = request.getHeader(CORRELATION_ID_HEADER);
        if (correlationId == null || !SAFE_ID.matcher(correlationId).matches()) {
            correlationId = UUID.randomUUID().toString();
        }

        MDC.put(CORRELATION_ID_MDC_KEY, correlationId);
        // Set before the chain runs: the response may already be committed once it returns.
        response.setHeader(CORRELATION_ID_HEADER, correlationId);

        try {
            filterChain.doFilter(new CorrelatedRequest(request, correlationId), response);
        } finally {
            MDC.remove(CORRELATION_ID_MDC_KEY);
        }
    }

    /** Presents {@value #CORRELATION_ID_HEADER} as the id in use, whatever the client sent. */
    private static final class CorrelatedRequest extends HttpServletRequestWrapper {

        private final String correlationId;

        CorrelatedRequest(HttpServletRequest request, String correlationId) {
            super(request);
            this.correlationId = correlationId;
        }

        @Override
        public String getHeader(String name) {
            return CORRELATION_ID_HEADER.equalsIgnoreCase(name) ? correlationId : super.getHeader(name);
        }

        @Override
        public Enumeration<String> getHeaders(String name) {
            return CORRELATION_ID_HEADER.equalsIgnoreCase(name)
                    ? Collections.enumeration(Set.of(correlationId))
                    : super.getHeaders(name);
        }

        @Override
        public Enumeration<String> getHeaderNames() {
            Set<String> names = new LinkedHashSet<>();
            Enumeration<String> original = super.getHeaderNames();
            while (original != null && original.hasMoreElements()) {
                String name = original.nextElement();
                if (!CORRELATION_ID_HEADER.equalsIgnoreCase(name)) {
                    names.add(name);
                }
            }
            names.add(CORRELATION_ID_HEADER);
            return Collections.enumeration(names);
        }
    }
}
