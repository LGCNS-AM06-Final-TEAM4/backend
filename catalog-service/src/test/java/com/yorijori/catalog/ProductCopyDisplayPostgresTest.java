package com.yorijori.catalog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(properties = {"INTERNAL_API_KEY=test-only-key", "spring.cloud.config.enabled=false", "eureka.client.enabled=false",
        "spring.data.redis.password=test-only-not-used", "management.health.redis.enabled=false"})
@AutoConfigureMockMvc
@Testcontainers(disabledWithoutDocker = true)
@Tag("postgres")
class ProductCopyDisplayPostgresTest {
    private static final String COPY = "/internal/v1/products";
    private static final String BATCH = "/internal/v1/products/batch";
    private static final String DISPLAY = "/internal/v1/products/display-batch";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Container
    @ServiceConnection
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:18-alpine")
            .withUrlParam("currentSchema", "catalog");
    @Autowired JdbcTemplate jdbc;
    @Autowired MockMvc mvc;

    @BeforeEach
    void seed() {
        jdbc.execute("""
                TRUNCATE catalog.product, catalog.ingredient, catalog.dictionary_release CASCADE;
                INSERT INTO catalog.product(product_id,name,catalog_version,list_price_krw,price_krw,is_sold_out,
                    image_url,source_revision,updated_at,deleted_at,source_crawled_at) VALUES
                    ('001','A','v',1000,790,false,'https://img/a',17,'2026-12-20T00:00:00Z',null,'2026-12-19T00:00:00Z'),
                    ('01','B','v',null,500,true,'https://img/b',0,'2026-12-21T00:00:00Z',null,null),
                    ('1','C','v',100,90,null,'https://img/c',1,'2026-12-22T00:00:00Z',null,null),
                    ('a','D','v',100,90,false,'https://img/d',1,'2026-12-23T00:00:00Z','2026-12-23T00:00:00Z',null),
                    ('B','E','v',100,90,false,null,1,'2026-12-24T00:00:00Z',null,null);
                INSERT INTO catalog.product_allergen VALUES ('MILK','MAY_CONTAIN','001','VERIFIED',null);
                """);
    }

    private static MockHttpServletRequestBuilder copy() {
        return get(COPY).header("X-Internal-Key", "test-only-key");
    }

    private JsonNode data(MockHttpServletRequestBuilder request) throws Exception {
        return JSON.readTree(mvc.perform(request).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString()).get("data");
    }

    private ResultActions ids(String path, String ids) throws Exception {
        return mvc.perform(post(path).header("X-Internal-Key", "test-only-key")
                .contentType("application/json").content("{\"productIds\":[" + ids + "]}"));
    }

    private String imageVersion(String path) throws Exception {
        return JSON.readTree(ids(path, "\"001\"").andExpect(status().isOk()).andReturn().getResponse()
                .getContentAsString()).at("/data/items/0/imageVersion").asString(null);
    }

    @Test
    void fullCopyVisitsEveryProductOnceIncludingDeleted() throws Exception {
        var seen = new ArrayList<String>();
        String cursor = null;
        do {
            var request = copy().param("size", "2");
            if (cursor != null) { request.param("cursor", cursor); }
            JsonNode page = data(request);
            page.get("items").forEach(item -> seen.add(item.get("productId").asString()));
            cursor = page.get("nextCursor").asString(null);
            assertThat(page.get("hasNext").asBoolean()).isEqualTo(cursor != null);
        } while (cursor != null);
        assertThat(seen).containsExactly("001", "01", "1", "B", "a");
    }

    @Test
    void copyItemIsBatchItemPlusDeletedAt() throws Exception {
        JsonNode items = data(copy()).get("items");
        JsonNode batch = JSON.readTree(ids(BATCH, "\"001\"").andReturn().getResponse().getContentAsString())
                .at("/data/items/0");
        var expected = ((tools.jackson.databind.node.ObjectNode) batch.deepCopy()).putNull("deletedAt");
        assertThat(items.get(0)).isEqualTo(expected);
        assertThat(items.get(0).at("/allergens/0/relationType").asString()).isEqualTo("MAY_CONTAIN");
        assertThat(items.get(4).get("deletedAt").asString()).isEqualTo("2026-12-23T00:00:00Z");
    }

    @Test
    void incrementalCopyKeepsTheSameRangeAcrossPages() throws Exception {
        // 경계 시각의 변경을 놓치지 않도록 같은 시각도 포함한다.
        JsonNode first = data(copy().param("updatedSince", "2026-12-22T09:00:00+09:00").param("size", "1"));
        assertThat(first.at("/items/0/productId").asString()).isEqualTo("1");
        String cursor = first.get("nextCursor").asString();
        JsonNode rest = data(copy().param("cursor", cursor));
        assertThat(rest.get("items").findValuesAsString("productId")).containsExactly("B", "a");
        assertThat(rest.get("hasNext").asBoolean()).isFalse();
        data(copy().param("cursor", cursor).param("updatedSince", "2026-12-22T00:00:00Z"));
        mvc.perform(copy().param("cursor", cursor).param("updatedSince", "2026-12-23T00:00:00Z"))
                .andExpect(status().isBadRequest());
        assertThat(data(copy().param("updatedSince", "2027-01-01T00:00:00Z")).get("items")).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({"size,0", "size,501", "size,x", "updatedSince,2026-12-22", "updatedSince,+999999999-01-01T00:00:00Z",
            "updatedSince,0001-01-01T00:00:00+09:00",
            "cursor,!!", "cursor,''", "cursor,YWJj", "cursor,eApi"})
    void invalidCopyRequests(String name, String value) throws Exception {
        mvc.perform(copy().param(name, value)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"));
    }

    @Test
    void displayReturnsOneImageAndSeparatesProductsThatCannotBeShown() throws Exception {
        jdbc.execute("INSERT INTO catalog.product_image VALUES ('i','001','https://img/a2','GALLERY',1)");
        // 01 품절, 1 판매 상태 미확인, a 삭제, B 이미지 없음
        ids(DISPLAY, "\"01\",\"missing\",\"001\",\"1\",\"a\",\"B\",\"01\"").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[*].productId", contains("01", "001")))
                .andExpect(jsonPath("$.data.missingProductIds", contains("missing", "1", "a", "B")))
                .andExpect(jsonPath("$.data.items[0].saleStatus").value("SOLD_OUT"))
                .andExpect(jsonPath("$.data.items[0].observedAt").value("2026-12-21T00:00:00Z"))
                .andExpect(jsonPath("$.data.items[1].productVersion").value("17"))
                .andExpect(jsonPath("$.data.items[1].name").value("A"))
                .andExpect(jsonPath("$.data.items[1].imageUrl").value("https://img/a"))
                .andExpect(jsonPath("$.data.items[1].price.amount").value(790))
                .andExpect(jsonPath("$.data.items[1].price.currency").value("KRW"))
                .andExpect(jsonPath("$.data.items[1].saleStatus").value("ON_SALE"))
                .andExpect(jsonPath("$.data.items[1].observedAt").value("2026-12-19T00:00:00Z"));
    }

    @Test
    void displayHidesUnknownPriceAndBlankName() throws Exception {
        jdbc.execute("UPDATE catalog.product SET price_krw=null WHERE product_id='001'");
        jdbc.execute("UPDATE catalog.product SET name=' ' WHERE product_id='01'");
        ids(DISPLAY, "\"001\",\"01\"").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items", empty()))
                .andExpect(jsonPath("$.data.missingProductIds", contains("001", "01")));
    }

    @Test
    void imageVersionIsSharedAndChangesWithUrlsOrOrder() throws Exception {
        String single = imageVersion(BATCH);
        assertThat(single).matches("[0-9a-f]{64}").isEqualTo(imageVersion(DISPLAY));
        jdbc.execute("""
                INSERT INTO catalog.product_image VALUES ('x','001','https://img/x','GALLERY',1),
                    ('y','001','https://img/y','GALLERY',2),('d','001','https://img/detail','DETAIL',0)
                """);
        String gallery = imageVersion(BATCH);
        assertThat(gallery).isNotEqualTo(single).isEqualTo(imageVersion(DISPLAY)).isEqualTo(imageVersion(BATCH));
        JsonNode candidate = data(get("/internal/v1/products/candidates").param("keyword", "a")
                .header("X-Internal-Key", "test-only-key")).at("/items/0");
        assertThat(candidate.get("productId").asString()).isEqualTo("001");
        assertThat(candidate.get("imageVersion").asString()).isEqualTo(gallery);
        jdbc.execute("UPDATE catalog.product_image SET sort_order=3 WHERE image_id='x'");
        assertThat(imageVersion(BATCH)).isNotEqualTo(gallery).isEqualTo(imageVersion(DISPLAY));
    }

    @Test
    void displayInputLimits() throws Exception {
        String max = String.join(",", Collections.nCopies(200, "\"001\""));
        ids(DISPLAY, max).andExpect(status().isOk()).andExpect(jsonPath("$.data.items", hasSize(1)));
        ids(DISPLAY, max + ",\"001\"").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("TOO_MANY_IDS"));
        for (String invalid : List.of("", "1", "null", "\" \"", "\"" + "a".repeat(65) + "\"")) {
            ids(DISPLAY, invalid).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"));
        }
        mvc.perform(post(DISPLAY).header("X-Internal-Key", "test-only-key").contentType("application/json").content("{}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void displaySupplyFailureIs503() throws Exception {
        jdbc.execute("ALTER TABLE catalog.product_image RENAME TO product_image_off");
        try {
            ids(DISPLAY, "\"001\"").andExpect(status().isServiceUnavailable())
                    .andExpect(jsonPath("$.error.code").value("DISPLAY_NOT_READY"));
        } finally {
            jdbc.execute("ALTER TABLE catalog.product_image_off RENAME TO product_image");
        }
    }

    @Test
    void internalKeyIsRequired() throws Exception {
        for (var request : List.of(get(COPY), get(COPY).header("X-Internal-Key", "wrong"),
                post(DISPLAY).contentType("application/json").content("{}"),
                post(DISPLAY).header("X-Internal-Key", "wrong").contentType("application/json").content("{}"))) {
            mvc.perform(request).andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.error.code").value("UNAUTHORIZED"));
        }
    }
}
