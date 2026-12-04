package com.sahaaya.checkout.saga;

import java.math.BigDecimal;
import java.util.UUID;

public record SagaWork(UUID id, UUID reservationId, State state, UUID owner, long fence, int retries,
        UUID chargeKey, UUID refundKey, long amount, String currency, BigDecimal latitude, BigDecimal longitude) {
    public enum State {
        PAYMENT_PENDING, PAYMENT_UNKNOWN, PAYMENT_PAID, REFUND_PENDING, REFUND_UNKNOWN,
        CONFIRMED, PAYMENT_DECLINED, COMPENSATED
    }
}
