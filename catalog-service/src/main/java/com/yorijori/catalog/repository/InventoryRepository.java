package com.yorijori.catalog.repository;

import com.yorijori.catalog.dto.InventoryCommand;
import com.yorijori.catalog.dto.InventoryResponse.Result;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Profile("inventory-test")
@Repository
@RequiredArgsConstructor
public class InventoryRepository {
    private final JdbcClient jdbc;

    public record Receipt(String orderId, String operationType, String skuId, int quantity, String status,
                          Integer resultAvailableQuantity, Long resultInventoryVersion) {}
    public record Stock(Integer availableQuantity, long inventoryVersion) {}

    // 잠금 공간을 분리한다. 명령은 즉시 충돌을 알리고 주문은 첫 예약 기록이 생기기 전부터 직렬화한다.
    public boolean claim(String command) {
        return jdbc.sql("SELECT pg_try_advisory_xact_lock(1, hashtext(?))").param(command)
                .query(Boolean.class).single();
    }

    public Optional<Receipt> receipt(String command) {
        return jdbc.sql("SELECT * FROM catalog.inventory_operation WHERE command_id = ?")
                .param(command).query(Receipt.class).optional();
    }

    public List<Receipt> history(String order) {
        jdbc.sql("SELECT pg_advisory_xact_lock(2, hashtext(?))").param(order).query((rs, n) -> true).single();
        return jdbc.sql("""
                SELECT * FROM catalog.inventory_operation WHERE order_id = ?
                AND status IN ('RESERVED', 'COMMITTED', 'RELEASED')
                """).param(order).query(Receipt.class).list();
    }

    public boolean exists(String sku) {
        return jdbc.sql("SELECT EXISTS(SELECT 1 FROM catalog.product_option WHERE sku_id = ?)")
                .param(sku).query(Boolean.class).single();
    }

    public Optional<Stock> lock(String sku) {
        return jdbc.sql("""
                SELECT available_quantity, inventory_version FROM catalog.inventory WHERE sku_id = ? FOR UPDATE
                """).param(sku).query(Stock.class).optional();
    }

    public Optional<Stock> change(String sku, int availableDelta, int reservedDelta) {
        return jdbc.sql("""
                UPDATE catalog.inventory SET available_quantity = available_quantity + :available,
                    reserved_quantity = reserved_quantity + :reserved,
                    inventory_version = inventory_version + 1, updated_at = clock_timestamp()
                WHERE sku_id = :sku AND available_quantity >= -(:available)
                    AND reserved_quantity >= -(:reserved)
                RETURNING available_quantity, inventory_version
                """).param("sku", sku).param("available", availableDelta).param("reserved", reservedDelta)
                .query(Stock.class).optional();
    }

    public void save(InventoryCommand command, Result result) {
        jdbc.sql("""
                INSERT INTO catalog.inventory_operation
                    (operation_id, command_id, order_id, operation_type, sku_id, quantity, status,
                     result_available_quantity, result_inventory_version)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """).params(UUID.randomUUID().toString(), command.commandId(), command.orderId(),
                        command.operationType().name(), command.skuId(), command.quantity(), result.status(),
                        result.availableQuantity(), Long.parseLong(result.inventoryVersion())).update();
    }
}
