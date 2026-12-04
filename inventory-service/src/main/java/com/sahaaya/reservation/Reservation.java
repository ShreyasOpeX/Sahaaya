package com.sahaaya.reservation;

import java.time.Instant;
import java.util.UUID;

public record Reservation(UUID id, Status status, Instant createdAt, Instant expiresAt) {
    public enum Status { HELD, EXPIRED, CHECKOUT_IN_PROGRESS, CONFIRMED, RELEASED }
}
