package com.yorijori.catalog.dto;

import java.util.List;

public record InventoryResponse(String orderId, InventoryCommand.Operation operationType, List<Result> results) {
    public record Result(String skuId, String status, int availableQuantity, String inventoryVersion) {}
}
