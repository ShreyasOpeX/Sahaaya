package com.sahaaya.idempotency;

import java.net.URI;
import java.util.Optional;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

public final class HttpIdempotency {
    private HttpIdempotency() {}

    public static Optional<String> key(HttpHeaders headers) {
        var values = headers.get("Idempotency-Key");
        if (values == null || values.size() != 1) return Optional.empty();
        var key = values.getFirst();
        return key.isBlank() || key.codePointCount(0, key.length()) > 128 ? Optional.empty() : Optional.of(key);
    }

    public static ResponseEntity<byte[]> response(StoredResponse result) {
        var builder = ResponseEntity.status(result.status()).contentType(MediaType.parseMediaType(result.contentType()));
        if (result.location() != null) builder.location(URI.create(result.location()));
        return builder.body(result.body());
    }
}
