package com.sahaaya.reservation;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;

import static org.assertj.core.api.Assertions.assertThat;

final class InventoryInvariants {
    private InventoryInvariants() {}

    static void verify(JdbcTemplate jdbc, Map<UUID, Map<Long, Integer>> expectedCarts) {
        jdbc.query("""
                SELECT i.*, COALESCE(holds.units, 0) AS held
                FROM inventory i LEFT JOIN (
                    SELECT l.sku_id, l.node_id, sum(l.quantity) AS units
                    FROM reservation_line l JOIN reservation r ON r.id = l.reservation_id
                    WHERE r.status = 'HELD' GROUP BY l.sku_id, l.node_id
                ) holds USING (sku_id, node_id)
                """, (RowCallbackHandler) row -> {
            long initial = row.getLong("initial_quantity");
            long available = row.getLong("available_quantity");
            long reserved = row.getLong("reserved_quantity");
            long sold = row.getLong("sold_quantity");
            long safety = row.getLong("safety_stock");
            assertThat(safety).isNotNegative();
            assertThat(available).isGreaterThanOrEqualTo(safety);
            assertThat(reserved).isNotNegative().isEqualTo(row.getLong("held"));
            assertThat(sold).isNotNegative();
            assertThat(initial).isNotNegative().isEqualTo(available + reserved + sold);
        });
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM reservation_line l
                LEFT JOIN inventory i USING (sku_id, node_id)
                LEFT JOIN reservation r ON r.id = l.reservation_id
                WHERE i.sku_id IS NULL OR r.id IS NULL
                """, Long.class)).isZero();

        var headers = jdbc.queryForList("SELECT id FROM reservation", UUID.class);
        assertThat(headers).containsExactlyInAnyOrderElementsOf(expectedCarts.keySet());
        var actual = new HashMap<UUID, Map<Long, Integer>>();
        jdbc.query("""
                SELECT reservation_id, sku_id, sum(quantity) AS units FROM reservation_line
                GROUP BY reservation_id, sku_id
                """, (RowCallbackHandler) row -> actual
                .computeIfAbsent(row.getObject("reservation_id", UUID.class), ignored -> new HashMap<>())
                .put(row.getLong("sku_id"), Math.toIntExact(row.getLong("units"))));
        assertThat(actual).isEqualTo(expectedCarts);
    }
}
