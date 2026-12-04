package com.sahaaya.checkout.saga;

import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import com.sahaaya.checkout.saga.SagaWork.State;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class SagaLeases {
    private final JdbcTemplate jdbc;
    private final long leaseMillis;
    private final long baseMillis;
    private final long maxMillis;

    public SagaLeases(JdbcTemplate jdbc, @Value("${sahaaya.checkout.lease:15s}") Duration lease,
            @Value("${sahaaya.checkout.backoff:250ms}") Duration base,
            @Value("${sahaaya.checkout.max-backoff:30s}") Duration max) {
        this.jdbc = jdbc;
        leaseMillis = lease.toMillis();
        baseMillis = base.toMillis();
        maxMillis = max.toMillis();
        if (leaseMillis < 1 || baseMillis < 1 || maxMillis < baseMillis)
            throw new IllegalArgumentException("Invalid checkout lease or backoff");
    }

    @Transactional
    public Optional<SagaWork> claim(UUID owner) {
        return jdbc.query("""
                WITH candidate AS (
                    SELECT id FROM checkout_saga WHERE state IN
                        ('PAYMENT_PENDING','PAYMENT_UNKNOWN','PAYMENT_PAID','REFUND_PENDING','REFUND_UNKNOWN')
                      AND next_attempt_at <= statement_timestamp()
                      AND (lease_until IS NULL OR lease_until <= statement_timestamp())
                    ORDER BY next_attempt_at,id LIMIT 1 FOR UPDATE SKIP LOCKED
                ), claimed AS (
                    UPDATE checkout_saga s SET lease_owner=?, lease_until=clock_timestamp()+?*interval '1 ms',
                        fence=fence+1, updated_at=clock_timestamp()
                    FROM candidate WHERE s.id=candidate.id RETURNING s.*
                )
                SELECT c.*, o.total_amount_minor_units, o.currency, o.latitude, o.longitude
                FROM claimed c JOIN customer_order o ON o.id=c.id
                """, (rs, n) -> new SagaWork(rs.getObject("id", UUID.class), rs.getObject("reservation_id", UUID.class),
                State.valueOf(rs.getString("state")), owner, rs.getLong("fence"), rs.getInt("retry_count"),
                rs.getObject("charge_key", UUID.class), rs.getObject("refund_key", UUID.class),
                rs.getLong("total_amount_minor_units"), rs.getString("currency"), rs.getBigDecimal("latitude"),
                rs.getBigDecimal("longitude")), owner, leaseMillis).stream().findFirst();
    }

    boolean lockValid(SagaWork w) {
        return !jdbc.queryForList("""
                SELECT id FROM checkout_saga WHERE id=? AND state=? AND lease_owner=? AND fence=?
                    AND lease_until > clock_timestamp() FOR UPDATE
                """, UUID.class, w.id(), w.state().name(), w.owner(), w.fence()).isEmpty();
    }

    // The predicate also fences a lease that expires during a lock wait in the result transaction.
    void finish(SagaWork w, State next, String chargeRef, String refundRef, String error, long delay) {
        int n = jdbc.update("""
                UPDATE checkout_saga SET state=?,charge_reference=coalesce(?,charge_reference),
                    refund_reference=coalesce(?,refund_reference),last_error=?,
                    retry_count=CASE WHEN ? THEN least(retry_count,2147483646)+1 ELSE 0 END,
                    next_attempt_at=clock_timestamp()+?*interval '1 ms', updated_at=clock_timestamp(),
                    lease_owner=NULL, lease_until=NULL
                WHERE id=? AND state=? AND lease_owner=? AND fence=? AND lease_until > clock_timestamp()
                """, next.name(), chargeRef, refundRef, error, delay > 0, delay,
                w.id(), w.state().name(), w.owner(), w.fence());
        if (n != 1) throw new StaleLease();
    }

    @Transactional
    public void defer(SagaWork w, State state, String classification) {
        if (!lockValid(w)) return;
        long delay = baseMillis;
        for (int i = 0; i < w.retries() && delay < maxMillis; i++)
            delay = delay > maxMillis / 2 ? maxMillis : delay * 2;
        finish(w, state, null, null, classification, delay);
    }

    static class StaleLease extends RuntimeException {}
}
