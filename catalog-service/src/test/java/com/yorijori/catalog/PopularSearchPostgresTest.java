package com.yorijori.catalog;

import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.yorijori.catalog.client.SearchSafetyProvider;
import com.yorijori.catalog.client.SearchSafetyProvider.Context;
import com.yorijori.catalog.exception.SearchErrorCode;
import com.yorijori.catalog.service.PopularSearchService;
import com.yorijori.common.exception.BusinessException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(properties = {
        "INTERNAL_API_KEY=test-only", "spring.cloud.config.enabled=false", "eureka.client.enabled=false",
        "spring.data.redis.password=test-only-not-used", "management.health.redis.enabled=false",
        "catalog.search.token-key=dGVzdC1vbmx5LXJhbmRvbS1rZXktMzItYnl0ZXMtbG9uZyEh",
        "catalog.search.dictionary-version=d1", "catalog.search.allergen-codes=MILK,SOY,EGG",
        "catalog.search.popular-schedule-enabled=false"
})
@AutoConfigureMockMvc
@Testcontainers(disabledWithoutDocker = true)
@Tag("postgres")
class PopularSearchPostgresTest {
    private static final String SEARCH = "/api/v1/products/search";
    private static final String POPULAR = SEARCH + "/popular";
    private static final String SELECTIONS = SEARCH + "/selections";
    // 한국 시각 12월 22일 18시 20분. 지금 순위의 집계 구간은 21일 18시 이상 22일 18시 미만이다.
    private static final Instant NOW = Instant.parse("2026-12-22T09:20:00Z");
    private static final Instant HOUR = Instant.parse("2026-12-22T09:00:00Z");
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Container @ServiceConnection
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:18-alpine")
            .withUrlParam("currentSchema", "catalog");
    @Autowired JdbcTemplate jdbc;
    @Autowired MockMvc mvc;
    @Autowired PopularSearchService popular;
    @MockitoBean SearchSafetyProvider safety;
    @MockitoBean Clock clock;

    @BeforeEach
    void seed() {
        jdbc.execute("TRUNCATE catalog.product, catalog.dictionary_release, catalog.recent_search_state, "
                + "catalog.search_query_execution, catalog.search_product_metric, catalog.popular_search_publication CASCADE");
        when(clock.instant()).thenReturn(NOW);
        when(clock.getZone()).thenReturn(ZoneOffset.UTC);
        allergies();
        startedAt(HOUR.minus(Duration.ofHours(24)));
        jdbc.update("INSERT INTO catalog.dictionary_release VALUES ('d1', ?, 'PUBLISHED', now())", "a".repeat(64));
        jdbc.update("""
                INSERT INTO catalog.product (product_id,name,brand,image_url,catalog_version,is_sold_out,popularity_score) VALUES
                    ('001','검은콩 두유','abc','https://img.example/001.jpg','c1',false,0.9),
                    ('01','흰 우유','abc',' ','c1',true,0.8),
                    ('1','계란 두유','abc',NULL,'c1',false,0.7),
                    ('10','감자','abc',NULL,'c1',false,0.6),
                    ('2','오트 두유','abc',NULL,'c1',false,0.5),
                    ('3','당근','abc',NULL,'c1',false,0.4),
                    ('unknown','판매 미확인','abc',NULL,'c1',NULL,0.3)
                """);
        jdbc.update("""
                INSERT INTO catalog.product_allergen VALUES
                    ('SOY','CONTAINS','001','VERIFIED','검수'),('MILK','CONTAINS','01','VERIFIED','검수'),
                    ('EGG','CONTAINS','1','VERIFIED','검수'),('SOY','CONTAINS','10','VERIFIED','검수'),
                    ('SOY','CONTAINS','2','UNVERIFIED',NULL)
                """);
    }

    private void allergies(String... codes) {
        when(safety.current(anyString())).thenReturn(new Context(List.of(codes), List.of(), "d1", "1"));
    }
    private void startedAt(Instant at) {
        jdbc.update("UPDATE catalog.popular_search_collection SET started_at = ?", Timestamp.from(at));
    }
    private void metric(Instant bucket, String product, long count) {
        jdbc.update("INSERT INTO catalog.search_product_metric VALUES (?,?,?)", Timestamp.from(bucket), product, count);
    }
    private long count(String table) { return jdbc.queryForObject("SELECT count(*) FROM catalog." + table, Long.class); }
    private ResultActions ranking() throws Exception { return mvc.perform(get(POPULAR).header("X-User-Id", "u1")); }
    private static UUID v7(Instant at, long sequence) {
        return new UUID((at.toEpochMilli() << 16) | 0x7000L, 0x8000000000000000L | sequence);
    }
    private JsonNode search(String path, long sequence, String... size) throws Exception {
        var request = get(path).header("X-User-Id", "u1").param("keyword", "abc")
                .header("Search-Request-Id", v7(clock.instant(), sequence));
        if (size.length > 0) { request.param("size", size); }
        return JSON.readTree(mvc.perform(request).andExpect(status().isOk()).andReturn().getResponse()
                .getContentAsString()).get("data");
    }
    private static Map<String, Object> body(JsonNode result, String product, String source) {
        return new java.util.HashMap<>(Map.of("queryId", result.get("queryId").asString(), "productId", product,
                "source", source, "selectionToken", result.get("selectionToken").asString()));
    }
    private ResultActions select(String user, Map<String, Object> body) throws Exception {
        return mvc.perform(post(SELECTIONS).header("X-User-Id", user).contentType("application/json")
                .content(JSON.writeValueAsString(body)));
    }
    private long searchCount(String product) {
        return jdbc.queryForObject("SELECT coalesce(sum(search_count),0) FROM catalog.search_product_metric WHERE product_id=?",
                Long.class, product);
    }

    // ---- API-CAT-008 ----

    @Test
    void selectionIsCountedOncePerExecutionAndProductInItsHour() throws Exception {
        JsonNode result = search(SEARCH, 1);
        for (int i = 0; i < 2; i++) {
            select("u1", body(result, "001", "RESULTS")).andExpect(status().isOk())
                    .andExpect(jsonPath("$.success").value(true)).andExpect(jsonPath("$.data").value(nullValue()));
        }
        select("u1", body(result, "01", "RESULTS")).andExpect(status().isOk());
        select("u1", body(search(SEARCH, 2), "001", "RESULTS")).andExpect(status().isOk());
        select("u1", body(search(SEARCH + "/autocomplete", 3), "001", "AUTOCOMPLETE")).andExpect(status().isOk());

        assertEquals(3, searchCount("001"));
        assertEquals(1, searchCount("01"));
        assertEquals(List.of(Timestamp.from(HOUR)),
                jdbc.queryForList("SELECT DISTINCT bucket_start FROM catalog.search_product_metric", Timestamp.class));
    }

    @Test
    void concurrentDuplicatesAreCountedOnce() throws Exception {
        var body = body(search(SEARCH, 1), "001", "RESULTS");
        Callable<Integer> call = () -> select("u1", body).andReturn().getResponse().getStatus();
        var pool = Executors.newFixedThreadPool(4);
        try {
            for (var future : pool.invokeAll(List.of(call, call, call, call))) { assertEquals(200, future.get()); }
        } finally { pool.shutdownNow(); }
        assertEquals(1, searchCount("001"));
    }

    @Test
    void selectionOutsideTheProofIsForbidden() throws Exception {
        JsonNode first = search(SEARCH, 1, "2");
        JsonNode other = search(SEARCH, 2, "2");
        var wrongQuery = body(first, "001", "RESULTS");
        wrongQuery.put("queryId", other.get("queryId").asString());
        var forged = body(first, "001", "RESULTS");
        forged.put("selectionToken", first.get("selectionToken").asString() + "x");
        var garbage = body(first, "001", "RESULTS");
        garbage.put("selectionToken", "garbage");
        // 10은 첫 페이지(2개)에 없던 상품이다.
        for (var body : List.of(wrongQuery, forged, garbage, body(first, "10", "RESULTS"), body(first, "001", "AUTOCOMPLETE"))) {
            select("u1", body).andExpect(status().isForbidden()).andExpect(jsonPath("$.error.code").value("FORBIDDEN"));
        }
        select("u2", body(first, "001", "RESULTS")).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("FORBIDDEN"));
        assertEquals(0, count("search_product_selection"));
        assertEquals(0, count("search_product_metric"));
    }

    @Test
    void selectionExpiresThirtyMinutesAfterTheSearch() throws Exception {
        var body = body(search(SEARCH, 1), "001", "RESULTS");
        when(clock.instant()).thenReturn(NOW.plusSeconds(1799));
        select("u1", body).andExpect(status().isOk());
        when(clock.instant()).thenReturn(NOW.plusSeconds(1800));
        select("u1", body).andExpect(status().isGone()).andExpect(jsonPath("$.error.code").value("SEARCH_QUERY_EXPIRED"));
        assertEquals(1, searchCount("001"));
    }

    @Test
    void selectionRequiresMemberAndEveryField() throws Exception {
        var valid = body(search(SEARCH, 1), "001", "RESULTS");
        mvc.perform(post(SELECTIONS).contentType("application/json").content(JSON.writeValueAsString(valid)))
                .andExpect(status().isUnauthorized());
        for (String field : List.copyOf(valid.keySet())) {
            var missing = new java.util.HashMap<>(valid);
            missing.remove(field);
            select("u1", missing).andExpect(status().isBadRequest()).andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"));
        }
        for (var bad : Map.of("queryId", "not-uuid", "source", "POPULAR").entrySet()) {
            var changed = new java.util.HashMap<>(valid);
            changed.put(bad.getKey(), bad.getValue());
            select("u1", changed).andExpect(status().isBadRequest());
        }
    }

    @Test
    void withdrawnMemberIsBlocked() throws Exception {
        var body = body(search(SEARCH, 1), "001", "RESULTS");
        jdbc.update("UPDATE catalog.recent_search_state SET withdrawn_at=now()");
        select("u1", body).andExpect(status().isForbidden()).andExpect(jsonPath("$.error.code").value("ACCOUNT_BLOCKED"));
        ranking().andExpect(status().isForbidden()).andExpect(jsonPath("$.error.code").value("ACCOUNT_BLOCKED"));
        assertEquals(0, count("search_product_selection"));
    }

    @Test
    void metricFailureRollsBackTheSelection() throws Exception {
        var body = body(search(SEARCH, 1), "001", "RESULTS");
        jdbc.execute("ALTER TABLE catalog.search_product_metric ADD CONSTRAINT fail_metric CHECK (search_count < 0)");
        try {
            select("u1", body).andExpect(status().isServiceUnavailable())
                    .andExpect(jsonPath("$.error.code").value("SERVICE_UNAVAILABLE"));
        } finally {
            jdbc.execute("ALTER TABLE catalog.search_product_metric DROP CONSTRAINT fail_metric");
        }
        assertEquals(0, count("search_product_selection"));
        select("u1", body).andExpect(status().isOk());
        assertEquals(1, searchCount("001"));
    }

    @Test
    void executionsAreRemovedAfterADayButCountsRemain() throws Exception {
        select("u1", body(search(SEARCH, 1), "001", "RESULTS")).andExpect(status().isOk());
        when(clock.instant()).thenReturn(NOW.plus(Duration.ofHours(24)).minusSeconds(1));
        popular.deleteExpiredExecutions();
        assertEquals(1, count("search_query_execution"));
        when(clock.instant()).thenReturn(NOW.plus(Duration.ofHours(24)));
        popular.deleteExpiredExecutions();
        assertEquals(0, count("search_query_execution"));
        assertEquals(0, count("search_product_selection"));
        assertEquals(1, searchCount("001"));
    }

    // ---- API-CAT-007 ----

    @Test
    void ranksTheLastTwentyFourCompleteHours() throws Exception {
        metric(HOUR.minus(Duration.ofHours(25)), "3", 100);  // 구간보다 이전
        metric(HOUR, "3", 100);                              // 아직 끝나지 않은 시간
        metric(HOUR.minus(Duration.ofHours(24)), "001", 2);  // 구간의 첫 시간
        metric(HOUR.minus(Duration.ofHours(1)), "001", 3);   // 구간의 마지막 시간
        metric(HOUR.minus(Duration.ofHours(1)), "2", 4);
        metric(HOUR.minus(Duration.ofHours(1)), "10", 4);
        metric(HOUR.minus(Duration.ofHours(1)), "01", 4);
        popular.publish();
        ranking().andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(jsonPath("$.data.aggregatedAt").value("2026-12-22T09:00:00Z"))
                .andExpect(jsonPath("$.data.items[*].productId", contains("001", "01", "10", "2")))
                .andExpect(jsonPath("$.data.items[*].rank", contains(1, 2, 3, 4)))
                .andExpect(jsonPath("$.data.items[0].name").value("검은콩 두유"))
                .andExpect(jsonPath("$.data.items[0].thumbnailUrl").value("https://img.example/001.jpg"))
                .andExpect(jsonPath("$.data.items[1].thumbnailUrl").value(nullValue()))
                .andExpect(jsonPath("$.data.items[0].length()").value(4));
    }

    @Test
    void publishesFiveSellableProductsAndKeepsPublishedValues() throws Exception {
        long votes = 10;
        jdbc.update("UPDATE catalog.product SET deleted_at=now() WHERE product_id='3'");
        for (String id : List.of("unknown", "3", "001", "01", "1", "10", "2")) {
            metric(HOUR.minus(Duration.ofHours(1)), id, votes--);
        }
        jdbc.update("INSERT INTO catalog.product (product_id,name,catalog_version,is_sold_out) VALUES ('6th','여섯째','c1',false)");
        metric(HOUR.minus(Duration.ofHours(1)), "6th", 1);
        popular.publish();
        jdbc.update("UPDATE catalog.product SET name='바뀐 이름' WHERE product_id='001'");
        jdbc.update("UPDATE catalog.product SET deleted_at=now() WHERE product_id='01'");
        metric(HOUR.minus(Duration.ofHours(2)), "2", 100);
        popular.publish();
        ranking().andExpect(jsonPath("$.data.items[*].productId", contains("001", "1", "10", "2")))
                .andExpect(jsonPath("$.data.items[*].rank", contains(1, 3, 4, 5)))
                .andExpect(jsonPath("$.data.items[0].name").value("검은콩 두유"));
    }

    @Test
    void allergyHidesRanksWithoutRenumbering() throws Exception {
        long votes = 10;
        for (String id : List.of("001", "01", "1", "2", "10")) { metric(HOUR.minus(Duration.ofHours(1)), id, votes--); }
        popular.publish();
        allergies("MILK");
        // 2는 알레르기 정보가 검수되지 않아 일반 검색과 같이 숨긴다.
        ranking().andExpect(status().isOk()).andExpect(jsonPath("$.data.items[*].rank", contains(1, 3, 5)));
        allergies("MILK", "SOY", "EGG");
        ranking().andExpect(status().isOk()).andExpect(jsonPath("$.data.items").isEmpty());
    }

    @Test
    void unavailableSafetyNeverFallsBackToUnfilteredRanking() throws Exception {
        metric(HOUR.minus(Duration.ofHours(1)), "001", 1);
        popular.publish();
        when(safety.current(anyString())).thenThrow(new BusinessException(SearchErrorCode.SAFETY_CONTEXT_NOT_READY));
        ranking().andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.error.code").value("SAFETY_CONTEXT_NOT_READY"));
        allergiesFromOtherDictionary();
        ranking().andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.error.code").value("SAFETY_CONTEXT_NOT_READY"));
        allergies("MILK");
        jdbc.update("UPDATE catalog.product_allergen SET verification_status='UNVERIFIED'");
        ranking().andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.error.code").value("SAFETY_CONTEXT_NOT_READY"));
    }

    private void allergiesFromOtherDictionary() {
        org.mockito.Mockito.doReturn(new Context(List.of(), List.of(), "other", "1")).when(safety).current(anyString());
    }

    @Test
    void emptyWindowIsDifferentFromNotReady() throws Exception {
        startedAt(HOUR.minus(Duration.ofHours(23)));
        ranking().andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.error.code").value("POPULAR_SEARCH_NOT_READY"));
        startedAt(HOUR.minus(Duration.ofHours(24)));
        popular.publish();
        ranking().andExpect(status().isOk()).andExpect(jsonPath("$.data.items").isArray())
                .andExpect(jsonPath("$.data.items").isEmpty());
    }

    @Test
    void firstRequestAfterTheHourDoesNotWaitForTheSchedule() throws Exception {
        metric(HOUR.minus(Duration.ofHours(24)), "001", 1);
        metric(HOUR, "10", 1);
        popular.publish();
        ranking().andExpect(jsonPath("$.data.items[*].productId", contains("001")));
        when(clock.instant()).thenReturn(HOUR.plus(Duration.ofHours(1)));
        ranking().andExpect(status().isOk()).andExpect(jsonPath("$.data.aggregatedAt").value("2026-12-22T10:00:00Z"))
                .andExpect(jsonPath("$.data.items[*].productId", contains("10")));
        assertEquals(2, count("popular_search_publication"));
    }

    @Test
    void failedPublicationNeverFallsBackToThePreviousHour() throws Exception {
        popular.publish();
        when(clock.instant()).thenReturn(HOUR.plus(Duration.ofHours(1)));
        jdbc.execute("ALTER TABLE catalog.popular_search_publication ADD CONSTRAINT fail_publish CHECK (window_end < '2026-12-22T10:00:00Z')");
        try {
            ranking().andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.error.code").value("POPULAR_SEARCH_NOT_READY"));
        } finally {
            jdbc.execute("ALTER TABLE catalog.popular_search_publication DROP CONSTRAINT fail_publish");
        }
    }

    @Test
    void nothingIsPublishedUntilTwentyFourFullHoursAreCollected() {
        startedAt(HOUR.minus(Duration.ofHours(24)).plusSeconds(1));
        popular.publish();
        assertEquals(0, count("popular_search_publication"));
        when(clock.instant()).thenReturn(NOW.plus(Duration.ofHours(1)));
        popular.publish();
        assertEquals(1, count("popular_search_publication"));
    }

    @Test
    void popularRequiresMember() throws Exception {
        mvc.perform(get(POPULAR)).andExpect(status().isUnauthorized());
    }

    @Test
    void migrationRecordsWhenCollectionStarted() {
        assertEquals(1, count("popular_search_collection"));
        assertTrue(jdbc.queryForObject("SELECT success FROM catalog.flyway_schema_history WHERE version='4'", Boolean.class));
        assertFalse(jdbc.queryForList("SELECT started_at FROM catalog.popular_search_collection").isEmpty());
    }
}
