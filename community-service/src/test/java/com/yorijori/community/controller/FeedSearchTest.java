package com.yorijori.community.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.yorijori.community.PgBigmPostgres;
import com.yorijori.community.config.ApiPaths;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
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
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** API-COM-007을 PostgreSQL로 확인한다. 게시 API(3.6.9)가 아직 없어 글은 DB에 직접 넣는다. */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("pgtest")
@Testcontainers(disabledWithoutDocker = true)
@Tag("postgres")
class FeedSearchTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer postgres = PgBigmPostgres.create();

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        jdbc.execute("TRUNCATE post, post_product, post_photo, post_hashtag, hashtag, post_like, post_bookmark, "
                + "product_snapshot");
    }

    @ParameterizedTest
    @CsvSource({"집들이,title", "한입,intro", "와인,tag", "김밥,product", "비비고,brand"})
    void keywordIsFoundInFivePlaces(String keyword, String expected) throws Exception {
        insertOnePerPlace();

        assertThat(ids("keyword", keyword)).containsExactly(expected);
    }

    @ParameterizedTest
    @ValueSource(strings = {"cj", "CJ", "ＣＪ", "  cj  비비고 ", "#cj"})
    void keywordIgnoresCaseWidthSpacesAndLeadingHash(String keyword) throws Exception {
        insertOnePerPlace();

        assertThat(ids("keyword", keyword)).containsExactly("brand");
    }

    @Test
    void wildcardsAreFoundLiterally() throws Exception {
        insertPost("percent", "100% 과일", 0);
        insertPost("underscore", "a_b", 0);
        insertPost("backslash", "a\\b", 0);
        insertPost("plain", "1000 과일 aXb", 0);

        assertThat(ids("keyword", "100%")).containsExactly("percent");
        assertThat(ids("keyword", "a_b")).containsExactly("underscore");
        assertThat(ids("keyword", "a\\b")).containsExactly("backslash");
        assertThat(ids("keyword", "%")).containsExactly("percent");
    }

    @Test
    void hashtagAndBrandMatchWholeValue() throws Exception {
        insertPost("camping", "제목", 0);
        insertPost("camping-food", "제목", 0);
        insertHashtags("camping", "캠핑");
        insertHashtags("camping-food", "캠핑음식");
        insertItem("camping", "p1", "CJ 비비고", 1000, 1);
        insertItem("camping-food", "p2", "CJ", 1000, 1);

        assertThat(ids("hashtag", "캠핑")).containsExactly("camping");
        assertThat(ids("hashtag", "#캠핑")).containsExactly("camping");
        assertThat(ids("brand", "cj")).containsExactly("camping-food");
        assertThat(ids("keyword", "cj")).containsExactlyInAnyOrder("camping", "camping-food");
    }

    @Test
    void allConditionsMustMatch() throws Exception {
        insertPost("all", "집들이 한상", 0);
        insertPost("no-tag", "집들이 한상", 0);
        insertPost("no-brand", "집들이 한상", 0);
        insertHashtags("all", "와인");
        insertHashtags("no-brand", "와인");
        insertItem("all", "p1", "CJ", 1000, 1);
        insertItem("no-tag", "p2", "CJ", 1000, 1);

        assertThat(ids("keyword", "집들이", "hashtag", "와인", "brand", "CJ")).containsExactly("all");
    }

    @Test
    void withoutConditionsItIsTheSameAsFeedList() throws Exception {
        insertOnePerPlace();
        for (String sort : List.of("POPULAR", "LATEST")) {
            String list = body(mockMvc.perform(get(ApiPaths.FEEDS).param("sort", sort).header("X-User-Id", "viewer")));
            // 빈 값과 공백, #만 있는 값도 조건이 없는 것이다
            String search = body(search("sort", sort, "keyword", " # ", "hashtag", "#", "brand", " ",
                    "situation", "", "priceRange", "", "headcount", ""));

            assertThat(JsonPath.<Object>read(search, "$.data.items")).isEqualTo(JsonPath.read(list, "$.data.items"));
            assertThat(JsonPath.<Integer>read(search, "$.data.totalCount")).isEqualTo(5);
            assertThat(JsonPath.<List<String>>read(search, "$.data.relatedHashtags")).isEmpty();
        }
    }

    @Test
    void situationMatchesStoredCode() throws Exception {
        List<String> codes = List.of("PICNIC", "BIRTHDAY", "HOME_PARTY", "CAMPING", "LATE_NIGHT", "HOUSEWARMING");
        for (String code : codes) {
            insertPost(code, "제목", 0);
            jdbc.update("UPDATE post SET situation_code = ? WHERE post_id = ?", code, code);
        }
        insertPost("other", "제목", 0);

        for (String code : codes) {
            assertThat(ids("situation", code)).containsExactly(code);
        }
        assertThat(ids()).hasSize(7).contains("other");
    }

    // 경계 금액이 한 구간에만 나온다. 품절 상품은 금액에서 뺀다
    @ParameterizedTest
    @CsvSource({"0,UNDER_10K", "10000,UNDER_10K", "10001,10K_30K", "30000,10K_30K", "30001,30K_50K",
        "49999,30K_50K", "50000,OVER_50K"})
    void priceRangeUsesTotalAmount(int amount, String expected) throws Exception {
        insertPost("f1", "제목", 0);
        if (amount > 0) {
            insertItem("f1", "p1", null, amount, 1);
        }
        insertItem("f1", "sold-out", null, 70000, 1);
        jdbc.update("UPDATE product_snapshot SET is_sold_out = true WHERE product_id = 'sold-out'");

        for (String range : List.of("UNDER_10K", "10K_30K", "30K_50K", "OVER_50K")) {
            assertThat(ids("priceRange", range)).as(range).hasSize(range.equals(expected) ? 1 : 0);
        }
    }

    @Test
    void headcountUsesServings() throws Exception {
        for (int servings = 1; servings <= 6; servings++) {
            insertPost("s" + servings, "제목", 10 - servings);
            jdbc.update("UPDATE post SET servings = ? WHERE post_id = ?", servings, "s" + servings);
        }
        insertPost("unknown", "제목", 0);

        assertThat(ids("headcount", "ONE")).containsExactly("s1");
        assertThat(ids("headcount", "TWO")).containsExactly("s2");
        assertThat(ids("headcount", "THREE_FOUR")).containsExactly("s3", "s4");
        assertThat(ids("headcount", "FIVE_PLUS")).containsExactly("s5", "s6");
        assertThat(ids()).hasSize(7).contains("unknown");
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 3, 6})
    void pagesThroughResultsWithoutGapsOrDuplicates(int size) throws Exception {
        for (String id : List.of("a", "b", "c", "d", "e", "f")) {
            insertPost(id, "집들이", id.equals("d") ? 9 : 5);
            insertItem(id, "p-" + id, null, 20000, 1);
        }
        insertPost("other", "캠핑", 100);

        List<String> feedIds = new ArrayList<>();
        String cursor = "";
        for (int page = 0; page < 10 && cursor != null; page++) {
            String body = body(search("keyword", "집들이", "priceRange", "10K_30K", "size", "" + size, "cursor", cursor));
            assertThat(JsonPath.<Integer>read(body, "$.data.totalCount")).isEqualTo(6);
            feedIds.addAll(JsonPath.<List<String>>read(body, "$.data.items[*].feedId"));
            cursor = JsonPath.read(body, "$.data.nextCursor");
            assertThat(JsonPath.<Boolean>read(body, "$.data.hasNext")).isEqualTo(cursor != null);
        }

        assertThat(feedIds).containsExactly("d", "f", "e", "c", "b", "a");
    }

    @Test
    void relatedHashtagsAreTopFiveWithoutSearchedTagAndIgnoreFilters() throws Exception {
        insertPost("f1", "집들이", 0);
        insertPost("f2", "집들이", 0);
        insertPost("f3", "집들이", 0);
        insertPost("other", "캠핑", 0);
        insertHashtags("f1", "집들이", "와인", "치즈", "파티");
        insertHashtags("f2", "집들이", "와인", "치즈", "홈파티", "간식");
        insertHashtags("f3", "집들이", "와인", "디저트");
        insertHashtags("other", "캠핑");

        // 와인 3, 치즈 2, 나머지는 1개씩이라 이름순
        List<String> expected = List.of("와인", "치즈", "간식", "디저트", "파티");
        assertThat(related("keyword", "집들이")).isEqualTo(expected);
        assertThat(related("hashtag", "#집들이")).isEqualTo(expected);
        assertThat(related("keyword", "집들이", "situation", "PICNIC", "priceRange", "OVER_50K",
                "headcount", "ONE")).isEqualTo(expected);
        assertThat(related("priceRange", "UNDER_10K")).isEmpty();
    }

    @Test
    void noResultIsEmptyAndHiddenFeedsAreExcluded() throws Exception {
        insertPost("hidden", "집들이", 100);
        insertHashtags("hidden", "와인");
        jdbc.update("UPDATE post SET status = 'ANY_OTHER_STATUS'");

        search("keyword", "집들이").andExpect(status().isOk()).andExpect(content().json("""
                {"success":true,"error":null,"data":{
                  "totalCount":0,"items":[],"relatedHashtags":[],"nextCursor":null,"hasNext":false}}""",
                JsonCompareMode.STRICT));
    }

    @ParameterizedTest
    @CsvSource({"sort,OLDEST", "size,0", "size,51", "cursor,!!", "priceRange,FROM_10K_TO_30K", "priceRange,CHEAP",
        "headcount,SIX", "situation,PARTY", "situation,picnic", "keyword,가나다라마바사아자차가나다라마바사아자차가나다라마바사아자차가"})
    void invalidParametersAreRejected(String name, String value) throws Exception {
        search(name, value).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"));
    }

    @Test
    void nulCharacterIsRejected() throws Exception {
        search("keyword", "a\0b").andExpect(status().isBadRequest());
        search("brand", "a\0b").andExpect(status().isBadRequest());
    }

    @Test
    void thirtyEmojisAreAllowed() throws Exception {
        search("keyword", "🍎".repeat(30)).andExpect(status().isOk());
        search("keyword", "🍎".repeat(31)).andExpect(status().isBadRequest());
    }

    @Test
    void requestWithoutUserIdIsUnauthorized() throws Exception {
        mockMvc.perform(get(ApiPaths.FEEDS + "/search")).andExpect(status().isUnauthorized());
    }

    /** 색인 식과 검색 식이 달라지면 색인을 쓰지 않는다. API를 부른 뒤 DB가 센 색인 사용 횟수로 확인한다. */
    @Test
    void twoCharacterKeywordUsesAllBigmIndexes() throws Exception {
        jdbc.execute("""
                INSERT INTO post (post_id, author_user_id, author_nickname_snapshot, purchase_combination_id,
                                  purchase_order_id, purchase_verified_at, title, introduction, situation_code)
                SELECT 'b' || i, 'author', '작성자', 'pc' || i, 'o1', now(), md5(i::text)::varchar(30), md5(i::text), 'ANY'
                  FROM generate_series(1, 20000) i""");
        jdbc.execute("INSERT INTO post_product (post_id, position, product_id, quantity, product_name_snapshot) "
                + "SELECT post_id, 1, post_id, 1, md5(post_id) FROM post");
        jdbc.execute("INSERT INTO product_snapshot (product_id, name, brand, catalog_version, source_revision) "
                + "SELECT post_id, 'x', md5(post_id), 'v1', 1 FROM post");
        jdbc.execute("INSERT INTO hashtag SELECT post_id, md5(post_id), md5(post_id) FROM post");
        jdbc.execute("INSERT INTO post_hashtag SELECT post_id, post_id, 1 FROM post");
        jdbc.execute("VACUUM ANALYZE post, post_product, product_snapshot, hashtag, post_hashtag");

        assertThat(ids("keyword", "김밥")).isEmpty();

        List<String> unused = List.of();
        for (int i = 0; i < 150; i++) { // 사용 횟수는 연결이 쉬는 동안 늦게 기록된다
            unused = jdbc.queryForList("SELECT indexrelname FROM pg_stat_user_indexes "
                    + "WHERE indexrelname LIKE '%\\_bigm' AND idx_scan = 0", String.class);
            if (unused.isEmpty()) {
                break;
            }
            Thread.sleep(100);
        }
        assertThat(unused).isEmpty();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM pg_stat_user_indexes WHERE indexrelname LIKE '%\\_bigm'",
                Integer.class)).isEqualTo(5);
    }

    /** 찾는 곳마다 피드 하나씩. 상품명은 게시할 때 저장한 이름에서 찾는다. */
    private void insertOnePerPlace() {
        insertPost("title", "집들이 한상", 5);
        insertPost("intro", "제목", 4);
        jdbc.update("UPDATE post SET introduction = '한입 간식' WHERE post_id = 'intro'");
        insertPost("tag", "제목", 3);
        insertHashtags("tag", "와인");
        insertPost("product", "제목", 2);
        insertItem("product", "p1", null, 3000, 1);
        jdbc.update("UPDATE post_product SET product_name_snapshot = '참치김밥' WHERE post_id = 'product'");
        insertPost("brand", "제목", 1);
        insertItem("brand", "p2", "CJ 비비고", 3000, 1);
    }

    private List<String> ids(String... params) throws Exception {
        String body = body(search(params));
        List<String> ids = JsonPath.read(body, "$.data.items[*].feedId");
        assertThat(JsonPath.<Integer>read(body, "$.data.totalCount")).isEqualTo(ids.size());
        return ids;
    }

    private List<String> related(String... params) throws Exception {
        return JsonPath.read(body(search(params)), "$.data.relatedHashtags");
    }

    private ResultActions search(String... params) throws Exception {
        MockHttpServletRequestBuilder request = get(ApiPaths.FEEDS + "/search").header("X-User-Id", "viewer");
        for (int i = 0; i < params.length; i += 2) {
            request.param(params[i], params[i + 1]);
        }
        return mockMvc.perform(request);
    }

    private static String body(ResultActions result) throws Exception {
        return result.andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private void insertPost(String feedId, String title, int likeCount) {
        jdbc.update("""
                INSERT INTO post (post_id, author_user_id, author_nickname_snapshot, purchase_combination_id,
                                  purchase_order_id, purchase_verified_at, title, situation_code, like_count, published_at)
                VALUES (?, 'author', '작성자', ?, 'o1', now(), ?, 'ANY', ?, '2026-12-22T00:00:00Z')""",
                feedId, "pc-" + feedId, title, likeCount);
    }

    private void insertHashtags(String feedId, String... names) {
        for (int i = 0; i < names.length; i++) {
            jdbc.update("INSERT INTO hashtag VALUES (?, ?, ?) ON CONFLICT DO NOTHING", names[i], names[i], names[i]);
            jdbc.update("INSERT INTO post_hashtag VALUES (?, ?, ?)", feedId, names[i], i + 1);
        }
    }

    private void insertItem(String feedId, String productId, String brand, int price, int quantity) {
        jdbc.update("""
                INSERT INTO post_product (post_id, position, product_id, quantity, product_name_snapshot)
                SELECT ?, COUNT(*) + 1, ?, ?, '이름' FROM post_product WHERE post_id = ?""",
                feedId, productId, quantity, feedId);
        jdbc.update("""
                INSERT INTO product_snapshot (product_id, name, brand, price_krw, is_sold_out, catalog_version, source_revision)
                VALUES (?, '현재 이름', ?, ?, false, 'v1', 1)""", productId, brand, price);
    }
}
