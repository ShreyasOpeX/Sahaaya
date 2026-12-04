package com.sahaaya.checkout;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sahaaya.idempotency.StoredResponse;
import org.springframework.stereotype.Component;

@Component
public class CheckoutResponses {
    public record Error(String code) {}
    private final ObjectMapper json;

    public CheckoutResponses(ObjectMapper json) { this.json = json; }

    public StoredResponse error(int status, String code) {
        return encode(status, new Error(code), null);
    }

    public StoredResponse encode(int status, Object value, String location) {
        try {
            return new StoredResponse(status, json.writeValueAsBytes(value), "application/json", location);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Checkout serialization failed", ex);
        }
    }
}
