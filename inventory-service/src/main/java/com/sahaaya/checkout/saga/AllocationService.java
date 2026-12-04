package com.sahaaya.checkout.saga;

import java.util.*;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sahaaya.allocation.Allocator;
import com.sahaaya.order.OrderDetails.Line;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
public class AllocationService {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final int budget;
    public AllocationService(JdbcTemplate jdbc,ObjectMapper json,@Value("${sahaaya.allocation.budget:2000}") int budget) {
        this.jdbc=jdbc; this.json=json; this.budget=budget;
    }

    public Allocator.Decision propose(SagaWork w) {
        var rows=jdbc.query("""
                SELECT i.*,coalesce(l.quantity,0) owned,n.latitude,n.longitude
                FROM inventory i JOIN fulfilment_node n ON n.id=i.node_id
                LEFT JOIN reservation_line l ON l.reservation_id=? AND l.sku_id=i.sku_id AND l.node_id=i.node_id
                WHERE i.sku_id IN (SELECT sku_id FROM reservation_line WHERE reservation_id=?)
                ORDER BY i.sku_id,i.node_id
                """,(r,k)->new Allocator.Position(r.getLong("sku_id"),r.getLong("node_id"),r.getInt("available_quantity"),
                        r.getInt("safety_stock"),r.getInt("owned"),Allocator.distance(w.latitude().doubleValue(),
                        w.longitude().doubleValue(),r.getDouble("latitude"),r.getDouble("longitude"))),
                w.reservationId(),w.reservationId());
        return new Allocator(rows).optimize(budget);
    }

    private record Locked(long sku,long node,int old,int proposed,int available,int safety,int reserved,long price) {}
    private String encode(Object value) {
        try { return json.writeValueAsString(value); }
        catch (JsonProcessingException ex) { throw new IllegalStateException(ex); }
    }

    List<Line> finalizePlan(SagaWork w,Allocator.Decision decision,ProvisionalAllocation validation) {
        var locked=jdbc.query("""
                WITH desired AS (SELECT * FROM jsonb_to_recordset(?::jsonb) p(sku bigint,node bigint,quantity integer)),
                original AS (SELECT sku_id sku,node_id node,quantity FROM reservation_line WHERE reservation_id=?),
                moves AS (SELECT sku,node,coalesce(o.quantity,0) old,coalesce(d.quantity,0) proposed
                    FROM original o FULL JOIN desired d USING(sku,node))
                SELECT m.*,i.available_quantity,i.safety_stock,i.reserved_quantity,(s.price_by_sku->>m.sku::text)::bigint price
                FROM moves m JOIN inventory i ON (i.sku_id,i.node_id)=(m.sku,m.node)
                JOIN checkout_saga s ON s.id=? ORDER BY i.sku_id,i.node_id FOR UPDATE OF i
                """,(r,k)->new Locked(r.getLong("sku"),r.getLong("node"),r.getInt("old"),r.getInt("proposed"),
                        r.getInt("available_quantity"),r.getInt("safety_stock"),r.getInt("reserved_quantity"),r.getLong("price")),
                encode(decision.selected().lines()),w.reservationId(),w.id());
        boolean fallback=locked.stream().anyMatch(p->(long)p.available-p.safety+p.old<p.proposed);
        var selected=new ArrayList<Line>();
        var oldDemand=new TreeMap<Long,Integer>();
        var newDemand=new TreeMap<Long,Integer>();
        for (var p:locked) {
            if (p.reserved<p.old) throw new IllegalStateException("Missing owned units");
            if (p.old>0) oldDemand.merge(p.sku,p.old,Math::addExact);
            int q=fallback?p.old:p.proposed;
            if (q>0) {
                selected.add(new Line(p.sku,p.node,q,p.price));
                newDemand.merge(p.sku,q,Math::addExact);
            }
        }
        if (!oldDemand.equals(newDemand)||!oldDemand.equals(decision.demand())) throw new IllegalStateException("Cart mismatch");
        validation.select(selected,w.amount());
        for (var p:locked) {
            int q=fallback?p.old:p.proposed;
            OwnedStock.requireOne(jdbc.update("""
                    UPDATE inventory SET available_quantity=(available_quantity::bigint+?-?)::integer,
                        reserved_quantity=reserved_quantity-?, sold_quantity=sold_quantity+?
                    WHERE sku_id=? AND node_id=? AND reserved_quantity>=?
                    AND available_quantity::bigint+?-?>=safety_stock
                    """,p.old,q,p.old,q,p.sku,p.node,p.old,p.old,q));
        }
        for (var line:selected) OwnedStock.requireOne(jdbc.update("""
                INSERT INTO order_line(order_id,sku_id,node_id,quantity,unit_price_minor_units) VALUES (?,?,?,?,?)
                """,w.id(),line.skuId(),line.nodeId(),line.quantity(),line.unitPriceMinorUnits()));
        var actual=fallback?decision.provisional():decision.selected();
        var trace=Map.of("orderId",w.id(),"actual",actual,"shipmentCount",actual.nodes().size(),
                "planning",decision,"optimalOnSnapshot",!fallback&&!decision.exhausted(),
                "fallbackReason",fallback?"CAPACITY_CHANGED":"NONE","lockedPositions",locked);
        OwnedStock.requireOne(jdbc.update("UPDATE customer_order SET allocation_decision=?::jsonb WHERE id=?",
                encode(trace),w.id()));
        return selected;
    }
}
