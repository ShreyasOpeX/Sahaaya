package com.sahaaya.checkout;

import java.time.Duration;
import java.util.UUID;
import com.sahaaya.idempotency.HttpIdempotency;
import com.sahaaya.order.OrderReader;
import jakarta.validation.Valid;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

@RestController
public class CheckoutController {
    public record Pending(String code, UUID orderId, String statusLocation) {}
    private final CheckoutAcquisition acquisition;
    private final CheckoutKeys keys;
    private final OrderReader orders;
    private final Duration wait;

    public CheckoutController(CheckoutAcquisition acquisition, CheckoutKeys keys, OrderReader orders,
            @Value("${sahaaya.checkout.wait:3s}") Duration wait) {
        this.acquisition = acquisition;
        this.keys = keys;
        this.orders = orders;
        this.wait = wait;
    }

    @PostMapping(value = "/checkout", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<?> checkout(@RequestHeader HttpHeaders headers, @Valid @RequestBody CheckoutRequest request)
            throws InterruptedException {
        var key = HttpIdempotency.key(headers);
        if (key.isEmpty()) return ResponseEntity.badRequest().body(new CheckoutResponses.Error("INVALID_IDEMPOTENCY_KEY"));
        var digest = request.fingerprint();
        var result = acquisition.acquire(key.get(), digest, request);
        long deadline = System.nanoTime() + wait.toNanos();
        while (result.response() == null && System.nanoTime() < deadline) {
            Thread.sleep(Math.min(50, Math.max(1, (deadline - System.nanoTime()) / 1_000_000)));
            result = keys.lookup(key.get(), digest);
        }
        if (result.response() != null) return HttpIdempotency.response(result.response());
        return ResponseEntity.status(503).header("Retry-After", "1")
                .body(new Pending("CHECKOUT_PENDING", result.orderId(), "/orders/" + result.orderId()));
    }

    @GetMapping("/orders/{id}")
    ResponseEntity<?> order(@PathVariable UUID id) {
        var order = orders.fetch(id);
        if (order.isEmpty()) return ResponseEntity.status(404).body(new CheckoutResponses.Error("ORDER_NOT_FOUND"));
        return ResponseEntity.ok(order.get().details());
    }
}
