package com.sahaaya.checkout;

import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

@RestControllerAdvice(assignableTypes = CheckoutController.class)
class CheckoutAdvice {
    @ExceptionHandler({CheckoutRequest.InvalidDestination.class, MethodArgumentNotValidException.class,
            MethodArgumentTypeMismatchException.class, HttpMessageNotReadableException.class})
    ResponseEntity<?> invalid() {
        return ResponseEntity.badRequest().body(new CheckoutResponses.Error("INVALID_CHECKOUT_REQUEST"));
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<?> unavailable(Exception ex) {
        if (ex instanceof InterruptedException) Thread.currentThread().interrupt();
        LoggerFactory.getLogger(CheckoutAdvice.class).error("Checkout request interrupted or unavailable", ex);
        return ResponseEntity.status(503).header("Retry-After", "1")
                .body(new CheckoutResponses.Error("CHECKOUT_UNAVAILABLE"));
    }
}
