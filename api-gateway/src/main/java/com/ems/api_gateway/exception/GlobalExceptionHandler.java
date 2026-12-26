package com.ems.api_gateway.exception;

import com.ems.common.error.BaseExceptionHandler;
import com.ems.common.error.ErrorResponse;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.client.ResourceAccessException;

@RestControllerAdvice
public class GlobalExceptionHandler extends BaseExceptionHandler {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<ErrorResponse> handleIllegalArgument(
            IllegalArgumentException ex, HttpServletRequest request) {
        return buildResponse(HttpStatus.BAD_REQUEST, "Bad Request", ex.getMessage(), request);
    }

    static final String UPSTREAM_TIMEOUT = "upstream_timeout";
    static final String UPSTREAM_UNAVAILABLE = "upstream_unavailable";

    /**
     * The proxy's client could not get an answer from the routed service: it did not answer
     * within {@code spring.http.clients.read-timeout} (504), or could not be connected to at
     * all (502). Whether the service acted on the request is unknown on a timeout, so the
     * message says so rather than inviting a blind resubmit; the request itself is never
     * retried by the gateway.
     */
    @ExceptionHandler(ResourceAccessException.class)
    public ResponseEntity<ErrorResponse> handleUpstream(ResourceAccessException ex, HttpServletRequest request) {
        if (timedOut(ex)) {
            log.warn("Upstream timed out for {} {}", request.getMethod(), request.getRequestURI());
            return buildResponse(
                    HttpStatus.GATEWAY_TIMEOUT,
                    "Gateway Timeout",
                    "The service did not answer in time. Check whether the change was made before trying again.",
                    request,
                    UPSTREAM_TIMEOUT);
        }
        log.warn(
                "Upstream unreachable for {} {}: {}",
                request.getMethod(),
                request.getRequestURI(),
                ex.getMostSpecificCause().getClass().getSimpleName());
        return buildResponse(
                HttpStatus.BAD_GATEWAY,
                "Bad Gateway",
                "The service is not reachable right now. Try again shortly.",
                request,
                UPSTREAM_UNAVAILABLE);
    }

    private static boolean timedOut(Throwable ex) {
        for (Throwable t = ex; t != null; t = t.getCause()) {
            if (t instanceof java.net.SocketTimeoutException || t instanceof java.net.http.HttpTimeoutException) {
                return true;
            }
        }
        return false;
    }

    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<ErrorResponse> handleIllegalState(IllegalStateException ex, HttpServletRequest request) {
        return buildResponse(HttpStatus.CONFLICT, "Conflict", ex.getMessage(), request);
    }
}
