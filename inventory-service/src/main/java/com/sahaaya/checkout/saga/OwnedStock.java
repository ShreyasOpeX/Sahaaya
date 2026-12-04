package com.sahaaya.checkout.saga;

import java.util.List;
import java.util.UUID;
import com.sahaaya.order.OrderDetails.Line;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
class OwnedStock {
    private final JdbcTemplate jdbc;

    OwnedStock(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    List<Line> lockLines(SagaWork work) {
        var lines = jdbc.query("""
                SELECT l.sku_id,l.node_id,l.quantity,(s.price_by_sku->>l.sku_id::text)::bigint AS price
                FROM checkout_saga s JOIN reservation_line l USING(reservation_id)
                JOIN inventory i USING(sku_id,node_id) WHERE s.id=?
                ORDER BY i.sku_id,i.node_id FOR UPDATE OF i
                """, (rs,n) -> new Line(rs.getLong("sku_id"), rs.getLong("node_id"),
                rs.getInt("quantity"), rs.getLong("price")), work.id());
        if (lines.isEmpty()) throw new DataIntegrityViolationException("Missing reservation ownership");
        return lines;
    }

    void sell(UUID orderId, List<Line> lines) {
        for (var line : lines) {
            requireOne(jdbc.update("""
                    UPDATE inventory SET reserved_quantity=reserved_quantity-?, sold_quantity=sold_quantity+?
                    WHERE sku_id=? AND node_id=? AND ?>0 AND reserved_quantity>=?
                    """, line.quantity(), line.quantity(), line.skuId(), line.nodeId(), line.quantity(), line.quantity()));
            requireOne(jdbc.update("""
                    INSERT INTO order_line(order_id,sku_id,node_id,quantity,unit_price_minor_units) VALUES (?,?,?,?,?)
                    """, orderId, line.skuId(), line.nodeId(), line.quantity(), line.unitPriceMinorUnits()));
        }
    }

    void release(List<Line> lines) {
        for (var line : lines) {
            requireOne(jdbc.update("""
                    UPDATE inventory SET reserved_quantity=reserved_quantity-?,available_quantity=available_quantity+?
                    WHERE sku_id=? AND node_id=? AND ?>0 AND reserved_quantity>=?
                    """, line.quantity(), line.quantity(), line.skuId(), line.nodeId(), line.quantity(), line.quantity()));
        }
    }

    static void requireOne(int count) {
        if (count != 1) throw new DataIntegrityViolationException("Guarded checkout write lost ownership");
    }
}
