package com.yorijori.community.controller;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.yorijori.common.security.ServiceRequestAuth;
import com.yorijori.community.config.ApiPaths;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** API-COM-I01을 PostgreSQL로 확인한다. */
@SpringBootTest(properties = "INTERNAL_API_KEY=test-key")
@AutoConfigureMockMvc
@ActiveProfiles("pgtest")
@Testcontainers(disabledWithoutDocker = true)
@Tag("postgres")
class InternalFeedControllerTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:18-alpine")
            .withUrlParam("currentSchema", "community");

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        jdbc.execute("TRUNCATE post, post_product, post_photo, post_hashtag, post_like, post_bookmark, product_snapshot");
        insertPost("f1", "PUBLISHED");
    }

    @Test
    void returnsCompositionSavedWhenPosted() throws Exception {
        jdbc.update("UPDATE post SET servings = 4 WHERE post_id = 'f1'");
        jdbc.update("INSERT INTO post_photo VALUES ('ph2', 'f1', 2, 'https://img/2.png'), ('ph1', 'f1', 1, 'https://img/1.png')");
        jdbc.update("INSERT INTO post_product (post_id, position, product_id, quantity, product_name_snapshot) "
                + "VALUES ('f1', 2, 'sold-out', 1, '품절 상품'), ('f1', 1, 'p1', 3, '상품'), ('f1', 3, 'not-received', 2, '복사본 없음')");
        jdbc.update("INSERT INTO product_snapshot (product_id, name, list_price_krw, price_krw, is_sold_out, "
                + "catalog_version, source_revision) VALUES ('sold-out', '품절 상품', 1000, 1000, true, 'v1', 1)");

        // X-User-Id 없이 조회된다
        getComposition("f1", "test-key").andExpect(status().isOk()).andExpect(content().json("""
                {"success":true,"error":null,"data":{
                  "feedId":"f1","title":"집들이 한상","imageUrl":"https://img/1.png","authorNickname":"작성자",
                  "servings":4,
                  "items":[{"productId":"p1","quantity":3},{"productId":"sold-out","quantity":1},
                           {"productId":"not-received","quantity":2}]}}""", JsonCompareMode.STRICT));
    }

    @Test
    void imageUrlAndServingsAreNullWhenMissing() throws Exception {
        getComposition("f1", "test-key").andExpect(status().isOk()).andExpect(content().json("""
                {"success":true,"error":null,"data":{
                  "feedId":"f1","title":"집들이 한상","imageUrl":null,"authorNickname":"작성자",
                  "servings":null,"items":[]}}""",
                JsonCompareMode.STRICT));
    }

    @Test
    void missingOrUnpublishedFeedReturnsNotFound() throws Exception {
        insertPost("hidden", "ANY_OTHER_STATUS");

        for (String feedId : List.of("none", "hidden")) {
            getComposition(feedId, "test-key").andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("FEED_NOT_FOUND"));
        }
    }

    @Test
    void requestWithoutValidKeyIsUnauthorized() throws Exception {
        mockMvc.perform(get(path("f1")).header("X-User-Id", "viewer")).andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("UNAUTHORIZED"));
        // 키가 틀리면 피드가 있는지도 알 수 없다
        for (String feedId : List.of("f1", "none")) {
            getComposition(feedId, "wrong-key").andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.error.code").value("UNAUTHORIZED"));
        }
    }

    @Test
    void unknownInternalPathReturnsNotFound() throws Exception {
        mockMvc.perform(get("/internal/v1/unknown")).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("ENDPOINT_NOT_FOUND"));
    }

    private ResultActions getComposition(String feedId, String key) throws Exception {
        return mockMvc.perform(get(path(feedId)).header(ServiceRequestAuth.INTERNAL_HEADER, key));
    }

    private static String path(String feedId) {
        return ApiPaths.INTERNAL_FEEDS + "/" + feedId + "/composition";
    }

    private void insertPost(String feedId, String status) {
        jdbc.update("INSERT INTO post (post_id, author_user_id, author_nickname_snapshot, purchase_combination_id, "
                + "purchase_order_id, purchase_verified_at, title, situation_code, status) "
                + "VALUES (?, 'author', '작성자', ?, 'o1', now(), '집들이 한상', 'HOUSEWARMING', ?)",
                feedId, "pc-" + feedId, status);
    }
}
