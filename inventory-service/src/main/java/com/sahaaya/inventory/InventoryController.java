package com.sahaaya.inventory;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/inventory")
@Tag(name = "Inventory", description = "Read-only inventory inspection")
public class InventoryController {
    record Position(long skuId, long nodeId, int initialQuantity, int availableQuantity, 
                   int reservedQuantity, int soldQuantity, int safetyStock, boolean conserved) {}
    
    private final JdbcTemplate jdbc;
    
    public InventoryController(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }
    
    @GetMapping(value = "/{skuId}", produces = MediaType.APPLICATION_JSON_VALUE)
    @Operation(summary = "Get inventory positions for SKU", 
               description = "Returns all warehouse and store positions for the specified SKU with current quantities and conservation status")
    public ResponseEntity<List<Position>> getInventory(@PathVariable long skuId) {
        var positions = jdbc.query(
                "SELECT sku_id, node_id, initial_quantity, available_quantity, reserved_quantity, sold_quantity, safety_stock, " +
                "(initial_quantity = available_quantity + reserved_quantity + sold_quantity) AS conserved " +
                "FROM inventory WHERE sku_id = ? ORDER BY node_id",
                (rs, i) -> new Position(
                        rs.getLong("sku_id"),
                        rs.getLong("node_id"),
                        rs.getInt("initial_quantity"),
                        rs.getInt("available_quantity"),
                        rs.getInt("reserved_quantity"),
                        rs.getInt("sold_quantity"),
                        rs.getInt("safety_stock"),
                        rs.getBoolean("conserved")
                ),
                skuId
        );
        
        if (positions.isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok(positions);
    }
}
