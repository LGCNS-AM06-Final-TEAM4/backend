package com.yorijori.community.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.yorijori.community.FakeIdentityServer;
import com.yorijori.community.config.ApiPaths;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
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

/** API-COM-001·017을 PostgreSQL로 확인한다. 게시 API(3.6.9)가 아직 없어 글은 DB에 직접 넣는다. */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("pgtest")
@Testcontainers(disabledWithoutDocker = true)
@Tag("postgres")
class FeedListTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:18-alpine")
            .withUrlParam("currentSchema", "community");

    private static final String POPULAR_COMBINATIONS = "/popular-combinations";

    private static final FakeIdentityServer identity = new FakeIdentityServer();

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbc;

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
        jdbc.execute("TRUNCATE post, post_product, post_photo, post_hashtag, hashtag, post_like, post_bookmark, "
                + "product_snapshot");
    }

    @Test
    void returnsCardWithFirstPhotoAndCurrentAmount() throws Exception {
        insertPost("f1", 7, "2026-12-22T01:02:03Z");
        jdbc.update("INSERT INTO post_photo VALUES ('ph2', 'f1', 2, 'https://img/2.png'), ('ph1', 'f1', 1, 'https://img/1.png')");
        jdbc.update("INSERT INTO hashtag VALUES ('h1', '집들이', '집들이'), ('h2', '와인', '와인')");
        jdbc.update("INSERT INTO post_hashtag VALUES ('f1', 'h1', 2), ('f1', 'h2', 1)");
        insertProduct("on-sale", "2500", "false", "NULL");
        insertProduct("on-sale-too", "800", "false", "NULL");
        insertProduct("sold-out", "9000", "true", "NULL");
        insertProduct("deleted", "1000", "false", "now()");
        insertProduct("no-price", "NULL", "false", "NULL");
        insertProduct("unknown-stock", "1000", "NULL", "NULL");
        insertItems("f1", "on-sale", "on-sale-too", "sold-out", "deleted", "no-price", "unknown-stock", "not-received");

        list("").andExpect(status().isOk()).andExpect(content().json("""
                {"success":true,"error":null,"data":{
                  "items":[{"feedId":"f1","imageUrl":"https://img/1.png","title":"제목 f1","itemCount":7,
                            "totalAmount":6600,"hashtags":["와인","집들이"],"authorNickname":"작성자","likeCount":7}],
                  "nextCursor":null,"hasNext":false}}""", JsonCompareMode.STRICT));

        // 목록과 상세의 금액이 같다. 목록은 작성자 사진을 주지 않아 identity를 부르지 않는다
        assertThat(identity.requests).isEmpty();
        mockMvc.perform(get(ApiPaths.FEEDS + "/f1").header("X-User-Id", "viewer"))
                .andExpect(jsonPath("$.data.totalAmount").value(6600));
    }

    @Test
    void returnsEmptyDefaultsWhenFeedHasNoDetails() throws Exception {
        insertPost("f1", 0, "2026-12-22T01:02:03Z");

        list("").andExpect(content().json("""
                {"success":true,"error":null,"data":{
                  "items":[{"feedId":"f1","imageUrl":null,"title":"제목 f1","itemCount":0,"totalAmount":0,
                            "hashtags":[],"authorNickname":"작성자","likeCount":0}],
                  "nextCursor":null,"hasNext":false}}""", JsonCompareMode.STRICT));
    }

    @Test
    void returnsEmptyListWithoutPublishedFeeds() throws Exception {
        insertPost("hidden", 100, "2026-12-22T01:02:03Z");
        jdbc.update("UPDATE post SET status = 'ANY_OTHER_STATUS'");

        list("").andExpect(status().isOk()).andExpect(content().json("""
                {"success":true,"error":null,"data":{"items":[],"nextCursor":null,"hasNext":false}}""",
                JsonCompareMode.STRICT));
    }

    // 좋아요 수와 시각이 같은 피드, 1마이크로초만 다른 피드를 섞어 묶음 크기마다 끝까지 넘겨 본다
    @ParameterizedTest
    @ValueSource(ints = {1, 2, 3, 6, 7})
    void pagesThroughTiesWithoutGapsOrDuplicates(int size) throws Exception {
        insertPost("a", 5, "2026-12-22T00:00:00.000001Z");
        insertPost("b", 5, "2026-12-22T00:00:00.000002Z");
        insertPost("c", 5, "2026-12-22T00:00:00.000002Z");
        insertPost("d", 9, "2026-12-20T00:00:00Z");
        insertPost("e", 0, "2026-12-23T00:00:00Z");
        insertPost("f", 0, "2026-12-22T00:00:00.000002Z");

        assertThat(readAll("POPULAR", size)).containsExactly("d", "c", "b", "a", "e", "f");
        assertThat(readAll("LATEST", size)).containsExactly("e", "f", "c", "b", "a", "d");
    }

    @Test
    void usesPopularSortAndTwentyItemsByDefault() throws Exception {
        for (int i = 10; i <= 30; i++) {
            insertPost("f" + i, i, "2026-12-22T00:00:00Z");
        }

        list("").andExpect(jsonPath("$.data.items.length()").value(20))
                .andExpect(jsonPath("$.data.items[0].feedId").value("f30"))
                .andExpect(jsonPath("$.data.hasNext").value(true));
        list("?size=50").andExpect(jsonPath("$.data.items.length()").value(21))
                .andExpect(jsonPath("$.data.hasNext").value(false));
    }

    @ParameterizedTest
    @ValueSource(strings = {"?sort=OLDEST", "?size=0", "?size=51", "?size=abc", "?cursor=!!", "?cursor=YWJj"})
    void invalidParametersAreRejected(String query) throws Exception {
        expectValidationError(query);
    }

    @ParameterizedTest
    @CsvSource({
            "LATEST|1|1|f1",                       // 다른 정렬에서 받은 커서
            "POPULAR|99999999999|1|f1",            // int를 넘는 좋아요 수
            "POPULAR|1|9999999999999999999|f1",    // long을 넘는 시각
            "POPULAR|1|-1|f1",
            "POPULAR|1|1|",
            "POPULAR|1|1|f'1"})
    void tamperedCursorIsRejected(String value) throws Exception {
        expectValidationError("?sort=POPULAR&cursor="
                + Base64.getUrlEncoder().withoutPadding().encodeToString(value.getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void requestWithoutUserIdIsUnauthorized() throws Exception {
        mockMvc.perform(get(ApiPaths.FEEDS)).andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("UNAUTHORIZED"));
    }

    @Test
    void popularCombinationsReturnOnlyCardFields() throws Exception {
        insertPost("f1", 7, "2026-12-22T01:02:03Z");
        insertPost("hidden", 100, "2026-12-22T01:02:03Z");
        jdbc.update("UPDATE post SET status = 'ANY_OTHER_STATUS' WHERE post_id = 'hidden'");
        jdbc.update("INSERT INTO post_photo VALUES ('ph2', 'f1', 2, 'https://img/2.png'), ('ph1', 'f1', 1, 'https://img/1.png')");
        insertProduct("on-sale", "2500", "false", "NULL");
        insertProduct("sold-out", "9000", "true", "NULL");
        insertItems("f1", "on-sale", "sold-out");

        list(POPULAR_COMBINATIONS).andExpect(status().isOk()).andExpect(content().json("""
                {"success":true,"error":null,"data":{
                  "items":[{"feedId":"f1","imageUrl":"https://img/1.png","title":"제목 f1","itemCount":2,
                            "totalAmount":5000,"likeCount":7}]}}""", JsonCompareMode.STRICT));
    }

    @Test
    void popularCombinationsFollowPopularFeedOrder() throws Exception {
        for (int i = 10; i <= 21; i++) {
            insertPost("f" + i, i / 3, "2026-12-22T00:00:00Z"); // 좋아요 수가 같은 피드를 섞는다
        }

        List<String> popularFeeds = readAll("POPULAR", 50);
        assertThat(popularCombinationIds("")).isEqualTo(popularFeeds.subList(0, 10));
        assertThat(popularCombinationIds("?size=3")).isEqualTo(popularFeeds.subList(0, 3));
        assertThat(popularCombinationIds("?size=50")).isEqualTo(popularFeeds);
    }

    @Test
    void popularCombinationsAreEmptyWithoutFeeds() throws Exception {
        list(POPULAR_COMBINATIONS).andExpect(status().isOk()).andExpect(content().json("""
                {"success":true,"error":null,"data":{"items":[]}}""", JsonCompareMode.STRICT));
    }

    @ParameterizedTest
    @ValueSource(strings = {"?size=0", "?size=51", "?size=abc"})
    void popularCombinationsRejectInvalidSize(String query) throws Exception {
        expectValidationError(POPULAR_COMBINATIONS + query);
    }

    @Test
    void popularCombinationsRequireUserId() throws Exception {
        mockMvc.perform(get(ApiPaths.FEEDS + POPULAR_COMBINATIONS)).andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("UNAUTHORIZED"));
    }

    private List<String> popularCombinationIds(String query) throws Exception {
        String body = list(POPULAR_COMBINATIONS + query).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return JsonPath.read(body, "$.data.items[*].feedId");
    }

    private List<String> readAll(String sort, int size) throws Exception {
        List<String> feedIds = new ArrayList<>();
        String cursor = "";
        // 커서가 앞으로 나아가지 않으면 끝없이 돌지 않고 실패하게 한다
        for (int page = 0; page < 10; page++) {
            String body = list("?sort=" + sort + "&size=" + size + "&cursor=" + cursor)
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
            feedIds.addAll(JsonPath.<List<String>>read(body, "$.data.items[*].feedId"));
            cursor = JsonPath.read(body, "$.data.nextCursor");
            assertThat(JsonPath.<Boolean>read(body, "$.data.hasNext")).isEqualTo(cursor != null);
            if (cursor == null) {
                return feedIds;
            }
        }
        throw new AssertionError("마지막 묶음이 나오지 않음: " + feedIds);
    }

    private ResultActions list(String query) throws Exception {
        return mockMvc.perform(get(ApiPaths.FEEDS + query).header("X-User-Id", "viewer"));
    }

    private void expectValidationError(String query) throws Exception {
        list(query).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"));
    }

    private void insertPost(String feedId, int likeCount, String publishedAt) {
        jdbc.update("""
                INSERT INTO post (post_id, author_user_id, author_nickname_snapshot, purchase_combination_id,
                                  purchase_order_id, purchase_verified_at, title, situation_code, like_count, published_at)
                VALUES (?, 'author', '작성자', ?, 'o1', now(), ?, 'HOUSEWARMING', ?, ?::timestamptz)""",
                feedId, "pc-" + feedId, "제목 " + feedId, likeCount, publishedAt);
    }

    /** 수량은 모두 2개다. */
    private void insertItems(String feedId, String... productIds) {
        for (int i = 0; i < productIds.length; i++) {
            jdbc.update("INSERT INTO post_product (post_id, position, product_id, quantity, product_name_snapshot) "
                    + "VALUES (?, ?, ?, 2, '이름')", feedId, i + 1, productIds[i]);
        }
    }

    private void insertProduct(String productId, String salePrice, String soldOut, String deletedAt) {
        jdbc.update("""
                INSERT INTO product_snapshot (product_id, name, list_price_krw, price_krw, is_sold_out,
                                              deleted_at, catalog_version, source_revision)
                VALUES (?, '현재 이름', 10000, %s, %s, %s, 'v1', 1)""".formatted(salePrice, soldOut, deletedAt), productId);
    }
}
