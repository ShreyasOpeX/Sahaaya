package com.sahaaya.reservation.expiry;

import java.util.UUID;
import com.sahaaya.reservation.ReservedInventoryLine;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ExpirationProcessor {
    private final JdbcTemplate jdbc;

    public ExpirationProcessor(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public boolean expireOne() {
        var due = jdbc.queryForList("""
                SELECT id FROM reservation WHERE status = 'HELD' AND expires_at <= statement_timestamp()
                ORDER BY expires_at, id LIMIT 1 FOR UPDATE SKIP LOCKED
                """, UUID.class);
        if (due.isEmpty()) {
            return false;
        }
        UUID id = due.getFirst();
        var lines = jdbc.query("""
                SELECT i.sku_id, i.node_id, l.quantity FROM reservation_line l
                JOIN inventory i USING (sku_id, node_id) WHERE l.reservation_id = ?
                ORDER BY i.sku_id, i.node_id FOR UPDATE OF i
                """, (row, n) -> new ReservedInventoryLine(row.getLong(1), row.getLong(2), row.getInt(3)), id);
        if (lines.isEmpty()) {
            throw new IllegalStateException("Missing ownership lines for " + id);
        }
        for (var line : lines) {
            int changed = jdbc.update("""
                    UPDATE inventory SET available_quantity = available_quantity + ?, reserved_quantity = reserved_quantity - ?
                    WHERE sku_id = ? AND node_id = ? AND ? > 0 AND reserved_quantity >= ?
                    """, line.quantity(), line.quantity(), line.skuId(), line.nodeId(), line.quantity(), line.quantity());
            if (changed != 1) {
                throw new IllegalStateException("Cannot release inventory held by " + id);
            }
        }
        if (jdbc.update("""
                UPDATE reservation SET status = 'EXPIRED', expired_at = clock_timestamp()
                WHERE id = ? AND status = 'HELD' AND expires_at <= statement_timestamp()
                """, id) != 1) {
            throw new IllegalStateException("Cannot expire reservation " + id);
        }
        return true;
    }
}
