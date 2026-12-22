package com.yorijori.catalog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

@SpringBootTest(properties = {
        "spring.cloud.config.enabled=false",
        "eureka.client.enabled=false",
        "spring.data.redis.password=test-only-not-used",
        "management.health.redis.enabled=false"
})
@Testcontainers(disabledWithoutDocker = true)
@Tag("postgres")
@Transactional
class CatalogSchemaPostgresTest {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:18-alpine")
            .withUrlParam("currentSchema", "catalog");

    @Autowired
    JdbcTemplate jdbc;

    @BeforeEach
    void createProduct() {
        jdbc.update("INSERT INTO catalog.product (product_id, name, catalog_version) VALUES ('p', '상품', 'v1')");
    }

    @Test
    void flywayInstalledCatalogSchema() {
        assertThat(jdbc.queryForList("""
                SELECT version FROM catalog.flyway_schema_history
                WHERE success AND version IS NOT NULL ORDER BY installed_rank
                """, String.class)).startsWith("1", "2");
        assertThat(jdbc.queryForObject("SELECT current_schema()", String.class)).isEqualTo("catalog");
    }

    @Test
    void deletingProductRemovesItsReadModel() {
        jdbc.update("""
                INSERT INTO catalog.product_read_model (product_id, name, source_revision, image_version)
                VALUES ('p', '상품', 0, 'img-1')
                """);
        jdbc.update("DELETE FROM catalog.product WHERE product_id = 'p'");
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM catalog.product_read_model WHERE product_id = 'p'", Integer.class)).isZero();
    }

    @Test
    void readModelRequiresAnImageVersion() {
        assertThatThrownBy(() -> jdbc.update("""
                INSERT INTO catalog.product_read_model (product_id, name, source_revision, image_version)
                VALUES ('p', '상품', 0, ' ')
                """)).isInstanceOf(DataIntegrityViolationException.class);
    }

    private void createInventory() {
        jdbc.update("""
                INSERT INTO catalog.product_option (sku_id, product_id, option_name, sale_status)
                VALUES ('sku', 'p', '기본', 'ON_SALE')
                """);
        jdbc.update("INSERT INTO catalog.inventory (sku_id) VALUES ('sku')");
    }

    @ParameterizedTest
    @ValueSource(strings = {"available_quantity", "reserved_quantity", "inventory_version"})
    void inventoryDistinguishesUnknownFromZeroAndRejectsNegativeValues(String column) {
        createInventory();
        assertThat(jdbc.queryForObject("""
                SELECT available_quantity IS NULL AND reserved_quantity = 0 AND inventory_version = 0
                FROM catalog.inventory WHERE sku_id = 'sku'
                """, Boolean.class)).isTrue();
        assertThatThrownBy(() -> jdbc.update("UPDATE catalog.inventory SET " + column + " = -1 WHERE sku_id = 'sku'"))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void commandHasOnlyOneResult() {
        createInventory();
        String insert = """
                INSERT INTO catalog.inventory_operation
                    (operation_id, command_id, sku_id, order_id, operation_type, quantity, status,
                     result_available_quantity, result_inventory_version)
                VALUES (?, 'cmd', 'sku', 'order', 'RESERVE', 1, 'RESERVED', 4, 1)
                """;
        jdbc.update(insert, "first");
        assertThatThrownBy(() -> jdbc.update(insert, "retry")).isInstanceOf(DuplicateKeyException.class);
    }

    @Test
    void inventoryResultMustStoreQuantityAndVersionTogether() {
        createInventory();
        assertThatThrownBy(() -> jdbc.update("""
                INSERT INTO catalog.inventory_operation
                    (operation_id, command_id, sku_id, order_id, operation_type, quantity, status,
                     result_available_quantity)
                VALUES ('op', 'cmd', 'sku', 'order', 'RESERVE', 1, 'RESERVED', 4)
                """)).isInstanceOf(DataIntegrityViolationException.class);
    }
}
