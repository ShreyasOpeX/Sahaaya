package com.sahaaya.reservation;

import java.util.List;

public record ReservationResult(Reservation reservation, List<ReservedInventoryLine> lines) {
    public ReservationResult {
        lines = List.copyOf(lines);
    }
}
