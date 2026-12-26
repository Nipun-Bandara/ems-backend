package com.ems.common.storage;

import com.ems.common.error.ErrorResponse;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import software.amazon.awssdk.core.exception.SdkClientException;

/**
 * Turns an object store that could not be reached in time (connect, read, pool wait or overall
 * call timeout, see {@link StorageProperties.Http}) into a 503 with code {@code
 * storage_unavailable}, rather than the generic 500 a request would otherwise end in. Nothing
 * was stored or changed when this is thrown, so the client may simply try again.
 *
 * <p>Only {@link SdkClientException} — the SDK never reached an answer. An error the store
 * did return ({@code S3Exception}) is the calling service's to interpret.
 */
@RestControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE)
public class StorageExceptionAdvice {
    public static final String CODE = "storage_unavailable";
    private static final Logger log = LoggerFactory.getLogger(StorageExceptionAdvice.class);

    @ExceptionHandler(SdkClientException.class)
    public ResponseEntity<ErrorResponse> unavailable(SdkClientException ex, HttpServletRequest request) {
        // Class name only: SDK messages can carry bucket and object keys.
        log.warn(
                "Object storage call failed for {}: {}",
                request.getRequestURI(),
                ex.getClass().getSimpleName());
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(ErrorResponse.of(
                        HttpStatus.SERVICE_UNAVAILABLE.value(),
                        "Service Unavailable",
                        "File storage is not responding. Nothing was changed; try again shortly.",
                        request.getRequestURI(),
                        CODE));
    }
}
