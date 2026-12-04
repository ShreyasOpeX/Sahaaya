package com.sahaaya.reservation.api;

import com.sahaaya.reservation.ReservationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

@RestControllerAdvice(assignableTypes = ReservationController.class)
class ReservationAdvice {
    private static final Logger log = LoggerFactory.getLogger(ReservationAdvice.class);

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<?> malformed() {
        return error(400, "MALFORMED_JSON");
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    ResponseEntity<?> invalidCart() {
        return error(400, "INVALID_CART");
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    ResponseEntity<?> invalidId() {
        return error(400, "INVALID_RESERVATION_ID");
    }

    @ExceptionHandler(ReservationException.class)
    ResponseEntity<?> rejected(ReservationException failure) {
        if (failure.reason() == ReservationException.Reason.INVALID_CART) {
            return invalidCart();
        }
        return unexpected(failure);
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<?> unexpected(Exception failure) {
        log.error("Reservation request failed", failure);
        return error(500, "RESERVATION_OPERATION_FAILED");
    }

    private ResponseEntity<?> error(int status, String code) {
        return ResponseEntity.status(status).body(new ReservationResponses.Error(code));
    }
}
