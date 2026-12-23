package com.yorijori.catalog;

import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.yorijori.catalog.client.SearchSafetyProvider;
import com.yorijori.catalog.client.SearchSafetyProvider.Context;
import com.yorijori.catalog.exception.SearchErrorCode;
import com.yorijori.catalog.repository.SearchRepository;
import com.yorijori.catalog.service.SearchTokens;
import com.yorijori.common.exception.BusinessException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import com.yorijori.catalog.config.SearchProperties;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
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
        "catalog.search.ingredient-data-ready=true", "catalog.search.ingredient-dictionary-version=d1",
        "catalog.search.safety-approvals[0].product-id=001", "catalog.search.safety-approvals[0].catalog-version=c1",
        "catalog.search.safety-approvals[0].source-revision=1", "catalog.search.safety-approvals[0].dictionary-version=d1",
        "catalog.search.safety-approvals[1].product-id=01", "catalog.search.safety-approvals[1].catalog-version=c1",
        "catalog.search.safety-approvals[1].source-revision=1", "catalog.search.safety-approvals[1].dictionary-version=d1",
        "catalog.search.safety-approvals[2].product-id=1", "catalog.search.safety-approvals[2].catalog-version=c1",
        "catalog.search.safety-approvals[2].source-revision=1", "catalog.search.safety-approvals[2].dictionary-version=d1"
})
@AutoConfigureMockMvc
@Testcontainers(disabledWithoutDocker = true)
@Tag("postgres")
class ProductSearchPostgresTest {
    private static final String PATH = "/api/v1/products/search";
    private static final String RECENT = PATH + "/recent-keywords";
    private static final Instant NOW = Instant.parse("2026-12-22T09:00:00Z");
    private static final JsonMapper JSON = JsonMapper.builder().build();
    @Container @ServiceConnection
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:18-alpine")
            .withCommand("postgres", "-c", "shared_preload_libraries=pg_stat_statements")
            .withUrlParam("currentSchema", "catalog");
    @Autowired JdbcTemplate jdbc;
    @Autowired MockMvc mvc;
    @Autowired SearchTokens tokens;
    @Autowired SearchRepository repository;
    @MockitoBean SearchSafetyProvider safety;
    @MockitoBean Clock clock;
    @MockitoSpyBean SearchProperties properties;

    @BeforeEach
    void seed() {
        // 이 클래스 전용 Testcontainers DB다. 서비스 트랜잭션의 실제 commit/rollback을 검증한다.
        jdbc.execute("TRUNCATE catalog.product, catalog.ingredient, catalog.dictionary_release, catalog.recent_search_state, "
                + "catalog.search_query_execution, catalog.recent_search, catalog.command_receipt CASCADE");
        when(clock.instant()).thenReturn(NOW);
        when(clock.getZone()).thenReturn(ZoneOffset.UTC);
        when(safety.current(anyString())).thenReturn(new Context(List.of(), List.of(), "d1", "1"));
        jdbc.update("INSERT INTO catalog.dictionary_release VALUES ('d1', ?, 'PUBLISHED', now())", "a".repeat(64));
        jdbc.update("INSERT INTO catalog.recent_search_state VALUES ('u1','u1',0,NULL),('u2','u2',0,NULL)");
        jdbc.update("""
                INSERT INTO catalog.product (product_id,name,brand,catalog_version,source_revision,list_price_krw,price_krw,
                    popularity_score,is_sold_out,allergens_text,ingredients_text) VALUES
                    ('001','검은콩 두유','ＡＢＣ','c1',1,2000,1000,0.9,false,'대두','콩'),
                    ('01','흰 우유','abc','c1',1,2000,1000,0.9,true,'우유','우유'),
                    ('1','계란 두유','abc','c1',1,3000,2000,0.8,NULL,NULL,'계란'),
                    ('10','두유 %_ 특가','abc','c1',1,NULL,NULL,NULL,false,NULL,NULL),
                    ('2','오트 두유','abc','c1',1,2000,999.50,0.1,false,NULL,NULL)
                """);
        jdbc.update("""
                INSERT INTO catalog.product_allergen VALUES
                    ('SOY','CONTAINS','001','VERIFIED','검수1'),('MILK','MAY_CONTAIN','01','VERIFIED','검수2')
                """);
    }

    private MockHttpServletRequestBuilder search() { return get(PATH).principal(() -> "u1").param("keyword", "abc"); }
    private String tag() { return tokens.historyTag(repository.lockAccount("u1")); }
    private UUID v7() { return new UUID((NOW.toEpochMilli() << 16) | 0x7000L, 0x8000000000000001L); }
    private JsonNode data(MockHttpServletRequestBuilder request) throws Exception {
        return JSON.readTree(mvc.perform(request).andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).get("data");
    }
    private long count(String table) { return jdbc.queryForObject("SELECT count(*) FROM catalog." + table, Long.class); }

    @Test
    void memberAuthenticationRejectsAmbiguousGatewayIds() throws Exception {
        mvc.perform(get(PATH).header("X-User-Id", "u1", "u2").param("keyword", "abc")).andExpect(status().isUnauthorized());
        verifyNoInteractions(safety);
    }

    @Test
    void popularSortOriginalIdsUnknownValuesAndOriginalProjection() throws Exception {
        jdbc.update("INSERT INTO catalog.product_read_model VALUES ('001','틀린 이름',NULL,NULL,'wrong',1,'unknown')");
        mvc.perform(search()).andExpect(status().isOk()).andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(jsonPath("$.data.totalCount").value(5))
                .andExpect(jsonPath("$.data.items[*].productId", contains("001","01","1","2","10")))
                .andExpect(jsonPath("$.data.items[0].name").value("검은콩 두유"))
                .andExpect(jsonPath("$.data.items[0].discountRate").value(50))
                .andExpect(jsonPath("$.data.items[2].soldOut").value(nullValue()))
                .andExpect(jsonPath("$.data.items[3].discountPrice").value(nullValue()))
                .andExpect(jsonPath("$.data.items[4].rating").value(nullValue()))
                .andExpect(jsonPath("$.data.queryId").doesNotExist()).andExpect(jsonPath("$.data.selectionToken").doesNotExist());
        assertEquals(0, count("recent_search"));
    }

    @Test
    void priceSortPutsUnknownsLastInBothDirections() throws Exception {
        mvc.perform(search().param("sort","PRICE_ASC")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[*].productId", contains("001","01","1","10","2")));
        mvc.perform(search().param("sort","PRICE_DESC")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[*].productId", contains("1","001","01","10","2")));
    }

    @Test
    void normalizedNameAndBrandUseLiteralPercentUnderscore() throws Exception {
        assertEquals(5, data(get(PATH).principal(() -> "u1").param("keyword","  ＡＢＣ  ")).get("totalCount").asInt());
        JsonNode result = data(get(PATH).principal(() -> "u1").param("keyword","%_"));
        assertEquals(1, result.get("totalCount").asInt());
        assertEquals("10", result.get("items").get(0).get("productId").asText());
    }

    @Test
    void invalidQueriesAndRequestIdsFailBeforeSafety() throws Exception {
        for (String key : List.of("", "\u3000", "x".repeat(256))) {
            mvc.perform(get(PATH).principal(() -> "u1").param("keyword",key)).andExpect(status().isBadRequest());
        }
        mvc.perform(search().param("size","0")).andExpect(status().isBadRequest());
        mvc.perform(search().param("size","101")).andExpect(status().isBadRequest());
        mvc.perform(search().param("sort","INVALID")).andExpect(status().isBadRequest());
        mvc.perform(search().header("Search-Request-Id","1-1-1-1-1")).andExpect(status().isBadRequest());
        verifyNoInteractions(safety);
    }

    @Test
    void allergyFiltersKnownAndUnknownProductsBeforeCountingButNotCannotEatText() throws Exception {
        when(safety.current("u1")).thenReturn(new Context(List.of("MILK"),List.of(),"d1","2"));
        mvc.perform(search()).andExpect(status().isOk()).andExpect(jsonPath("$.data.totalCount").value(2))
                .andExpect(jsonPath("$.data.items[*].productId", contains("001","1")));
        jdbc.update("UPDATE catalog.product_allergen SET verification_status='UNVERIFIED' WHERE product_id='001'");
        assertEquals(1, data(search()).get("totalCount").asInt());
    }

    @Test
    void changedProductRevisionInvalidatesSafetyApproval() throws Exception {
        when(safety.current("u1")).thenReturn(new Context(List.of("MILK"),List.of(),"d1","2"));
        jdbc.update("UPDATE catalog.product SET source_revision=2 WHERE product_id='001'");
        assertEquals(1, data(search()).get("totalCount").asInt());
    }

    @Test
    void safetyFailureDoesNotIssueTokenOrWriteExecutionOrHistory() throws Exception {
        when(safety.current("u1")).thenThrow(new BusinessException(SearchErrorCode.SAFETY_CONTEXT_NOT_READY));
        mvc.perform(search().header("Search-Request-Id",v7()).header("Recent-Search-Version",tag()))
                .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.error.code").value("SAFETY_CONTEXT_NOT_READY"));
        assertEquals(0, count("search_query_execution"));
        assertEquals(0, count("recent_search"));
    }

    @Test
    void invalidDictionaryOrRawAllergenCannotBecomeSafeEmptyResults() throws Exception {
        for (Context context : List.of(new Context(List.of(),List.of(),"other","1"),
                new Context(List.of("UNKNOWN"),List.of(),"d1","1"),
                new Context(List.of(),List.of("raw"),"d1","1"),
                new Context(List.of(),List.of(),"d1","-1"))) {
            when(safety.current("u1")).thenReturn(context);
            mvc.perform(search()).andExpect(status().isServiceUnavailable());
        }
        assertEquals(0, count("search_query_execution"));
    }

    @Test
    void knownNoneCanReturnVerifiedZeroResults() throws Exception {
        JsonNode result = data(get(PATH).principal(() -> "u1").param("keyword","일치없음").header("Search-Request-Id",v7()));
        assertEquals(0, result.get("totalCount").asInt());
        assertEquals(0, result.get("items").size());
        assertTrue(tokens.selection(result.get("selectionToken").asText()).productIds().isEmpty());
    }

    @Test
    void pagesKeepExecutionAndOnlyProveTheirOwnProducts() throws Exception {
        JsonNode first = data(search().param("size","2").header("Search-Request-Id",v7()));
        JsonNode next = data(search().param("size","2").param("cursor",first.get("nextCursor").asText()));
        assertEquals(first.get("queryId"),next.get("queryId"));
        assertEquals(List.of("001","01"),tokens.selection(first.get("selectionToken").asText()).productIds());
        assertEquals(List.of("1","2"),tokens.selection(next.get("selectionToken").asText()).productIds());
        assertEquals(1, count("search_query_execution"));
        assertEquals(0, count("recent_search"));
    }

    @Test
    void cursorRejectsChangedSortSizeOwnerProductOrSafetyVersion() throws Exception {
        String cursor = data(search().param("size","2")).get("nextCursor").asText();
        mvc.perform(search().param("size","2").param("sort","PRICE_ASC").param("cursor",cursor)).andExpect(status().isConflict());
        mvc.perform(search().param("size","3").param("cursor",cursor)).andExpect(status().isConflict());
        mvc.perform(search().principal(() -> "u2").param("size","2").param("cursor",cursor)).andExpect(status().isConflict());
        when(safety.current("u1")).thenReturn(new Context(List.of(),List.of(),"d1","2"));
        mvc.perform(search().param("size","2").param("cursor",cursor)).andExpect(status().isConflict());
        when(safety.current("u1")).thenReturn(new Context(List.of(),List.of(),"d1","1"));
        jdbc.update("UPDATE catalog.product SET price_krw=999 WHERE product_id='1'");
        mvc.perform(search().param("size","2").param("cursor",cursor)).andExpect(status().isConflict());
    }

    @Test
    void cursorExpiresWithoutExtendingOnRetry() throws Exception {
        String cursor = data(search().param("size","2")).get("nextCursor").asText();
        when(clock.instant()).thenReturn(NOW.plusSeconds(1800));
        mvc.perform(search().param("size","2").param("cursor",cursor)).andExpect(status().isGone());
    }

    @Test
    void uuidV7RetriesAreStableAndChangedPayloadConflicts() throws Exception {
        UUID id = v7();
        JsonNode first = data(search().header("Search-Request-Id",id));
        when(clock.instant()).thenReturn(NOW.plusSeconds(600));
        assertEquals(first.get("queryId"),data(search().header("Search-Request-Id",id)).get("queryId"));
        mvc.perform(search().param("sort","PRICE_ASC").header("Search-Request-Id",id))
                .andExpect(status().isUnprocessableEntity());
        assertEquals(1, count("search_query_execution"));
    }

    @Test
    void newOldV7IsRejectedButV4DoesNotGetSelectionToken() throws Exception {
        when(clock.instant()).thenReturn(NOW.plusSeconds(301));
        mvc.perform(search().header("Search-Request-Id",v7())).andExpect(status().isBadRequest());
        JsonNode result = data(search().header("Search-Request-Id",UUID.randomUUID()));
        assertFalse(result.has("selectionToken"));
        assertFalse(result.has("queryId"));
    }

    private MockHttpServletRequestBuilder remove(String keyword, String version, UUID key) {
        return delete(RECENT).principal(() -> "u1").param("keyword", keyword)
                .header("If-Match", version).header("Idempotency-Key", key);
    }

    @Test
    void emptyHistoryHasPrivateAccountTagAndRequiresAuthentication() throws Exception {
        mvc.perform(get(RECENT)).andExpect(status().isUnauthorized());
        mvc.perform(get(RECENT).principal(() -> "new")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items").isEmpty())
                .andExpect(header().string("Cache-Control", allOf(containsString("private"), containsString("no-store"))))
                .andExpect(header().string("ETag", not(tag())));
        assertEquals(0, repository.lockAccount("new").revision());
        verifyNoInteractions(safety);
    }

    @Test
    void deleteIsScopedAndReplayPreservesNewSearch() throws Exception {
        String initial = mvc.perform(get(RECENT).principal(() -> "u1")).andReturn().getResponse().getHeader("ETag");
        data(search().header("Search-Request-Id", UUID.randomUUID()).header("Recent-Search-Version", initial));
        data(get(PATH).principal(() -> "u1").param("keyword", "ＡＢＣ")
                .header("Search-Request-Id", UUID.randomUUID()).header("Recent-Search-Version", tag()));
        String version = tag();
        mvc.perform(get(RECENT).principal(() -> "u1")).andExpect(header().string("ETag", version))
                .andExpect(jsonPath("$.data.items", hasSize(1))).andExpect(jsonPath("$.data.items[0].keyword").value("ＡＢＣ"))
                .andExpect(jsonPath("$.data.items[0].searchedAt").value(NOW.toString()));
        mvc.perform(remove("abc", tokens.historyTag(repository.lockAccount("u2")), UUID.randomUUID()).principal(() -> "u2"))
                .andExpect(status().isNotFound());
        UUID id = UUID.randomUUID();
        mvc.perform(remove(" AbC ", version, id)).andExpect(status().isOk()).andExpect(jsonPath("$.data").value(nullValue()));
        assertEquals(1, count("recent_search"));
        assertEquals(3, repository.lockAccount("u1").revision());
        assertTrue(data(get(RECENT).principal(() -> "u1")).get("items").isEmpty());
        data(search().header("Search-Request-Id", UUID.randomUUID()).header("Recent-Search-Version", tag()));
        mvc.perform(remove(" AbC ", version, id)).andExpect(status().isOk());
        mvc.perform(remove("xyz", version, id)).andExpect(status().is(422));
        mvc.perform(remove("abc", version, UUID.randomUUID())).andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("VERSION_CONFLICT"));
        assertEquals(4, repository.lockAccount("u1").revision());
        assertEquals(1, data(get(RECENT).principal(() -> "u1")).get("items").size());
        jdbc.update("UPDATE catalog.recent_search_state SET withdrawn_at=now() WHERE user_id='u1'");
        mvc.perform(remove(" AbC ", version, id)).andExpect(status().isForbidden());
        mvc.perform(get(RECENT).principal(() -> "u1")).andExpect(status().isForbidden());
    }

    @Test
    void deleteValidatesConditionsAndReplaysMissingResult() throws Exception {
        UUID key = UUID.randomUUID();
        String version = tag();
        mvc.perform(delete(RECENT).principal(() -> "u1").param("keyword", "abc").header("Idempotency-Key", key))
                .andExpect(status().is(428));
        mvc.perform(delete(RECENT).principal(() -> "u1").param("keyword", "abc").header("If-Match", version))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"));
        mvc.perform(delete(RECENT).principal(() -> "u1").header("If-Match", version).header("Idempotency-Key", key))
                .andExpect(status().isBadRequest());
        mvc.perform(remove("abc", version, key).principal(() -> "missing")).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error.code").value("SEARCH_HISTORY_NOT_READY"));
        for (String invalid : List.of("*", "W/" + version, version + "," + version)) {
            mvc.perform(remove("abc", invalid, key)).andExpect(status().isBadRequest());
        }
        mvc.perform(remove("abc", version, key)).andExpect(status().isNotFound());
        data(search().header("Search-Request-Id", UUID.randomUUID()).header("Recent-Search-Version", version));
        mvc.perform(remove("abc", version, key)).andExpect(status().isNotFound());
        mvc.perform(remove("abc", tag(), key)).andExpect(status().is(422));
        jdbc.update("UPDATE catalog.recent_search_state SET lifecycle_key='other' WHERE user_id='u1'");
        mvc.perform(get(RECENT).principal(() -> "u1")).andExpect(status().isServiceUnavailable());
        mvc.perform(remove("abc", version, key)).andExpect(status().isServiceUnavailable());
    }

    @Test
    void lockedHistoryCanBeRetriedAndReceiptFailureRollsBackDeletion() throws Exception {
        data(search().header("Search-Request-Id", UUID.randomUUID()).header("Recent-Search-Version", tag()));
        UUID key = UUID.randomUUID();
        String version = tag();
        try (var connection = jdbc.getDataSource().getConnection(); var statement = connection.createStatement()) {
            connection.setAutoCommit(false);
            statement.execute("SELECT 1 FROM catalog.recent_search_state WHERE user_id='u1' FOR UPDATE");
            mvc.perform(remove("abc", version, key)).andExpect(status().isConflict())
                    .andExpect(jsonPath("$.error.code").value("COMMAND_IN_PROGRESS"));
            connection.rollback();
        }
        jdbc.execute("ALTER TABLE catalog.command_receipt ADD CONSTRAINT fail_delete CHECK (command_type <> 'RECENT_DELETE')");
        try {
            mvc.perform(remove("abc", version, key)).andExpect(status().isServiceUnavailable())
                    .andExpect(jsonPath("$.error.code").value("SAVE_RESULT_UNKNOWN"));
        } finally {
            jdbc.execute("ALTER TABLE catalog.command_receipt DROP CONSTRAINT fail_delete");
        }
        assertEquals(version, tag());
        mvc.perform(remove("abc", version, key)).andExpect(status().isOk());
    }

    @Test
    void historyIsRecordedOnceAndRetryDoesNotResurrectDeletedKeyword() throws Exception {
        UUID id = v7();
        String tag = tag();
        data(search().header("Search-Request-Id",id).header("Recent-Search-Version",tag));
        assertEquals(1, count("recent_search"));
        assertEquals(1, count("command_receipt"));
        jdbc.update("UPDATE catalog.recent_search SET deleted_at=now() WHERE user_id='u1'");
        jdbc.update("UPDATE catalog.recent_search_state SET revision=revision+1 WHERE user_id='u1'");
        data(search().header("Search-Request-Id",id).header("Recent-Search-Version",tag));
        assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM catalog.recent_search WHERE deleted_at IS NULL",Integer.class));
        assertEquals(2,repository.lockAccount("u1").revision());
    }

    @Test
    void historyVersionConflictRollsBackExecutionAndMissingVersionDoesNotRecord() throws Exception {
        mvc.perform(search().header("Search-Request-Id",v7()).header("Recent-Search-Version","\"stale\""))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.error.code").value("VERSION_CONFLICT"));
        assertEquals(0, count("search_query_execution"));
        data(search().header("Search-Request-Id",v7()));
        assertEquals(0, count("recent_search"));
    }

    @Test
    void concurrentSameRequestHasOneHistoryEffectAndCanBeReconfirmed() throws Exception {
        UUID id = v7();
        String version = tag();
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        var executor = Executors.newFixedThreadPool(2);
        try {
            java.util.concurrent.Callable<Integer> submit = () -> {
                ready.countDown();
                if (!start.await(5,TimeUnit.SECONDS)) { throw new IllegalStateException("start timeout"); }
                return mvc.perform(search().header("Search-Request-Id",id).header("Recent-Search-Version",version))
                        .andReturn().getResponse().getStatus();
            };
            var a = executor.submit(submit);
            var b = executor.submit(submit);
            assertTrue(ready.await(5,TimeUnit.SECONDS));
            start.countDown();
            var statuses = List.of(a.get(20,TimeUnit.SECONDS),b.get(20,TimeUnit.SECONDS));
            assertTrue(statuses.contains(200));
            assertTrue(statuses.stream().allMatch(status -> status == 200 || status == 503));
            data(search().header("Search-Request-Id",id).header("Recent-Search-Version",version));
            assertEquals(1,count("search_query_execution"));
            assertEquals(1,count("recent_search"));
            assertEquals(1,count("command_receipt"));
            assertEquals(1,repository.lockAccount("u1").revision());
        } finally {
            start.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void historyKeepsTenLatestAndPreservesIdentifierStrings() throws Exception {
        for (int i=0;i<12;i++) {
            when(clock.instant()).thenReturn(NOW.plusSeconds(i));
            data(get(PATH).principal(() -> "u1").param("keyword","검색"+i)
                    .header("Search-Request-Id",UUID.randomUUID()).header("Recent-Search-Version",tag()));
        }
        assertEquals(10,count("recent_search"));
        mvc.perform(get(RECENT).principal(() -> "u1")).andExpect(jsonPath("$.data.items", hasSize(10)))
                .andExpect(jsonPath("$.data.items[0].keyword").value("검색11"))
                .andExpect(jsonPath("$.data.items[9].keyword").value("검색2"));
        assertEquals(12,repository.lockAccount("u1").revision());
        assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM catalog.recent_search WHERE normalized_query IN ('검색0','검색1')",Integer.class));
    }

    @Test
    void firstSearchCreatesStateAndDoesNotResetRevisionOnRetry() throws Exception {
        data(get(PATH).header("X-User-Id", "new").param("keyword", "abc"));
        assertEquals(new SearchRepository.Account("new", "new", 0, null), repository.lockAccount("new"));
        jdbc.update("UPDATE catalog.recent_search_state SET revision=7 WHERE user_id='new'");
        data(get(PATH).header("X-User-Id", "new").param("keyword", "abc"));
        assertEquals(7, repository.lockAccount("new").revision());
    }

    @Test
    void simultaneousFirstAutocompleteCreatesExactlyOneStateAndNoHistory() throws Exception {
        int workers = 10;
        var ready = new CountDownLatch(workers);
        var pool = Executors.newFixedThreadPool(workers);
        try {
            java.util.concurrent.Callable<Integer> request = () -> {
                ready.countDown();
                assertTrue(ready.await(10, TimeUnit.SECONDS));
                return mvc.perform(get(PATH + "/autocomplete").header("X-User-Id", "new")
                        .param("keyword", "abc")).andReturn().getResponse().getStatus();
            };
            for (var result : pool.invokeAll(java.util.Collections.nCopies(workers, request), 30, TimeUnit.SECONDS)) {
                assertEquals(200, result.get());
            }
        } finally {
            pool.shutdownNow();
        }
        assertEquals(3, count("recent_search_state"));
        assertEquals(new SearchRepository.Account("new", "new", 0, null), repository.lockAccount("new"));
        assertEquals(0, count("recent_search"));
        assertEquals(0, count("search_query_execution"));
    }

    @Test
    void withdrawalWinsFirstInsertAndRejoinedAccountStartsSeparately() throws Exception {
        assertFalse(repository.hasActiveSearchState("old"));
        jdbc.update("INSERT INTO catalog.recent_search_state VALUES ('old','old',5,now())");
        var blocked = assertThrows(BusinessException.class, () -> repository.ensureSearchState("old"));
        assertEquals(SearchErrorCode.ACCOUNT_BLOCKED, blocked.getErrorCode());
        for (String path : List.of(PATH, PATH + "/autocomplete")) {
            mvc.perform(get(path).header("X-User-Id", "old").param("keyword", "abc"))
                    .andExpect(status().isForbidden()).andExpect(jsonPath("$.error.code").value("ACCOUNT_BLOCKED"));
        }
        verifyNoInteractions(safety);
        assertEquals(5L, jdbc.queryForObject("SELECT revision FROM catalog.recent_search_state "
                + "WHERE user_id='old' AND withdrawn_at IS NOT NULL", Long.class));
        data(search().principal(() -> "new"));
        assertEquals(new SearchRepository.Account("new", "new", 0, null), repository.lockAccount("new"));
    }

    @Test
    void unauthenticatedRequestCannotInitializeState() throws Exception {
        for (String path : List.of(PATH, PATH + "/autocomplete")) {
            mvc.perform(get(path).param("keyword", "abc")).andExpect(status().isUnauthorized());
        }
        assertEquals(2, count("recent_search_state"));
        verifyNoInteractions(safety);
    }

    @Test
    void conflictingLifecycleCannotOverwriteState() throws Exception {
        jdbc.update("UPDATE catalog.recent_search_state SET lifecycle_key='other' WHERE user_id='u1'");
        mvc.perform(search()).andExpect(status().isServiceUnavailable());
        assertEquals("other", jdbc.queryForObject("SELECT lifecycle_key FROM catalog.recent_search_state WHERE user_id='u1'", String.class));
        assertEquals(2, count("recent_search_state"));
        verifyNoInteractions(safety);
    }

    @Test
    void withdrawalBlocksExistingExecution() throws Exception {
        String cursor = data(search().param("size","2")).get("nextCursor").asText();
        jdbc.update("UPDATE catalog.recent_search_state SET withdrawn_at=now() WHERE user_id='u1'");
        mvc.perform(search().param("size","2").param("cursor",cursor)).andExpect(status().isForbidden());
    }

    @Test
    void autocompleteFiltersAllergiesAndNeverRecordsHistory() throws Exception {
        when(safety.current("u1")).thenReturn(new Context(List.of("MILK"),List.of(),"d1","1"));
        JsonNode result = data(get(PATH+"/autocomplete").principal(() -> "u1").param("keyword","a").header("Search-Request-Id",v7()));
        assertEquals(2,result.get("products").size());
        assertEquals(List.of("001","1"),tokens.selection(result.get("selectionToken").asText()).productIds());
        assertEquals(0,count("recent_search"));
        assertEquals(0,count("search_product_selection"));
        assertEquals(0,count("search_product_metric"));
    }

    @Test
    void autocompleteImageUrlMatchesSearchAndIsNullWhenMissing() throws Exception {
        jdbc.update("UPDATE catalog.product SET image_url='https://img.example/001.jpg' WHERE product_id='001'");
        jdbc.update("UPDATE catalog.product SET image_url=' ' WHERE product_id='01'");
        List<String> images = List.of("https://img.example/001.jpg", "null", "null", "null", "null");
        for (String path : List.of(PATH, PATH + "/autocomplete")) {
            JsonNode result = data(get(path).principal(() -> "u1").param("keyword", "abc"));
            JsonNode products = result.get(path.equals(PATH) ? "items" : "products");
            assertEquals(List.of("001", "01", "1", "2", "10"), products.findValuesAsString("productId"), path);
            assertEquals(images, products.findValues("imageUrl").stream().map(url -> url.isNull() ? "null" : url.asString()).toList(), path);
        }
    }

    @Test
    void candidatesRequireInternalKeyAndDoNotUseMemberAllergyFilter() throws Exception {
        mvc.perform(get("/internal/v1/products/candidates").param("keyword","abc")).andExpect(status().isUnauthorized());
        mvc.perform(get("/internal/v1/products/candidates").param("keyword","abc")
                .header("X-Internal-Key","wrong").header("X-User-Id","u1")).andExpect(status().isUnauthorized());
        mvc.perform(candidate().param("keyword","abc")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[*].productId").value(equalTo(List.of("001"))))
                .andExpect(jsonPath("$.data.items[0].sourceRevision").value("1"))
                .andExpect(jsonPath("$.data.items[0].imageVersion").value(nullValue()));
        mvc.perform(candidate().param("keyword","abc").param("excludeSoldOut","false")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[*].productId",contains("001","01")));
        verifyNoInteractions(safety);
    }

    @Test
    void ingredientAliasesUseVerifiedJoinsInsteadOfRawTextOrRepresentativeSemanticId() throws Exception {
        jdbc.update("INSERT INTO catalog.ingredient VALUES ('SOY_ID','콩','콩','d1',true)");
        jdbc.update("INSERT INTO catalog.ingredient_alias VALUES ('alias','SOY_ID','대두','대두')");
        jdbc.update("INSERT INTO catalog.product_ingredient VALUES ('001','SOY_ID','{}'::jsonb)");
        jdbc.update("UPDATE catalog.product SET semantic_id='SOY_ID' WHERE product_id='01'");
        mvc.perform(candidate().param("ingredient","대두")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[*].productId").value(equalTo(List.of("001"))))
                .andExpect(jsonPath("$.data.items[0].ingredients[0].semanticId").value("SOY_ID"));
        jdbc.update("UPDATE catalog.dictionary_release SET status='DRAFT'");
        mvc.perform(candidate().param("ingredient","대두")).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error.code").value("INGREDIENT_DATA_NOT_READY"));
    }

    @Test
    void candidateEmptyAndInvalidFiltersHaveDistinctResults() throws Exception {
        mvc.perform(candidate()).andExpect(status().isBadRequest());
        mvc.perform(candidate().param("keyword","abc").param("sort","PRICE_DESC")).andExpect(status().isBadRequest());
        mvc.perform(candidate().param("ingredient","없는재료")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items",hasSize(0)));
        assertEquals(0,count("search_query_execution"));
    }

    @Test
    void gatewaySearchAndAutocompleteReleaseDatabaseDuringPreferenceCall() throws Exception {
        when(safety.current("u1")).thenAnswer(invocation -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            assertFalse(TransactionSynchronizationManager.hasResource(jdbc.getDataSource()));
            return new Context(List.of(), List.of(), "d1", "1");
        });
        for (String path : List.of(PATH, PATH + "/autocomplete")) {
            mvc.perform(get(path).header("X-User-Id", "u1").param("keyword", "abc"))
                    .andExpect(status().isOk());
        }
        verify(safety, times(2)).current("u1");
        assertEquals(1, count("search_query_execution"));
    }

    @Test
    void withdrawalDuringPreferenceCallBlocksExecution() throws Exception {
        when(safety.current("u1")).thenAnswer(invocation -> {
            jdbc.update("UPDATE catalog.recent_search_state SET withdrawn_at=now() WHERE user_id='u1'");
            return new Context(List.of(), List.of(), "d1", "1");
        });
        mvc.perform(search().header("Search-Request-Id", v7())).andExpect(status().isForbidden());
        assertEquals(0, count("search_query_execution"));
    }

    @Test
    void changedLifecycleDuringPreferenceCallCannotReuseOldSafetyResponse() throws Exception {
        when(safety.current("u1")).thenAnswer(invocation -> {
            jdbc.update("UPDATE catalog.recent_search_state SET lifecycle_key='other' WHERE user_id='u1'");
            return new Context(List.of(), List.of(), "d1", "1");
        });
        mvc.perform(get(PATH + "/autocomplete").header("X-User-Id", "u1").param("keyword", "abc")
                        .header("Search-Request-Id", v7()))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error.code").value("SEARCH_HISTORY_NOT_READY"));
        assertEquals(0, count("search_query_execution"));
    }

    @Test
    void missingApprovalsFailClosedForAllergicMembersOnly() throws Exception {
        doReturn(List.of()).when(properties).safetyApprovals();
        when(safety.current("u1")).thenReturn(new Context(List.of("MILK"), List.of(), "d1", "2"));
        for (String path : List.of(PATH, PATH + "/autocomplete")) {
            mvc.perform(get(path).header("X-User-Id", "u1").param("keyword", "abc")
                            .header("Search-Request-Id", v7()).header("Recent-Search-Version", tag()))
                    .andExpect(status().isServiceUnavailable())
                    .andExpect(jsonPath("$.error.code").value("SAFETY_CONTEXT_NOT_READY"))
                    .andExpect(jsonPath("$.data.selectionToken").doesNotExist());
        }
        assertEquals(0, count("search_query_execution"));
        assertEquals(0, count("recent_search"));
        assertEquals(0, count("command_receipt"));
        assertEquals(5, data(search().principal(() -> "u2")).get("totalCount").asInt());
    }

    @Test
    void reviewedButExcludedIsEmptyWhileStaleApprovalsAreUnavailable() throws Exception {
        when(safety.current("u1")).thenReturn(new Context(List.of("MILK"), List.of(), "d1", "2"));
        assertEquals(0, data(get(PATH).header("X-User-Id", "u1").param("keyword", "우유")).get("totalCount").asInt());
        jdbc.update("UPDATE catalog.product SET source_revision = 2");
        mvc.perform(search()).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error.code").value("SAFETY_CONTEXT_NOT_READY"));
    }

    @Test
    void onlyUnreviewedMatchesAreEmptyWhileAnotherProductIsReviewed() throws Exception {
        when(safety.current("u1")).thenReturn(new Context(List.of("MILK"), List.of(), "d1", "2"));
        for (String keyword : List.of("%_", "일치없음")) {
            assertEquals(0, data(get(PATH).principal(() -> "u1").param("keyword", keyword)).get("totalCount").asInt());
        }
    }

    @Test
    void manyApprovalsDoNotBreakSearchWithoutReviewedMatches() throws Exception {
        // PostgreSQL은 한 쿼리에 값을 65,535개까지만 넣을 수 있다
        var approvals = new java.util.ArrayList<>(java.util.stream.IntStream.range(0, 70_000)
                .mapToObj(i -> new SearchProperties.SafetyApproval("old" + i, "c1", 1, "d1")).toList());
        when(safety.current("u1")).thenReturn(new Context(List.of("MILK"), List.of(), "d1", "2"));
        doReturn(approvals).when(properties).safetyApprovals();
        mvc.perform(get(PATH).principal(() -> "u1").param("keyword", "일치없음")).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error.code").value("SAFETY_CONTEXT_NOT_READY"));
        approvals.add(new SearchProperties.SafetyApproval("001", "c1", 1, "d1"));
        assertEquals(0, data(get(PATH).principal(() -> "u1").param("keyword", "일치없음")).get("totalCount").asInt());
    }

    @Test
    void searchReadsOnlyMatchingProducts() throws Exception {
        jdbc.execute("CREATE EXTENSION IF NOT EXISTS pg_stat_statements WITH SCHEMA public");
        jdbc.execute("SELECT public.pg_stat_statements_reset()");
        assertEquals(1, data(get(PATH).principal(() -> "u1").param("keyword", "흰 우유")).get("totalCount").asInt());
        assertEquals(1L, jdbc.queryForObject("SELECT sum(rows) FROM public.pg_stat_statements "
                + "WHERE query ILIKE 'SELECT%FROM catalog.product %'", Long.class));
    }

    @Test
    void hundredsOfCandidateDetailsUseThreeBatchQueriesAndKeepEachProductSeparate() throws Exception {
        jdbc.execute("CREATE EXTENSION IF NOT EXISTS pg_stat_statements WITH SCHEMA public");
        jdbc.update("""
                INSERT INTO catalog.product(product_id, name, catalog_version, price_krw, is_sold_out, image_url)
                SELECT 'p' || n, 'batch', 'v', n, false, 'main' || n FROM generate_series(1, 101) n
                """);
        jdbc.update("""
                INSERT INTO catalog.product_image VALUES
                ('a','p1','second','GALLERY',2), ('b','p1','first','GALLERY',1),
                ('c','p1','main1','GALLERY',0), ('d','p2','detail','DETAIL',0)
                """);
        jdbc.update("INSERT INTO catalog.ingredient VALUES ('i','콩','콩','d1',true)");
        jdbc.update("INSERT INTO catalog.product_ingredient VALUES ('p2','i','{}'::jsonb)");
        jdbc.update("INSERT INTO catalog.attribute_definition VALUES ('a','d1','food','taste','sweet','sweet',true,'role')");
        jdbc.update("INSERT INTO catalog.product_attribute VALUES ('p1','d1','a',NULL)");
        jdbc.execute("SELECT public.pg_stat_statements_reset()");
        mvc.perform(candidate().param("keyword","batch").param("size","100").param("sort","PRICE_ASC"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items", hasSize(100)))
                .andExpect(jsonPath("$.data.items[0].imageUrls", contains("main1", "first", "second")))
                .andExpect(jsonPath("$.data.items[0].ingredients").isEmpty())
                .andExpect(jsonPath("$.data.items[0].attributes[0].value").value("sweet"))
                .andExpect(jsonPath("$.data.items[1].imageUrls").value(equalTo(List.of("main2"))))
                .andExpect(jsonPath("$.data.items[1].ingredients[0].semanticId").value("i"))
                .andExpect(jsonPath("$.data.items[1].attributes").isEmpty())
                .andExpect(jsonPath("$.data.items[99].productId").value("p100"));
        for (String table : List.of("product_image", "product_ingredient", "product_attribute")) {
            assertEquals(1L, jdbc.queryForObject(
                    "SELECT sum(calls) FROM public.pg_stat_statements WHERE query LIKE ?",
                    Long.class, "SELECT%FROM catalog." + table + "%"), table);
        }
    }

    private MockHttpServletRequestBuilder candidate() {
        return get("/internal/v1/products/candidates").header("X-Internal-Key","test-only");
    }
}
