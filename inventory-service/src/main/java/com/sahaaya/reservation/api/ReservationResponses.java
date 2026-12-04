package com.sahaaya.reservation.api;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import com.sahaaya.reservation.ReservationResult;
import com.sahaaya.reservation.ReservedInventoryLine;
import com.sahaaya.reservation.persistence.ReservationEntity;
import com.sahaaya.reservation.persistence.ReservationLineEntity;

public final class ReservationResponses {
    private ReservationResponses() {}

    public record Error(String code) {}

    public record Created(UUID reservationId, String status, Instant createdAt, Instant expiresAt,
            List<ReservedInventoryLine> lines) {
        public static Created from(ReservationResult result) {
            var r = result.reservation();
            return new Created(r.id(), r.status().name(), r.createdAt(), r.expiresAt(), result.lines());
        }
    }

    public record Current(UUID reservationId, String status, Instant createdAt, Instant expiresAt,
            Instant expiredAt, boolean checkoutEligible, List<ReservedInventoryLine> lines) {
        static Current from(ReservationEntity r) {
            return new Current(r.id(), r.status(), r.createdAt(), r.expiresAt(), r.expiredAt(), r.checkoutEligible(),
                    r.lines().stream().map(ReservationLineEntity::toLine).toList());
        }
    }
}
