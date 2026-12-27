package io.paymentledger.common;

import java.sql.SQLException;
import java.util.Map;

import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
class ApiErrorHandler {

    @ExceptionHandler(ApiError.class)
    ResponseEntity<Map<String, String>> apiError(ApiError error) {
        return ResponseEntity.status(error.status())
                .body(Map.of("error", error.code(), "message", error.getMessage()));
    }

    /** The database's own refusal to let a balance go below zero. */
    @ExceptionHandler(DataAccessException.class)
    ResponseEntity<Map<String, String>> database(DataAccessException error) {
        if (error.getMostSpecificCause() instanceof SQLException cause && "LG001".equals(cause.getSQLState())) {
            return ResponseEntity.status(422)
                    .body(Map.of("error", "insufficient_balance",
                            "message", "The merchant's balance is too low for this"));
        }
        throw error;
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    ResponseEntity<Map<String, String>> invalid(MethodArgumentNotValidException error) {
        String field = error.getBindingResult().getFieldErrors().stream()
                .map(f -> f.getField() + " " + f.getDefaultMessage())
                .findFirst()
                .orElse("invalid request");
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(Map.of("error", "invalid_request", "message", field));
    }
}
