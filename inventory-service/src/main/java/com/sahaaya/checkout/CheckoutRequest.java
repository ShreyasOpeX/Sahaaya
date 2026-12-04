package com.sahaaya.checkout;

import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.UUID;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

public record CheckoutRequest(@NotNull UUID reservationId, @Valid @NotNull Destination destination) {
    public record Destination(@NotNull @DecimalMin("-90") @DecimalMax("90") BigDecimal latitude,
            @NotNull @DecimalMin("-180") @DecimalMax("180") BigDecimal longitude) {}

    public byte[] fingerprint() {
        // Reject sub-microdegree precision instead of merging distinct submitted destinations.
        int lat = microdegrees(destination.latitude());
        int lon = microdegrees(destination.longitude());
        var input = ByteBuffer.allocate(24).putLong(reservationId.getMostSignificantBits())
                .putLong(reservationId.getLeastSignificantBits()).putInt(lat).putInt(lon);
        try {
            return MessageDigest.getInstance("SHA-256").digest(input.array());
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static int microdegrees(BigDecimal coordinate) {
        var canonical = coordinate.stripTrailingZeros();
        if (canonical.scale() > 6) throw new InvalidDestination();
        return canonical.movePointRight(6).intValueExact();
    }

    public static class InvalidDestination extends RuntimeException {}
}
