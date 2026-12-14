package dev.recondesk;

import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.transaction.TransactionException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice(assignableTypes = {DeskController.class, ReviewController.class})
class ApiFailures {
    private static final Logger log = LoggerFactory.getLogger(ApiFailures.class);

    record Failure(String code, UUID incidentId) {}

    // Validation exceptions can contain the complete rejected review text.
    @ExceptionHandler({MethodArgumentNotValidException.class, HttpMessageNotReadableException.class})
    ResponseEntity<Failure> invalidRequest() {
        return ResponseEntity.badRequest().body(new Failure("INVALID_REQUEST", null));
    }

    @ExceptionHandler(ReviewRejected.class)
    void reviewRejected(ReviewRejected rejection, HttpServletResponse response) throws IOException {
        switch (rejection.reason) {
            case MISSING -> response.sendError(HttpServletResponse.SC_NOT_FOUND);
            case CONFLICT -> response.sendError(HttpServletResponse.SC_CONFLICT, "Reload this case");
            case INVALID_OBSERVATION -> response.sendError(HttpServletResponse.SC_BAD_REQUEST, "Select one matching observation");
        }
    }

    // SQL exception messages can include the failing row. Link the client and
    // operator views with a new identifier and a bounded error classification.
    @ExceptionHandler({DataAccessException.class, TransactionException.class})
    ResponseEntity<Failure> storageFailure(RuntimeException failure) {
        UUID incident = UUID.randomUUID();
        log.error("Review storage failure incident={} type={}", incident, failure.getClass().getSimpleName());
        return ResponseEntity.internalServerError().header("X-Incident-Id", incident.toString())
            .body(new Failure("STORAGE_FAILURE", incident));
    }
}
