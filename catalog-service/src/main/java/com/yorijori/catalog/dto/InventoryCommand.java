package com.yorijori.catalog.dto;

public record InventoryCommand(String commandId, String orderId, Operation operationType, String skuId, int quantity) {
    public enum Operation { RESERVE, COMMIT, RELEASE }
}
