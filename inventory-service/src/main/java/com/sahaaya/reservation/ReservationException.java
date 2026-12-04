package com.sahaaya.reservation;

public class ReservationException extends RuntimeException {
    public enum Reason { INVALID_CART, UNKNOWN_SKU, INSUFFICIENT_STOCK, INVALID_INVENTORY_STATE }

    private final Reason reason;

    public ReservationException(Reason reason, String message) {
        super(message);
        this.reason = reason;
    }

    public Reason reason() {
        return reason;
    }
}
