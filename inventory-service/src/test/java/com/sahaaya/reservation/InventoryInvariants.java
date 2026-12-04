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
        verifyLedger(jdbc);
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

    static void verifyLedger(JdbcTemplate jdbc) {
        jdbc.query("""
                SELECT i.*, COALESCE(holds.units, 0) AS held
                FROM inventory i LEFT JOIN (
                    SELECT l.sku_id, l.node_id, sum(l.quantity) AS units
                    FROM reservation_line l JOIN reservation r ON r.id = l.reservation_id
                    WHERE r.status IN ('HELD','CHECKOUT_IN_PROGRESS') GROUP BY l.sku_id, l.node_id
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

        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM idempotency_record k LEFT JOIN checkout_saga s ON s.id=k.saga_id
                WHERE k.execution_status <> 'COMPLETED' AND (k.operation_scope <> 'CHECKOUT' OR s.id IS NULL
                    OR s.state IN ('CONFIRMED','PAYMENT_DECLINED','COMPENSATED'))
                """, Long.class)).isZero();
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM customer_order o JOIN reservation r ON r.id=o.reservation_id
                LEFT JOIN checkout_saga s ON s.id=o.id LEFT JOIN idempotency_record k ON k.saga_id=s.id
                WHERE s.id IS NULL OR k.saga_id IS NULL OR CASE o.status
                    WHEN 'CONFIRMED' THEN r.status <> 'CONFIRMED' OR s.payment_status <> 'PAID'
                        OR s.state <> 'CONFIRMED' OR k.http_status IS DISTINCT FROM 201
                        OR (convert_from(k.response_body,'UTF8')::jsonb->>'orderId') IS DISTINCT FROM o.id::text
                    WHEN 'PENDING' THEN r.status <> 'CHECKOUT_IN_PROGRESS' OR k.execution_status <> 'IN_PROGRESS'
                    ELSE r.status <> 'RELEASED' OR o.status <> s.state OR k.execution_status <> 'COMPLETED'
                        OR (o.status='COMPENSATED' AND s.payment_status <> 'REFUNDED')
                        OR (o.status='PAYMENT_DECLINED' AND s.payment_status <> 'DECLINED') END
                """, Long.class)).isZero();
        // Fixtures start with zero sold stock. Compare every confirmed position to its original ownership and price.
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM inventory i WHERE i.sold_quantity <> (
                    SELECT coalesce(sum(l.quantity),0) FROM order_line l JOIN customer_order o ON o.id=l.order_id
                    WHERE o.status='CONFIRMED' AND l.sku_id=i.sku_id AND l.node_id=i.node_id)
                """, Long.class)).isZero();
        assertThat(jdbc.queryForObject("""
                WITH expected AS (
                    SELECT o.id AS order_id,l.sku_id,sum(l.quantity) AS quantity,
                           (s.price_by_sku->>l.sku_id::text)::bigint AS price
                    FROM customer_order o JOIN checkout_saga s ON s.id=o.id
                    JOIN reservation_line l ON l.reservation_id=o.reservation_id WHERE o.status='CONFIRMED'
                    GROUP BY o.id,l.sku_id,s.price_by_sku
                ), actual AS (SELECT order_id,sku_id,sum(quantity) quantity,min(unit_price_minor_units) lo,
                    max(unit_price_minor_units) hi FROM order_line GROUP BY order_id,sku_id)
                SELECT count(*) FROM expected e FULL JOIN actual l USING(order_id,sku_id)
                WHERE e.quantity IS DISTINCT FROM l.quantity OR e.price IS DISTINCT FROM l.lo OR e.price IS DISTINCT FROM l.hi
                """, Long.class)).isZero();
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM reservation r
                WHERE NOT EXISTS (SELECT 1 FROM reservation_line l WHERE l.reservation_id = r.id)
                """, Long.class)).isZero();
        // Independently reconcile the stored wire result with the immutable position-level ledger.
        assertThat(jdbc.queryForObject("""
                WITH successes AS (
                    SELECT convert_from(response_body, 'UTF8')::jsonb AS body, response_location
                    FROM idempotency_record WHERE operation_scope = 'CREATE_RESERVATION' AND http_status = 201
                )
                SELECT count(*) FROM successes s
                LEFT JOIN reservation r ON r.id = (s.body->>'reservationId')::uuid
                WHERE r.id IS NULL OR s.response_location IS DISTINCT FROM '/reservations/' || r.id
                   OR s.body->'lines' IS DISTINCT FROM (
                       SELECT jsonb_agg(jsonb_build_object('skuId', sku_id, 'nodeId', node_id, 'quantity', quantity)
                                        ORDER BY sku_id, node_id)
                       FROM reservation_line WHERE reservation_id = r.id)
                """, Long.class)).isZero();
    }
}
