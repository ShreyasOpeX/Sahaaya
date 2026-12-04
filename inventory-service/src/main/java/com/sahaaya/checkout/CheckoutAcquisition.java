package com.sahaaya.checkout;

import java.math.BigDecimal;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class CheckoutAcquisition {
    private final JdbcTemplate jdbc;
    private final CheckoutKeys keys;
    private final CheckoutResponses responses;

    public CheckoutAcquisition(JdbcTemplate jdbc, CheckoutKeys keys, CheckoutResponses responses) {
        this.jdbc = jdbc;
        this.keys = keys;
        this.responses = responses;
    }

    private record Quote(BigDecimal total, String prices) {}

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public CheckoutKeys.Result acquire(String key, byte[] digest, CheckoutRequest request) {
        jdbc.execute("SET LOCAL lock_timeout = '2s'");
        UUID id = UUID.randomUUID();
        if (!keys.claim(key, digest, id)) return keys.lookup(key, digest);

        UUID reservation = request.reservationId();
        var states = jdbc.queryForList("SELECT status FROM reservation WHERE id=? FOR UPDATE", String.class, reservation);
        if (states.isEmpty()) return reject(key, 404, "RESERVATION_NOT_FOUND");
        if (states.getFirst().equals("EXPIRED")) return reject(key, 409, "RESERVATION_EXPIRED");
        if (!states.getFirst().equals("HELD")) return reject(key, 409, "RESERVATION_ALREADY_OWNED");
        // This is a new statement after the header lock wait, so the deadline uses current database time.
        if (jdbc.queryForObject("SELECT expires_at <= clock_timestamp() FROM reservation WHERE id=?",
                Boolean.class, reservation)) return reject(key, 409, "RESERVATION_EXPIRED");
        var quote = jdbc.queryForObject("""
                SELECT sum(l.quantity::numeric*s.price_minor_units) AS total,
                       jsonb_object_agg(l.sku_id::text,s.price_minor_units)::text AS prices
                FROM reservation_line l JOIN sku s ON s.id=l.sku_id WHERE l.reservation_id=?
                """, (rs, n) -> new Quote(rs.getBigDecimal("total"), rs.getString("prices")), reservation);
        long amount;
        try {
            amount = quote.total().longValueExact();
        } catch (ArithmeticException overflow) {
            return reject(key, 400, "AMOUNT_OVERFLOW");
        }
        if (jdbc.update("""
                UPDATE reservation SET status='CHECKOUT_IN_PROGRESS'
                WHERE id=? AND status='HELD' AND expires_at > clock_timestamp()
                """, reservation) != 1) return reject(key, 409, "RESERVATION_EXPIRED");

        var destination = request.destination();
        jdbc.update("""
                INSERT INTO customer_order(id,reservation_id,status,total_amount_minor_units,currency,latitude,longitude)
                VALUES (?,?,'PENDING',?,'INR',?,?)
                """, id, reservation, amount, destination.latitude(), destination.longitude());
        jdbc.update("""
                INSERT INTO checkout_saga(id,reservation_id,state,price_by_sku,charge_key,refund_key)
                VALUES (?,?,'PAYMENT_PENDING',?::jsonb,?,?)
                """, id, reservation, quote.prices(), UUID.randomUUID(), UUID.randomUUID());
        return new CheckoutKeys.Result(id, null);
    }

    private CheckoutKeys.Result reject(String key, int status, String code) {
        var result = responses.error(status, code);
        keys.complete(key, null, result);
        return new CheckoutKeys.Result(null, result);
    }
}
