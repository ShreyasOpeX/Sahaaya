package com.sahaaya.order;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

public record OrderDetails(UUID orderId, UUID reservationId, String status, String paymentStatus,
        long totalAmountMinorUnits, String currency, Destination destination, long shipmentCount, List<Line> lines) {
    public record Destination(BigDecimal latitude, BigDecimal longitude) {}
    public record Line(long skuId, long nodeId, int quantity, long unitPriceMinorUnits) {}

    public OrderDetails(UUID id, UUID reservationId, String status, String paymentStatus, long amount,
            String currency, Destination destination, List<Line> lines) {
        this(id, reservationId, status, paymentStatus, amount, currency, destination,
                lines.stream().map(Line::nodeId).distinct().count(), List.copyOf(lines));
    }
}
