package com.yorijori.catalog;

import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.json.JsonMapper;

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

    @Test
    void reviewsReturnSourceSummaryAndOnlyThisProductsReviews() throws Exception {
        jdbc.update("UPDATE catalog.product SET source_average_rating = 4.5, source_review_count = 130 WHERE product_id = '00042'");
        jdbc.update("""
                INSERT INTO catalog.product_review (review_id, product_id, body, rating, author_display, source_review_date,
                    source_name, source_payload) VALUES
                    ('r2', '00042', NULL, NULL, NULL, NULL, 'source', NULL),
                    ('r1', '00042', '고소해요', 5, '김*준', '2026.12.01', 'source', '{"secret": 1}'),
                    ('other', '42', '다른 상품', 1, '이*원', '2026.12.02', 'source', NULL)
                """);
        reviews("00042", null, null).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.rating").value(4.5))
                // 요약은 원천 전체 값이라 받은 리뷰 본문 수와 다를 수 있다.
                .andExpect(jsonPath("$.data.reviewCount").value(130))
                .andExpect(jsonPath("$.data.items[*].reviewId", contains("r1", "r2")))
                .andExpect(jsonPath("$.data.items[0].content").value("고소해요"))
                .andExpect(jsonPath("$.data.items[0].rating").value(5))
                .andExpect(jsonPath("$.data.items[0].authorDisplay").value("김*준"))
                .andExpect(jsonPath("$.data.items[0].sourceName").value("source"))
                .andExpect(jsonPath("$.data.items[0].reviewDate").value("2026.12.01"))
                .andExpect(jsonPath("$.data.items[0].sourcePayload").doesNotExist())
                .andExpect(jsonPath("$.data.items[1].content").value(nullValue()))
                .andExpect(jsonPath("$.data.nextCursor").value(nullValue()))
                .andExpect(jsonPath("$.data.hasNext").value(false));
    }

    @Test
    void productWithoutReviewBodiesKeepsSummaryAndReturnsEmptyList() throws Exception {
        jdbc.update("UPDATE catalog.product SET source_average_rating = 4.9, source_review_count = 544 WHERE product_id = '00042'");
        reviews("00042", null, null).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.rating").value(4.9))
                .andExpect(jsonPath("$.data.reviewCount").value(544))
                .andExpect(jsonPath("$.data.items", hasSize(0)))
                .andExpect(jsonPath("$.data.hasNext").value(false));
        reviews("42", null, null).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.rating").value(nullValue()))
                .andExpect(jsonPath("$.data.reviewCount").value(nullValue()))
                .andExpect(jsonPath("$.data.items", hasSize(0)));
    }

    @Test
    void reviewPagesCoverEveryReviewOnce() throws Exception {
        jdbc.update("""
                INSERT INTO catalog.product_review (review_id, product_id, source_name)
                SELECT 'r' || n, '00042', 'source' FROM generate_series(1, 5) n
                """);
        List<String> seen = new ArrayList<>();
        String cursor = null;
        for (int size : new int[]{2, 2, 2}) {
            var page = JsonMapper.builder().build().readTree(reviews("00042", String.valueOf(size), cursor).andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString()).get("data");
            page.get("items").forEach(item -> seen.add(item.get("reviewId").asString()));
            cursor = page.get("hasNext").asBoolean() ? page.get("nextCursor").asString() : null;
            assertEquals(seen.size() < 5, cursor != null);
        }
        assertEquals(List.of("r1", "r2", "r3", "r4", "r5"), seen);
        // 남은 리뷰가 정확히 한 페이지면 다음 페이지가 없다.
        reviews("00042", "5", null).andExpect(jsonPath("$.data.hasNext").value(false));
        reviews("00042", "4", null).andExpect(jsonPath("$.data.hasNext").value(true));
    }

    @Test
    void reviewPageHasTenItemsByDefault() throws Exception {
        jdbc.update("""
                INSERT INTO catalog.product_review (review_id, product_id, source_name)
                SELECT 'r' || n, '00042', 'source' FROM generate_series(1, 11) n
                """);
        reviews("00042", null, null).andExpect(jsonPath("$.data.items", hasSize(10)))
                .andExpect(jsonPath("$.data.hasNext").value(true));
    }

    @Test
    void invalidReviewRequestsAreRejected() throws Exception {
        for (String size : List.of("0", "101", "-1", "abc")) {
            assertInvalid(reviews("00042", size, null));
        }
        jdbc.update("""
                INSERT INTO catalog.product_review (review_id, product_id, source_name)
                VALUES ('r1', '00042', 'source'), ('r2', '00042', 'source'), ('r3', '42', 'source')
                """);
        String cursor = JsonMapper.builder().build().readTree(reviews("00042", "1", null).andReturn().getResponse()
                .getContentAsString()).get("data").get("nextCursor").asString();
        reviews("00042", "1", cursor).andExpect(status().isOk());
        assertInvalid(reviews("42", null, cursor)); // 다른 상품의 커서
        // 차례로 Base64가 아닌 값, 빈 값, NUL 문자가 든 값, UTF-8이 아닌 값, 뒤가 깨진 커서
        for (String broken : List.of("!!", "", "AA", "abc", cursor + "_w")) {
            assertInvalid(reviews("00042", null, broken));
        }
        mvc.perform(get("/api/v1/products/00042/reviews")).andExpect(status().isUnauthorized());
        reviews("missing", null, null).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("PRODUCT_NOT_FOUND"));
        jdbc.update("UPDATE catalog.product SET deleted_at = now() WHERE product_id = '00042'");
        reviews("00042", null, null).andExpect(status().isNotFound());
    }

    private ResultActions reviews(String id, String size, String cursor) throws Exception {
        var request = get("/api/v1/products/{id}/reviews", id).header("X-User-Id", "member-1");
        if (size != null) { request.param("size", size); }
        if (cursor != null) { request.param("cursor", cursor); }
        return mvc.perform(request);
    }

    private static void assertInvalid(ResultActions result) throws Exception {
        result.andExpect(status().isBadRequest()).andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"));
    }

    private void assertNotFound(String id) throws Exception {
        mvc.perform(get("/api/v1/products/{id}", id).principal(() -> "member-1"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error.code").value("PRODUCT_NOT_FOUND"));
    }
}
