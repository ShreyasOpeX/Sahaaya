package com.sahaaya.reservation;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Repository;

@Repository
public class ReservationRepository {
    private final JdbcTemplate jdbc;

    private final long lifetimeMillis;

    public ReservationRepository(JdbcTemplate jdbc, @Value("${sahaaya.reservation.lifetime:5m}") Duration lifetime) {
        this.jdbc = jdbc;
        this.lifetimeMillis = lifetime.toMillis();
        if (lifetimeMillis < 1) {
            throw new IllegalArgumentException("Reservation lifetime must be at least one millisecond");
        }
    }

    ReservationResult save(List<ReservedInventoryLine> lines) {
        var reservation = jdbc.queryForObject("""
                INSERT INTO reservation (id, status, created_at, expires_at)
                SELECT ?, 'HELD', t, t + ? * interval '1 millisecond' FROM (SELECT clock_timestamp() AS t) stamp
                RETURNING id, status, created_at, expires_at
                """, this::header, UUID.randomUUID(), lifetimeMillis);
        jdbc.batchUpdate("""
                INSERT INTO reservation_line (reservation_id, sku_id, node_id, quantity)
                VALUES (?, ?, ?, ?)
                """, lines, 256, (statement, line) -> {
                    statement.setObject(1, reservation.id());
                    statement.setLong(2, line.skuId());
                    statement.setLong(3, line.nodeId());
                    statement.setInt(4, line.quantity());
                });
        return new ReservationResult(reservation, lines);
    }

    public Optional<ReservationResult> find(UUID id) {
        var headers = jdbc.query("SELECT id, status, created_at, expires_at FROM reservation WHERE id = ?",
                this::header, id);
        return headers.stream().findFirst().map(reservation -> new ReservationResult(reservation,
                jdbc.query("""
                        SELECT sku_id, node_id, quantity FROM reservation_line
                        WHERE reservation_id = ? ORDER BY sku_id, node_id
                        """, (row, index) -> new ReservedInventoryLine(row.getLong("sku_id"),
                        row.getLong("node_id"), row.getInt("quantity")), id)));
    }

    private Reservation header(ResultSet row, int index) throws SQLException {
        return new Reservation(row.getObject("id", UUID.class), Reservation.Status.valueOf(row.getString("status")),
                row.getTimestamp("created_at").toInstant(), row.getTimestamp("expires_at").toInstant());
    }
}
