package com.sahaaya.reservation.api;

import java.net.URI;
import java.util.List;
import java.util.UUID;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import com.sahaaya.reservation.IdempotentReservationService;
import com.sahaaya.reservation.RequestedCartLine;
import com.sahaaya.reservation.persistence.ReservationReader;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/reservations")
class ReservationController {
    record Cart(@NotNull List<RequestedCartLine> lines) {}

    private final IdempotentReservationService service;
    private final ReservationReader reader;

    ReservationController(IdempotentReservationService service, ReservationReader reader) {
        this.service = service;
        this.reader = reader;
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<?> create(@RequestHeader HttpHeaders headers, @Valid @RequestBody Cart cart) {
        var keys = headers.get("Idempotency-Key");
        if (keys == null || keys.size() != 1 || keys.getFirst().isBlank()
                || keys.getFirst().codePointCount(0, keys.getFirst().length()) > 128) {
            return ResponseEntity.badRequest().body(new ReservationResponses.Error("INVALID_IDEMPOTENCY_KEY"));
        }
        var result = service.create(keys.getFirst(), cart.lines());
        var response = ResponseEntity.status(result.status()).contentType(MediaType.parseMediaType(result.contentType()));
        if (result.location() != null) {
            response.location(URI.create(result.location()));
        }
        return response.body(result.body());
    }

    @GetMapping("/{id}")
    ResponseEntity<?> get(@PathVariable UUID id) {
        var reservation = reader.fetch(id);
        if (reservation.isEmpty()) {
            return ResponseEntity.status(404).body(new ReservationResponses.Error("RESERVATION_NOT_FOUND"));
        }
        return ResponseEntity.ok(ReservationResponses.Current.from(reservation.get()));
    }
}
