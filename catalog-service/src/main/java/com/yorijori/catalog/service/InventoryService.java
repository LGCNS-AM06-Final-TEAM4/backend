package com.yorijori.catalog.service;

import static com.yorijori.catalog.dto.InventoryCommand.Operation.RESERVE;
import static com.yorijori.catalog.exception.CatalogOperationError.*;
import static com.yorijori.common.exception.CommonErrorCode.COMMAND_IN_PROGRESS;
import static com.yorijori.common.exception.CommonErrorCode.COMMAND_PAYLOAD_MISMATCH;

import com.yorijori.catalog.dto.InventoryCommand;
import com.yorijori.catalog.dto.InventoryResponse;
import com.yorijori.catalog.dto.InventoryResponse.Result;
import com.yorijori.catalog.repository.InventoryRepository;
import com.yorijori.catalog.repository.InventoryRepository.Receipt;
import com.yorijori.common.exception.BusinessException;
import java.util.List;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Profile("inventory-test")
@Service
@RequiredArgsConstructor
@Slf4j
public class InventoryService {
    private final InventoryRepository repository;

    @Transactional
    public InventoryResponse apply(InventoryCommand command) {
        if (!repository.claim(command.commandId())) {
            throw new BusinessException(COMMAND_IN_PROGRESS);
        }
        var prior = repository.receipt(command.commandId());
        Result result = prior.map(row -> replay(command, row)).orElseGet(() -> execute(command));
        log.info("Inventory command={} order={} operation={} status={} available={} version={} replay={}",
                command.commandId().replaceAll("\\p{Cntrl}", "_"), command.orderId().replaceAll("\\p{Cntrl}", "_"),
                command.operationType(), result.status(), result.availableQuantity(), result.inventoryVersion(),
                prior.isPresent());
        return new InventoryResponse(command.orderId(), command.operationType(), List.of(result));
    }

    private Result replay(InventoryCommand command, Receipt row) {
        if (!command.orderId().equals(row.orderId()) || !command.operationType().name().equals(row.operationType())
                || !matches(command, row)) {
            throw new BusinessException(COMMAND_PAYLOAD_MISMATCH);
        }
        if (row.resultAvailableQuantity() == null || row.resultInventoryVersion() == null) {
            throw new BusinessException(COMMAND_IN_PROGRESS);
        }
        return new Result(row.skuId(), row.status(), row.resultAvailableQuantity(), row.resultInventoryVersion().toString());
    }

    private boolean matches(InventoryCommand command, Receipt row) {
        return command.skuId().equals(row.skuId()) && command.quantity() == row.quantity();
    }

    private Result execute(InventoryCommand command) {
        var history = repository.history(command.orderId());
        boolean open = history.size() == 1 && "RESERVED".equals(history.get(0).status())
                && matches(command, history.get(0));
        if (command.operationType() == RESERVE ? !history.isEmpty() : !open) {
            throw new BusinessException(INVALID_RESERVATION_STATE);
        }
        String sku = command.skuId();
        int quantity = command.quantity();
        var stock = repository.lock(sku).orElseThrow(() ->
                new BusinessException(repository.exists(sku) ? INVENTORY_NOT_READY : SKU_NOT_FOUND));
        if (stock.availableQuantity() == null) {
            throw new BusinessException(INVENTORY_NOT_READY);
        }
        String status;
        if (command.operationType() == RESERVE && stock.availableQuantity() < quantity) {
            status = stock.availableQuantity() == 0 ? "SOLD_OUT" : "INSUFFICIENT";
        } else {
            int availableDelta = switch (command.operationType()) {
                case RESERVE -> -quantity;
                case COMMIT -> 0;
                case RELEASE -> quantity;
            };
            stock = repository.change(sku, availableDelta, command.operationType() == RESERVE ? quantity : -quantity)
                    .orElseThrow(() -> new BusinessException(INVALID_RESERVATION_STATE));
            status = switch (command.operationType()) {
                case RESERVE -> "RESERVED";
                case COMMIT -> "COMMITTED";
                case RELEASE -> "RELEASED";
            };
        }
        var result = new Result(sku, status, stock.availableQuantity(), Long.toString(stock.inventoryVersion()));
        repository.save(command, result);
        return result;
    }
}
