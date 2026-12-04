package com.sahaaya.inventory;

public record InventoryPosition(Sku sku, FulfilmentNode node, int initialQuantity, int availableQuantity,
        int reservedQuantity, int soldQuantity, int safetyStock) {

    public int onlineReservable() {
        return availableQuantity - safetyStock;
    }
}
