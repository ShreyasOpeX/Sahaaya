package harness.assessment;

import java.io.*;
import java.util.*;

public class DataGenerator {
    public static void main(String[] args) throws IOException {
        var rng = new Random(42L);  // Deterministic seed
        
        var out = new PrintWriter(new FileWriter("harness/assessment/assessment-data.sql"));
        
        // 50 SKUs
        out.println("-- 50 Scarce SKUs");
        for (int i = 1; i <= 50; i++) {
            long id = 10000 + i;
            out.printf("INSERT INTO sku (id, code, name, price_minor_units) VALUES (%d, 'ESSENTIAL-%03d', 'Essential Item %d', %d);%n",
                    id, i, i, 100 + rng.nextInt(900));
        }
        
        // 5 warehouses
        out.println("\n-- 5 Warehouses");
        double[] whLat = {12.9716, 19.0760, 28.7041, 22.5726, 13.0827};
        double[] whLon = {77.5946, 72.8777, 77.1025, 88.3639, 80.2707};
        String[] whNames = {"Bangalore Hub", "Mumbai Hub", "Delhi Hub", "Kolkata Hub", "Chennai Hub"};
        for (int i = 1; i <= 5; i++) {
            long id = 20000 + i;
            out.printf("INSERT INTO fulfilment_node (id, code, name, type, latitude, longitude) VALUES (%d, 'WH-%03d', '%s', 'WAREHOUSE', %.6f, %.6f);%n",
                    id, i, whNames[i-1], whLat[i-1], whLon[i-1]);
        }
        
        // 200 stores
        out.println("\n-- 200 Stores");
        for (int i = 1; i <= 200; i++) {
            long id = 30000 + i;
            double lat = 10.0 + rng.nextDouble() * 20.0;  // 10-30 N
            double lon = 70.0 + rng.nextDouble() * 20.0;  // 70-90 E
            out.printf("INSERT INTO fulfilment_node (id, code, name, type, latitude, longitude) VALUES (%d, 'STORE-%03d', 'Store %d', 'STORE', %.6f, %.6f);%n",
                    id, i, i, lat, lon);
        }
        
        // Inventory: exactly 1200 units total across 50 SKUs
        // Distribution: ~70% warehouses, ~30% stores for realistic allocation scenarios
        out.println("\n-- Inventory Positions (1200 total units, warehouse and store distribution)");
        int totalUnits = 0;
        int warehouseUnits = 0;
        int storeUnits = 0;
        
        for (int sku = 1; sku <= 50; sku++) {
            long skuId = 10000 + sku;
            int targetUnits = 24;  // 50 * 24 = 1200
            int remaining = targetUnits;
            
            // Hot SKUs (1-10): mostly warehouses, sparse stores
            // Medium SKUs (11-35): balanced warehouse-store mix
            // Cold SKUs (36-50): concentrated in fewer locations
            
            // Warehouse distribution (5 warehouses)
            int warehouseAlloc = (sku <= 10) ? 20 : (sku <= 35) ? 16 : 18;
            for (int wh = 1; wh <= 5 && warehouseAlloc > 0; wh++) {
                long nodeId = 20000 + wh;
                int qty;
                if (sku <= 10) {
                    // Hot SKUs: 4-5 units per warehouse
                    qty = Math.min(warehouseAlloc, 4);
                } else if (sku <= 35) {
                    // Medium SKUs: 3-4 units per warehouse
                    qty = Math.min(warehouseAlloc, 3 + (sku % 2));
                } else {
                    // Cold SKUs: concentrated in 3-4 warehouses
                    qty = (wh <= 4) ? Math.min(warehouseAlloc, 4 + (wh % 2)) : 0;
                }
                
                int safety = (sku <= 25 && wh == 1) ? 1 : 0;  // Primary warehouse has safety stock
                warehouseAlloc -= qty;
                remaining -= qty;
                totalUnits += qty;
                warehouseUnits += qty;
                
                if (qty > 0) {
                    out.printf("INSERT INTO inventory (sku_id, node_id, initial_quantity, available_quantity, reserved_quantity, sold_quantity, safety_stock) VALUES (%d, %d, %d, %d, 0, 0, %d);%n",
                            skuId, nodeId, qty, qty, safety);
                }
            }
            
            // Store distribution (use subset of 200 stores)
            int storeCount = (sku <= 10) ? 2 : (sku <= 35) ? 3 : 2;
            for (int s = 0; s < storeCount && remaining > 0; s++) {
                long nodeId = 30001 + ((sku * 7 + s * 13) % 200);  // Deterministic sparse distribution
                int qty = Math.min(remaining, (sku <= 10) ? 2 : (remaining / (storeCount - s)));
                remaining -= qty;
                totalUnits += qty;
                storeUnits += qty;
                
                out.printf("INSERT INTO inventory (sku_id, node_id, initial_quantity, available_quantity, reserved_quantity, sold_quantity, safety_stock) VALUES (%d, %d, %d, %d, 0, 0, 0);%n",
                        skuId, nodeId, qty, qty);
            }
        }
        
        out.close();
        
        // Report physical and reservable stock
        System.out.printf("Generated assessment data: 50 SKUs, 5 warehouses, 200 stores%n");
        System.out.printf("Physical inventory: %d units total%n", totalUnits);
        System.out.printf("  Warehouse units: %d (%.1f%%)%n", warehouseUnits, 100.0 * warehouseUnits / totalUnits);
        System.out.printf("  Store units: %d (%.1f%%)%n", storeUnits, 100.0 * storeUnits / totalUnits);
        System.out.printf("Safety stock protected: approximately 25 units%n");
        System.out.printf("Online-reservable stock: approximately %d units%n", totalUnits - 25);
    }
}
