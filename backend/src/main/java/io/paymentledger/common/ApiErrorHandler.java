package io.paymentledger.common;

import java.sql.SQLException;
import java.util.Locale;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.TypeMismatchException;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

/** Every refusal has the same shape: {"error": "a_code", "message": "words"}. */
@RestControllerAdvice
class ApiErrorHandler extends ResponseEntityExceptionHandler {
    private static final Logger log = LoggerFactory.getLogger(ApiErrorHandler.class);

    @ExceptionHandler(ApiError.class)
    ResponseEntity<Object> apiError(ApiError error) {
        return ResponseEntity.status(error.status())
                .body(Map.of("error", error.code(), "message", error.getMessage()));
    }

    /** The database's own refusal to let a balance go below zero. */
    @ExceptionHandler(DataAccessException.class)
    ResponseEntity<Object> database(DataAccessException error) {
        if (error.getMostSpecificCause() instanceof SQLException cause && "LG001".equals(cause.getSQLState())) {
            return ResponseEntity.status(422)
                    .body(Map.of("error", "insufficient_balance",
                            "message", "The merchant's balance is too low for this"));
        }
        return unexpected(error);
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<Object> unexpected(Exception error) {
        log.error("Request failed", error);
        return ResponseEntity.status(500)
                .body(Map.of("error", "internal_error",
                        "message", "Something went wrong on our side. It is safe to repeat a request "
                                + "with the same Idempotency-Key"));
    }

    /** The refusals Spring makes itself: bad JSON, a missing header, an unknown address. */
    @Override
    protected ResponseEntity<Object> handleExceptionInternal(Exception error, Object body, HttpHeaders headers,
            HttpStatusCode status, WebRequest request) {
        String code = status.value() == 400
                ? "invalid_request"
                : HttpStatus.valueOf(status.value()).name().toLowerCase(Locale.ROOT);
        String message = switch (error) {
            case MethodArgumentNotValidException invalid -> invalid.getBindingResult().getFieldErrors().stream()
                    .map(field -> field.getField() + " " + field.getDefaultMessage())
                    .findFirst()
                    .orElse("The request is not valid");
            case MissingRequestHeaderException missing -> "Missing header: " + missing.getHeaderName();
            case TypeMismatchException mismatch -> "The id in the address is not valid";
            case HttpMessageNotReadableException unreadable ->
                    "Send a JSON object with the right types. Amounts are whole numbers of paise";
            default -> switch (status.value()) {
                case 404 -> "No such address";
                case 405 -> "That method is not allowed at this address";
                case 415 -> "Send the body as application/json";
                default -> "The request could not be handled";
            };
        };
        return ResponseEntity.status(status).headers(headers).body(Map.of("error", code, "message", message));
    }
}
