package com.sahaaya.reservation;

import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sahaaya.idempotency.IdempotencyRepository;
import com.sahaaya.idempotency.StoredResponse;
import com.sahaaya.reservation.api.ReservationResponses;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class IdempotentReservationService {
    private final ReservationService reservations;
    private final IdempotencyRepository keys;
    private final ObjectMapper json;
    private final TransactionTemplate transaction;

    public IdempotentReservationService(ReservationService reservations, IdempotencyRepository keys,
            ObjectMapper json, PlatformTransactionManager manager) {
        this.reservations = reservations;
        this.keys = keys;
        this.json = json;
        transaction = new TransactionTemplate(manager);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    public StoredResponse create(String key, List<RequestedCartLine> lines) {
        var cart = ReservationService.normalize(lines);
        byte[] digest = fingerprint(cart);
        return transaction.execute(tx -> {
            if (!keys.claim(key, digest)) {
                return keys.replay(key, digest).orElseGet(() -> error(409, "IDEMPOTENCY_KEY_CONFLICT"));
            }
            var response = createResponse(cart);
            keys.complete(key, response);
            return response;
        });
    }

    private StoredResponse createResponse(Map<Long, Integer> cart) {
        List<ReservedInventoryLine> plan;
        try {
            plan = reservations.prepare(cart);
        } catch (ReservationException rejection) {
            return switch (rejection.reason()) {
                case UNKNOWN_SKU -> error(400, "UNKNOWN_SKU");
                case INSUFFICIENT_STOCK -> error(409, "OUT_OF_STOCK");
                default -> throw rejection;
            };
        }
        var result = reservations.persistLockedPlan(plan);
        return encode(201, ReservationResponses.Created.from(result), "/reservations/" + result.reservation().id());
    }

    private StoredResponse error(int status, String code) {
        return encode(status, new ReservationResponses.Error(code), null);
    }

    private StoredResponse encode(int status, Object dto, String location) {
        try {
            return new StoredResponse(status, json.writeValueAsBytes(dto), "application/json", location);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Could not serialize reservation response", failure);
        }
    }

    private byte[] fingerprint(Map<Long, Integer> sortedCart) {
        var bytes = ByteBuffer.allocate(sortedCart.size() * (Long.BYTES + Integer.BYTES));
        sortedCart.forEach((sku, quantity) -> bytes.putLong(sku).putInt(quantity));
        try {
            return MessageDigest.getInstance("SHA-256").digest(bytes.array());
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }
}
