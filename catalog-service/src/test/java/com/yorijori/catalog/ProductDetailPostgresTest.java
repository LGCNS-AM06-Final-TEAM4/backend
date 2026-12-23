package com.yorijori.catalog;

import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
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
@AutoConfigureMockMvc
@Testcontainers(disabledWithoutDocker = true)
@Tag("postgres")
@Transactional
class ProductDetailPostgresTest {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:18-alpine")
            .withUrlParam("currentSchema", "catalog");

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    MockMvc mvc;

    @BeforeEach
    void setUp() {
        jdbc.update("""
                INSERT INTO catalog.product (product_id, name, catalog_version, source_revision, recommendable)
                VALUES ('00042', '두유', 'v1', 7, false), ('42', '우유', 'v1', 0, true)
                """);
    }

    @Test
    void memberDetailUsesOriginalEvenWhenReadModelClaimsSameRevision() throws Exception {
        jdbc.update("""
                UPDATE catalog.product SET brand = '우리', description_text = ?, image_url = 'main',
                    list_price_krw = 10000, price_krw = 7899, discount_rate = 99, is_sold_out = false,
                    ingredients_text = '콩', allergens_text = '대두', storage_text = '냉장',
                    source_average_rating = 4.5, source_review_count = 130 WHERE product_id = '00042'
                """, "첫 줄\n원문");
        jdbc.update("""
                INSERT INTO catalog.product_read_model (product_id, name, image_url, source_revision, image_version)
                VALUES ('00042', '이전 이름', 'old', 7, 'unverified')
                """);
        jdbc.update("""
                INSERT INTO catalog.product_image (image_id, product_id, image_url, image_kind, sort_order) VALUES
                    ('d2', '00042', 'detail2', 'DETAIL', 1), ('d1', '00042', 'main', 'DETAIL', 0),
                    ('b', '00042', 'url?x=2', 'GALLERY', 2), ('a', '00042', 'url?x=1', 'GALLERY', 2),
                    ('c', '00042', 'url?x=1', 'GALLERY', 3), ('m', '00042', 'main', 'GALLERY', 1),
                    ('x', '00042', 'ignored', 'UNKNOWN', 0), ('z', '00042', 'invalid', 'GALLERY', -1),
                    ('other', '42', 'other-product', 'GALLERY', 0)
                """);
        jdbc.update("""
                INSERT INTO catalog.product_option (sku_id, product_id, option_name, price_krw, sale_status) VALUES
                    ('a', '00042', '기본', 7900, 'ON_SALE'), ('b', '00042', '추가', 8000, 'SOLD_OUT'),
                    ('c', '42', '기타', 123, 'ON_SALE')
                """);

        mvc.perform(get("/api/v1/products/00042").header("X-User-Id", "member-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.productId").value("00042"))
                .andExpect(jsonPath("$.data.name").value("두유"))
                .andExpect(jsonPath("$.data.brand").value("우리"))
                .andExpect(jsonPath("$.data.description").value("첫 줄"))
                .andExpect(jsonPath("$.data.detailText").value("첫 줄\n원문"))
                .andExpect(jsonPath("$.data.imageUrls", contains("main", "url?x=1", "url?x=2")))
                .andExpect(jsonPath("$.data.detailImageUrls", contains("main", "detail2")))
                .andExpect(jsonPath("$.data.price").value(10000))
                .andExpect(jsonPath("$.data.discountPrice").value(7899))
                .andExpect(jsonPath("$.data.discountRate").value(21))
                .andExpect(jsonPath("$.data.saleStatus").value("ON_SALE"))
                .andExpect(jsonPath("$.data.soldOut").value(false))
                .andExpect(jsonPath("$.data.ingredientsText").value("콩"))
                .andExpect(jsonPath("$.data.allergensText").value("대두"))
                .andExpect(jsonPath("$.data.storageText").value("냉장"))
                .andExpect(jsonPath("$.data.rating").value(4.5))
                .andExpect(jsonPath("$.data.reviewCount").value(130))
                .andExpect(jsonPath("$.data.options", hasSize(2)))
                .andExpect(jsonPath("$.data.options[0].skuId").value("a"))
                .andExpect(jsonPath("$.data.options[0].optionName").value("기본"))
                .andExpect(jsonPath("$.data.options[0].price").value(7900))
                .andExpect(jsonPath("$.data.options[0].saleStatus").value("ON_SALE"))
                .andExpect(jsonPath("$.data.options[1].saleStatus").value("SOLD_OUT"))
                .andExpect(jsonPath("$.data.sourceRevision").doesNotExist())
                .andExpect(jsonPath("$.data.imageVersion").doesNotExist());
    }

    @Test
    void unknownsRemainNullWithoutProjection() throws Exception {
        mvc.perform(get("/api/v1/products/00042").principal(() -> "member-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.saleStatus").value("UNKNOWN"))
                .andExpect(jsonPath("$.data.soldOut").value(nullValue()))
                .andExpect(jsonPath("$.data.price").value(nullValue()))
                .andExpect(jsonPath("$.data.discountPrice").value(nullValue()))
                .andExpect(jsonPath("$.data.discountRate").value(nullValue()))
                .andExpect(jsonPath("$.data.rating").value(nullValue()))
                .andExpect(jsonPath("$.data.reviewCount").value(nullValue()))
                .andExpect(jsonPath("$.data.imageUrls", hasSize(0)))
                .andExpect(jsonPath("$.data.detailImageUrls", hasSize(0)))
                .andExpect(jsonPath("$.data.options", hasSize(0)));
    }

    @Test
    void soldOutOverridesOptionAndInvalidPriceIsNotRounded() throws Exception {
        jdbc.update("UPDATE catalog.product SET is_sold_out = true, price_krw = 10.99 WHERE product_id = '00042'");
        jdbc.update("""
                INSERT INTO catalog.product_option (sku_id, product_id, option_name, price_krw, sale_status)
                VALUES ('a', '00042', '기본', -1, 'ON_SALE')
                """);
        mvc.perform(get("/api/v1/products/00042").principal(() -> "member-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.saleStatus").value("SOLD_OUT"))
                .andExpect(jsonPath("$.data.soldOut").value(true))
                .andExpect(jsonPath("$.data.discountPrice").value(nullValue()))
                .andExpect(jsonPath("$.data.options[0].price").value(nullValue()))
                .andExpect(jsonPath("$.data.options[0].saleStatus").value("SOLD_OUT"));
    }

    @Test
    void memberCanReadAnotherActiveProductWithoutApproval() throws Exception {
        mvc.perform(get("/api/v1/products/42").principal(() -> "member-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.productId").value("42"))
                .andExpect(jsonPath("$.data.name").value("우유"));
    }

    @Test
    void versionChangesKeepLatestOriginalVisible() throws Exception {
        jdbc.update("UPDATE catalog.product SET source_revision = 8, name = '검은콩 두유' WHERE product_id = '00042'");
        mvc.perform(get("/api/v1/products/00042").principal(() -> "member-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.name").value("검은콩 두유"));
        jdbc.update("UPDATE catalog.product SET catalog_version = 'v2', price_krw = 2500 WHERE product_id = '00042'");
        mvc.perform(get("/api/v1/products/00042").principal(() -> "member-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.discountPrice").value(2500));
    }

    @Test
    void missingProductReturnsNotFound() throws Exception {
        assertNotFound("missing");
    }

    @Test
    void softDeletedProductReturnsNotFound() throws Exception {
        jdbc.update("UPDATE catalog.product SET deleted_at = now() WHERE product_id = '00042'");
        assertNotFound("00042");
    }

    private void assertNotFound(String id) throws Exception {
        mvc.perform(get("/api/v1/products/{id}", id).principal(() -> "member-1"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error.code").value("PRODUCT_NOT_FOUND"));
    }
}
