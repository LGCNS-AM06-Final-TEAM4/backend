package com.yorijori.catalog.controller;

import com.yorijori.catalog.dto.InventoryCommand;
import com.yorijori.catalog.dto.InventoryResponse;
import com.yorijori.catalog.service.InventoryService;
import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.exception.CommonErrorCode;
import com.yorijori.common.response.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

@Profile("inventory-test")
@RestController
@RequiredArgsConstructor
public class InventoryController {
    private final InventoryService service;
    private final InternalAccess access;

    public record Request(JsonNode commandId, JsonNode orderId, JsonNode operationType, List<Item> items) {}
    public record Item(JsonNode skuId, JsonNode quantity) {}

    @PostMapping("/internal/v1/inventory/operations")
    public ApiResponse<InventoryResponse> operate(HttpServletRequest http, @RequestBody Request request) {
        access.require(http);
        if (request.items() == null || request.items().size() != 1 || request.items().get(0) == null) {
            throw new BusinessException(CommonErrorCode.VALIDATION_ERROR);
        }
        var item = request.items().get(0);
        var quantity = item.quantity();
        if (quantity == null || !quantity.isIntegralNumber() || !quantity.canConvertToInt() || quantity.intValue() <= 0) {
            throw new BusinessException(CommonErrorCode.VALIDATION_ERROR);
        }
        InventoryCommand.Operation operation;
        try {
            operation = InventoryCommand.Operation.valueOf(InternalInput.id(request.operationType()));
        } catch (IllegalArgumentException e) {
            throw new BusinessException(CommonErrorCode.VALIDATION_ERROR);
        }
        return ApiResponse.ok(service.apply(new InventoryCommand(InternalInput.id(request.commandId()),
                InternalInput.id(request.orderId()), operation, InternalInput.id(item.skuId()), quantity.intValue())));
    }
}
