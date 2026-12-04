package com.sahaaya.inventory;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Collection;
import java.util.List;
import java.util.Map;

import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class InventoryRepository {
    private static final String POSITIONS = """
            SELECT i.*, s.code AS sku_code, s.name AS sku_name,
                   n.code AS node_code, n.name AS node_name, n.type AS node_type
            FROM inventory i
            JOIN sku s ON s.id = i.sku_id
            JOIN fulfilment_node n ON n.id = i.node_id
            WHERE i.sku_id IN (:ids)
            ORDER BY i.sku_id, i.node_id
            """;

    private final NamedParameterJdbcTemplate jdbc;

    public InventoryRepository(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<InventoryPosition> positions(long skuId) {
        return jdbc.query(POSITIONS, Map.of("ids", List.of(skuId)), this::position);
    }

    public List<Long> knownSkuIds(Collection<Long> skuIds) {
        return jdbc.queryForList("SELECT id FROM sku WHERE id IN (:ids)", Map.of("ids", skuIds), Long.class);
    }

    public List<InventoryPosition> lockPositions(Collection<Long> skuIds) {
        return jdbc.query(POSITIONS + "FOR UPDATE OF i", Map.of("ids", skuIds), this::position);
    }

    public boolean moveToReserved(long skuId, long nodeId, int quantity) {
        return jdbc.update("""
                UPDATE inventory
                SET available_quantity = available_quantity - :q,
                    reserved_quantity = reserved_quantity + :q
                WHERE sku_id = :sku AND node_id = :node
                  AND :q > 0 AND available_quantity - safety_stock >= :q
                """, Map.of("sku", skuId, "node", nodeId, "q", quantity)) == 1;
    }

    private InventoryPosition position(ResultSet row, int index) throws SQLException {
        var sku = new Sku(row.getLong("sku_id"), row.getString("sku_code"), row.getString("sku_name"));
        var node = new FulfilmentNode(row.getLong("node_id"), row.getString("node_code"),
                row.getString("node_name"), FulfilmentNode.Type.valueOf(row.getString("node_type")));
        return new InventoryPosition(sku, node, row.getInt("initial_quantity"), row.getInt("available_quantity"),
                row.getInt("reserved_quantity"), row.getInt("sold_quantity"), row.getInt("safety_stock"));
    }
}
