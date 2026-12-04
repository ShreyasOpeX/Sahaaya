package com.sahaaya.inventory;

public record FulfilmentNode(long id, String code, String name, Type type) {
    public enum Type { WAREHOUSE, STORE }
}
