package com.blinkut.inventory.api;

import com.blinkut.inventory.service.EvaluationService;
import com.blinkut.inventory.service.ReservationService;
import java.util.Map;
import java.util.TreeMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionTimedOutException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

@RestControllerAdvice
public class ApiExceptionHandler extends ResponseEntityExceptionHandler {
    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    @ExceptionHandler(ReservationBuyer.Unauthenticated.class)
    ResponseEntity<ApiError> unauthorized() {
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                .header(HttpHeaders.WWW_AUTHENTICATE, "Bearer")
                .body(new ApiError("UNAUTHENTICATED", "A valid bearer token is required."));
    }

    @ExceptionHandler(ReservationController.InvalidKey.class)
    ResponseEntity<ApiError> invalidKey() {
        return ResponseEntity.badRequest().body(new ApiError("VALIDATION_FAILED", "Invalid request.",
                Map.of("Idempotency-Key", "Supply one nonblank key of up to 128 characters.")));
    }

    @ExceptionHandler(EvaluationService.ActiveReservations.class)
    ResponseEntity<ApiError> activeReservations() {
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(new ApiError("ACTIVE_RESERVATIONS", "Use a fresh product or settle existing holds first."));
    }

    @ExceptionHandler(ReservationService.StockUnavailable.class)
    ResponseEntity<ApiError> unavailable() {
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(new ApiError("SOLD_OUT", "Insufficient stock for this quantity."));
    }

    @ExceptionHandler(ReservationService.IdempotencyConflict.class)
    ResponseEntity<ApiError> conflict() {
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(new ApiError("IDEMPOTENCY_CONFLICT", "Key already used for another request."));
    }

    @ExceptionHandler(ReservationService.ReservationNotFound.class)
    ResponseEntity<ApiError> notFound() {
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .body(new ApiError("RESERVATION_NOT_FOUND", "Reservation not found."));
    }

    @ExceptionHandler(ReservationController.Busy.class)
    ResponseEntity<ApiError> busy() {
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                .header(HttpHeaders.RETRY_AFTER, "1")
                .body(new ApiError("OVERLOADED", "Reservation capacity reached."));
    }

    @ExceptionHandler({TransientDataAccessException.class, DataAccessResourceFailureException.class,
            CannotCreateTransactionException.class, TransactionTimedOutException.class})
    ResponseEntity<ApiError> databaseUnavailable(Exception ex) {
        log.warn("Inventory database unavailable: {}", ex.getClass().getSimpleName());
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(new ApiError("SERVICE_UNAVAILABLE", "Inventory temporarily unavailable."));
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<ApiError> unexpected(Exception ex) {
        log.error("Unhandled inventory request failure", ex);
        return ResponseEntity.internalServerError().body(new ApiError("INTERNAL_ERROR", "Request failed."));
    }

    @Override
    protected ResponseEntity<Object> handleExceptionInternal(Exception ex, Object body, HttpHeaders headers,
                                                             HttpStatusCode status, WebRequest request) {
        ApiError error;
        if (ex instanceof MethodArgumentNotValidException invalid) {
            Map<String, String> fields = new TreeMap<>();
            invalid.getBindingResult().getFieldErrors().forEach(field -> {
                String name = switch (field.getField()) {
                    case "storeId" -> "store_id";
                    case "productId" -> "product_id";
                    default -> field.getField();
                };
                fields.putIfAbsent(name, field.getDefaultMessage() == null ? "Invalid value." : field.getDefaultMessage());
            });
            error = new ApiError("VALIDATION_FAILED", "Invalid request.", fields);
        } else if (ex instanceof HttpMessageNotReadableException) {
            error = new ApiError("INVALID_JSON", "Check JSON fields, data types and coordinate ranges.");
        } else {
            HttpStatus known = HttpStatus.resolve(status.value());
            error = known == null ? new ApiError("HTTP_ERROR", "Request failed.")
                    : new ApiError(known.name(), known.getReasonPhrase());
        }
        // Preserve framework response headers such as Allow on a 405.
        return super.handleExceptionInternal(ex, error, headers, status, request);
    }
}
