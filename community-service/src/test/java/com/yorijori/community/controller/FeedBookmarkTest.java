package com.yorijori.community.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.yorijori.community.FakeIdentityServer;
import com.yorijori.community.config.ApiPaths;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** API-COM-005·006을 PostgreSQL로 확인한다. */
@SpringBootTest(properties = "springdoc.api-docs.enabled=true")
@AutoConfigureMockMvc
@ActiveProfiles("pgtest")
@Testcontainers(disabledWithoutDocker = true)
@Tag("postgres")
class FeedBookmarkTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:18-alpine")
            .withUrlParam("currentSchema", "community");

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
        identity.returnsUser("author", "작성자", "https://img/me.png");
        jdbc.execute("TRUNCATE post, post_product, post_photo, post_hashtag, post_like, post_bookmark");
        insertPost("f1", "PUBLISHED");
    }

    @Test
    void savesAndCancelsOnlyForCurrentUser() throws Exception {
        save("f1", "other");

        save("f1", "viewer").andExpect(status().isOk()).andExpect(content().json("""
                {"success":true,"data":{"feedId":"f1","bookmarked":true},"error":null}""", JsonCompareMode.STRICT));
        expectBookmarkedInDetail("viewer", true);

        cancel("f1", "viewer").andExpect(status().isOk()).andExpect(content().json("""
                {"success":true,"data":{"feedId":"f1","bookmarked":false},"error":null}""", JsonCompareMode.STRICT));
        expectBookmarkedInDetail("viewer", false);
        expectBookmarkedInDetail("other", true);
        assertThat(rowCount()).isEqualTo(2);
    }

    @Test
    void repeatedRequestsKeepState() throws Exception {
        cancel("f1", "viewer").andExpect(status().isOk());
        assertThat(rowCount()).isZero();

        save("f1", "viewer");
        makeOlder();
        OffsetDateTime savedAt = time("created_at");
        save("f1", "viewer").andExpect(status().isOk());
        assertThat(time("created_at")).isEqualTo(savedAt);

        cancel("f1", "viewer");
        makeOlder();
        OffsetDateTime cancelledAt = time("deleted_at");
        cancel("f1", "viewer").andExpect(status().isOk());
        assertThat(time("deleted_at")).isEqualTo(cancelledAt);
    }

    @Test
    void savingAgainRevivesRowWithNewTime() throws Exception {
        save("f1", "viewer");
        cancel("f1", "viewer");
        makeOlder();
        OffsetDateTime before = time("created_at");

        save("f1", "viewer").andExpect(status().isOk());

        assertThat(time("created_at")).isAfter(before);
        assertThat(rowCount()).isEqualTo(1);
        expectBookmarkedInDetail("viewer", true);
    }

    @Test
    void ownFeedCannotBeSaved() throws Exception {
        save("f1", "author").andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("CANNOT_BOOKMARK_OWN_FEED"));
        assertThat(rowCount()).isZero();

        cancel("f1", "author").andExpect(status().isOk()).andExpect(jsonPath("$.data.bookmarked").value(false));
    }

    @Test
    void missingOrUnpublishedFeedReturnsNotFound() throws Exception {
        insertPost("hidden", "ANY_OTHER_STATUS");

        for (String feedId : List.of("none", "hidden")) {
            // 게시 상태가 아니면 본인 글이어도 404다
            for (String userId : List.of("viewer", "author")) {
                save(feedId, userId).andExpect(status().isNotFound())
                        .andExpect(jsonPath("$.error.code").value("FEED_NOT_FOUND"));
                cancel(feedId, userId).andExpect(status().isNotFound())
                        .andExpect(jsonPath("$.error.code").value("FEED_NOT_FOUND"));
            }
        }
        assertThat(rowCount()).isZero();
    }

    @Test
    void requestWithoutUserIdIsUnauthorized() throws Exception {
        for (HttpMethod method : List.of(HttpMethod.PUT, HttpMethod.DELETE)) {
            mockMvc.perform(MockMvcRequestBuilders.request(method, path("f1")))
                    .andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.error.code").value("UNAUTHORIZED"));
        }
    }

    @Test
    void concurrentRequestsKeepOneRow() throws Exception {
        int threads = 8;
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Integer>> results = new ArrayList<>();
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        try {
            for (int i = 0; i < threads; i++) {
                boolean saving = i % 2 == 0;
                results.add(executor.submit(() -> {
                    start.await();
                    int failures = 0;
                    for (int n = 0; n < 20; n++) {
                        ResultActions result = saving ? save("f1", "viewer") : cancel("f1", "viewer");
                        failures += result.andReturn().getResponse().getStatus() == 200 ? 0 : 1;
                    }
                    return failures;
                }));
            }
            start.countDown();
            for (Future<Integer> result : results) {
                assertThat(result.get()).isZero();
            }
        } finally {
            executor.shutdownNow();
        }
        assertThat(rowCount()).isEqualTo(1);
    }

    @Test
    void databaseErrorShowsConstraintWithoutUserId() throws Exception {
        save("f1", "viewer");

        assertThatThrownBy(() -> jdbc.update("INSERT INTO post_bookmark (user_id, post_id) VALUES (?, ?)", "viewer", "f1"))
                .hasMessageContaining("pk_post_bookmark")
                .hasMessageNotContaining("viewer");
    }

    @Test
    void apiDocsShowCommunityApis() throws Exception {
        mockMvc.perform(get("/v3/api-docs")).andExpect(status().isOk())
                .andExpect(jsonPath("$.paths['/api/v1/feeds'].get.summary").value("API-COM-001 피드 목록 조회"))
                .andExpect(jsonPath("$.paths['/api/v1/feeds/{feedId}'].get.summary").value("API-COM-002 피드 상세 조회"))
                .andExpect(jsonPath("$.paths['/api/v1/feeds/{feedId}/bookmark'].put.summary").value("API-COM-005 피드 저장"))
                .andExpect(jsonPath("$.paths['/api/v1/feeds/{feedId}/bookmark'].delete.summary")
                        .value("API-COM-006 피드 저장 해제"));
    }

    private ResultActions save(String feedId, String userId) throws Exception {
        return mockMvc.perform(put(path(feedId)).header("X-User-Id", userId));
    }

    private ResultActions cancel(String feedId, String userId) throws Exception {
        return mockMvc.perform(delete(path(feedId)).header("X-User-Id", userId));
    }

    private static String path(String feedId) {
        return ApiPaths.FEEDS + "/" + feedId + "/bookmark";
    }

    private void expectBookmarkedInDetail(String userId, boolean bookmarked) throws Exception {
        mockMvc.perform(get(ApiPaths.FEEDS + "/f1").header("X-User-Id", userId))
                .andExpect(jsonPath("$.data.bookmarkedByMe").value(bookmarked));
    }

    private void makeOlder() {
        jdbc.update("UPDATE post_bookmark SET created_at = created_at - interval '1 day', "
                + "deleted_at = deleted_at - interval '1 day'");
    }

    private OffsetDateTime time(String column) {
        return jdbc.queryForObject("SELECT " + column + " FROM post_bookmark WHERE user_id = 'viewer'", OffsetDateTime.class);
    }

    private int rowCount() {
        return jdbc.queryForObject("SELECT count(*) FROM post_bookmark", Integer.class);
    }

    private void insertPost(String postId, String status) {
        jdbc.update("INSERT INTO post (post_id, author_user_id, author_nickname_snapshot, purchase_combination_id, "
                + "purchase_order_id, purchase_verified_at, title, situation_code, status) "
                + "VALUES (?, 'author', '작성자', ?, 'o1', now(), '제목', 'PARTY', ?)", postId, "comb-" + postId, status);
    }
}
