package com.yorijori.community.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.yorijori.community.FakeIdentityServer;
import com.yorijori.community.config.ApiPaths;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** API-COM-002를 PostgreSQL과 가짜 identity-service로 확인한다. 게시 API(3.6.9)가 아직 없어 글은 DB에 직접 넣는다. */
@SpringBootTest(properties = {
        "clients.internal-key=test-key",
        "spring.cloud.openfeign.client.config.default.read-timeout=500"})
@AutoConfigureMockMvc
@ActiveProfiles("pgtest")
@Testcontainers(disabledWithoutDocker = true)
@Tag("postgres")
class FeedDetailTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:18-alpine")
            .withUrlParam("currentSchema", "community");

    private static final FakeIdentityServer identity = new FakeIdentityServer();

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private CircuitBreakerRegistry circuitBreakers;

    @DynamicPropertySource
    static void identityUrl(DynamicPropertyRegistry registry) {
        registry.add("clients.identity.url", identity::url);
    }

    @AfterAll
    static void stopIdentity() {
        identity.stop();
    }

    @BeforeEach
    void setUp() {
        identity.requests.clear();
        identity.returnsUser("author", "새이름", "https://img/me.png");
        circuitBreakers.getAllCircuitBreakers().forEach(CircuitBreaker::reset);

        jdbc.execute("TRUNCATE post, post_product, post_photo, post_hashtag, hashtag, post_like, post_bookmark, "
                + "product_snapshot");
        insertPost("f1", "PUBLISHED");
    }

    @Test
    void returnsFeedInSavedOrder() throws Exception {
        jdbc.update("INSERT INTO post_photo VALUES ('ph2', 'f1', 2, 'https://img/2.png'), ('ph1', 'f1', 1, 'https://img/1.png')");
        jdbc.update("INSERT INTO hashtag VALUES ('h1', '집들이', '집들이'), ('h2', '와인', '와인')");
        jdbc.update("INSERT INTO post_hashtag VALUES ('f1', 'h1', 2), ('f1', 'h2', 1)");
        insertItem(2, "p2", 1);
        insertItem(1, "p1", 3);
        insertProduct("p1", "3000", "2500", "false", "NULL");
        insertProduct("p2", "9000", "9000", "true", "NULL");

        getDetail("viewer").andExpect(status().isOk()).andExpect(content().json("""
                {"success":true,"error":null,"data":{
                  "feedId":"f1","imageUrls":["https://img/1.png","https://img/2.png"],
                  "title":"집들이 한상","intro":"소개","sharedAt":"2026-12-22T01:02:03Z",
                  "author":{"nickname":"옛이름","profileImageUrl":"https://img/me.png"},
                  "hashtags":["와인","집들이"],"situation":"HOUSEWARMING","servings":null,
                  "likeCount":7,"likedByMe":false,"bookmarkedByMe":false,"isMine":false,
                  "purchaseCombinationId":null,
                  "items":[
                    {"productId":"p1","name":"게시 때 이름 p1","imageUrl":"https://img/p1.png","quantity":3,
                     "price":3000,"discountPrice":2500,"soldOut":false},
                    {"productId":"p2","name":"게시 때 이름 p2","imageUrl":"https://img/p2.png","quantity":1,
                     "price":9000,"discountPrice":9000,"soldOut":true}],
                  "totalAmount":7500,"soldOutCount":1}}""", JsonCompareMode.STRICT));

        assertThat(identity.requests).containsExactly("POST /internal/v1/users/batch test-key {\"userIds\":[\"author\"]}");
    }

    @Test
    void unavailableOrUnknownProductsAreSoldOut() throws Exception {
        insertProduct("deleted", "1000", "1000", "false", "now()");
        insertProduct("no-price", "1000", "NULL", "false", "NULL");
        insertProduct("unknown-stock", "1000", "1000", "NULL", "NULL");
        insertProduct("on-sale", "1000", "800", "false", "NULL");
        insertItem(1, "deleted", 1);
        insertItem(2, "no-price", 1);
        insertItem(3, "unknown-stock", 1);
        insertItem(4, "not-received", 5);
        insertItem(5, "on-sale", 2);

        getDetail("viewer")
                .andExpect(jsonPath("$.data.items[?(@.soldOut == false)].productId").value("on-sale"))
                .andExpect(jsonPath("$.data.items[3].price").isEmpty())
                .andExpect(jsonPath("$.data.totalAmount").value(1600))
                .andExpect(jsonPath("$.data.soldOutCount").value(4));
    }

    @Test
    void showsReactionsAndOwnershipOfCurrentUserOnly() throws Exception {
        jdbc.update("INSERT INTO post_like (user_id, post_id) VALUES ('liker', 'f1')");
        jdbc.update("INSERT INTO post_bookmark (user_id, post_id) VALUES ('keeper', 'f1')");

        expectMine("liker", true, false, false);
        expectMine("keeper", false, true, false);
        expectMine("author", false, false, true);
    }

    @Test
    void missingOrUnpublishedFeedReturnsNotFound() throws Exception {
        insertPost("hidden", "ANY_OTHER_STATUS");

        for (String feedId : List.of("none", "hidden")) {
            mockMvc.perform(get(ApiPaths.FEEDS + "/" + feedId).header("X-User-Id", "author"))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("FEED_NOT_FOUND"));
        }
        assertThat(identity.requests).isEmpty();
    }

    @Test
    void requestWithoutUserIdIsUnauthorized() throws Exception {
        mockMvc.perform(get(ApiPaths.FEEDS + "/f1"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("UNAUTHORIZED"));
        getDetail(" ").andExpect(status().isUnauthorized());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"success\":true,\"data\":{\"items\":[],\"notFoundIds\":[\"author\"]},\"error\":null}",
            "{\"success\":true,\"data\":null,\"error\":null}",
            "not json"})
    void showsFeedWithoutImageWhenProfileIsMissing(String body) throws Exception {
        identity.body = body;
        expectNoProfileImage();
    }

    @ParameterizedTest
    @ValueSource(ints = {401, 500})
    void showsFeedWithoutImageWhenIdentityFails(int status) throws Exception {
        identity.status = status;
        expectNoProfileImage();
    }

    @Test
    void showsFeedWithoutImageWhenIdentityIsSlow() throws Exception {
        identity.delayMillis = 1500;
        long startedAt = System.nanoTime();
        expectNoProfileImage();
        assertThat(System.nanoTime() - startedAt).isLessThan(1_400_000_000L);
    }

    @Test
    void stopsCallingIdentityAfterRepeatedServerErrors() throws Exception {
        identity.status = 500;
        for (int i = 0; i < 12; i++) {
            expectNoProfileImage();
        }
        assertThat(identity.requests).hasSize(10);
    }

    @Test
    void clientErrorsDoNotOpenCircuit() throws Exception {
        identity.status = 401;
        for (int i = 0; i < 12; i++) {
            expectNoProfileImage();
        }
        assertThat(identity.requests).hasSize(12);
    }

    private ResultActions getDetail(String userId) throws Exception {
        return mockMvc.perform(get(ApiPaths.FEEDS + "/f1").header("X-User-Id", userId));
    }

    private void expectMine(String userId, boolean liked, boolean bookmarked, boolean mine) throws Exception {
        getDetail(userId)
                .andExpect(jsonPath("$.data.likedByMe").value(liked))
                .andExpect(jsonPath("$.data.bookmarkedByMe").value(bookmarked))
                .andExpect(jsonPath("$.data.isMine").value(mine))
                .andExpect(jsonPath("$.data.purchaseCombinationId").value(mine ? "pc-f1" : null));
    }

    private void expectNoProfileImage() throws Exception {
        getDetail("viewer").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.author.nickname").value("옛이름"))
                .andExpect(jsonPath("$.data.author.profileImageUrl").isEmpty());
    }

    private void insertPost(String feedId, String status) {
        jdbc.update("""
                INSERT INTO post (post_id, author_user_id, author_nickname_snapshot, purchase_combination_id,
                                  purchase_order_id, purchase_verified_at, title, introduction, situation_code,
                                  like_count, status, published_at)
                VALUES (?, 'author', '옛이름', ?, 'o1', now(), '집들이 한상', '소개', 'HOUSEWARMING', 7, ?,
                        '2026-12-22T10:02:03+09:00')""", feedId, "pc-" + feedId, status);
    }

    private void insertItem(int position, String productId, int quantity) {
        jdbc.update("INSERT INTO post_product (post_id, position, product_id, quantity, product_name_snapshot) "
                + "VALUES ('f1', ?, ?, ?, ?)", position, productId, quantity, "게시 때 이름 " + productId);
    }

    private void insertProduct(String productId, String listPrice, String salePrice, String soldOut, String deletedAt) {
        jdbc.update("""
                INSERT INTO product_snapshot (product_id, name, image_url, list_price_krw, price_krw, is_sold_out,
                                              deleted_at, catalog_version, source_revision)
                VALUES (?, '현재 이름', ?, %s, %s, %s, %s, 'v1', 1)""".formatted(listPrice, salePrice, soldOut, deletedAt),
                productId, "https://img/" + productId + ".png");
    }
}
