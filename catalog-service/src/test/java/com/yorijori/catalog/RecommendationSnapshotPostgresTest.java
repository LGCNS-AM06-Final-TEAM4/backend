package com.yorijori.catalog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.yorijori.catalog.config.SearchProperties;
import com.yorijori.catalog.repository.RecommendationReleaseRepository;
import com.yorijori.catalog.repository.RecommendationSourceRepository;
import com.yorijori.catalog.service.RecommendationPublisher;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import org.erdtman.jcs.JsonCanonicalizer;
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
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(properties = {"INTERNAL_API_KEY=test-only-key", "spring.cloud.config.enabled=false", "eureka.client.enabled=false",
        "spring.data.redis.password=test-only-not-used", "management.health.redis.enabled=false",
        "catalog.search.ingredient-data-ready=true", "catalog.search.dictionary-version=allergen-1", "catalog.search.allergen-codes=MILK,SOY",
        "catalog.recommendation.publish-schedule-enabled=false"})
@AutoConfigureMockMvc
@Testcontainers(disabledWithoutDocker = true)
@Tag("postgres")
class RecommendationSnapshotPostgresTest {
    private static final String PATH = "/internal/v2/catalog/recommendation-snapshot";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Container
    @ServiceConnection
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:18-alpine")
            .withUrlParam("currentSchema", "catalog");
    @Autowired JdbcTemplate jdbc;
    @Autowired MockMvc mvc;
    @Autowired RecommendationPublisher publisher;
    @Autowired RecommendationSourceRepository source;
    @Autowired RecommendationReleaseRepository releases;
    @Autowired PlatformTransactionManager transactions;

    @BeforeEach
    void seed() {
        jdbc.execute("""
                TRUNCATE catalog.product, catalog.ingredient, catalog.dictionary_release, catalog.category,
                    catalog.catalog_release, catalog.catalog_release_item, catalog.recommendation_publication CASCADE;
                INSERT INTO catalog.category(category_id,name) VALUES ('meat_egg','고기·달걀'),('vegetable','채소');
                INSERT INTO catalog.dictionary_release VALUES ('allergen-1',repeat('a',64),'PUBLISHED'),
                    ('attribute-1',repeat('b',64),'PUBLISHED');
                INSERT INTO catalog.attribute_definition VALUES
                    ('10','attribute-1','s','product_type','달걀','달걀',false,'product_type'),
                    ('11','attribute-1','s','taste','고소','고소',true,'taste'),
                    ('12','attribute-1','s','storage','냉장','냉장',false,'storage');
                INSERT INTO catalog.product(product_id,name,catalog_version,department,category_id,price_krw,is_sold_out,
                    recommendable,popularity_score,source_revision,deleted_at) VALUES
                    ('001','A','batch-1','34-한우','meat_egg',8900,false,true,82.5,3,null),
                    ('01','B','batch-1','31-채소','vegetable',1000,true,null,100,0,null),
                    ('1','C','batch-1',null,'vegetable',null,null,null,null,0,null),
                    ('2','D','batch-1','31-채소','vegetable',10,false,false,0,0,null),
                    ('x','삭제','batch-1','31-채소','vegetable',10,false,true,0,0,now());
                INSERT INTO catalog.product_allergen VALUES ('SOY','CONTAINS','001','VERIFIED',null),
                    ('MILK','MAY_CONTAIN','001','VERIFIED',null),('MILK','CONTAINS','001','VERIFIED',null),
                    ('MILK','CONTAINS','01','UNVERIFIED',null);
                INSERT INTO catalog.product_attribute VALUES ('001','attribute-1','11',null),('001','attribute-1','12',null),
                    ('01','attribute-1','11',null);
                INSERT INTO catalog.catalog_release VALUES ('batch-1','{}','VALIDATED',null);
                INSERT INTO catalog.catalog_release_item VALUES
                    ('batch-1','001','{"preferenceMatchCandidateIds":[10,11,12]}'),
                    ('batch-1','1','{"preferenceMatchCandidateIds":[]}'),
                    ('batch-1','2','{}');
                """);
    }

    private ResultActions call(String... params) throws Exception {
        var request = get(PATH).header("X-Internal-Key", "test-only-key");
        for (int i = 0; i < params.length; i += 2) { request.param(params[i], params[i + 1]); }
        return mvc.perform(request);
    }

    private JsonNode data(String... params) throws Exception {
        return JSON.readTree(call(params).andExpect(status().isOk()).andReturn().getResponse()
                .getContentAsString(StandardCharsets.UTF_8)).get("data");
    }

    private static void error(ResultActions result, int status, String code) throws Exception {
        result.andExpect(status().is(status)).andExpect(jsonPath("$.error.code").value(code));
    }

    private JsonNode publish() throws Exception {
        publisher.publish();
        return data();
    }

    @Test
    void publishedItemsFollowTheDraftContract() throws Exception {
        JsonNode data = publish();
        assertThat(data.get("status").asString()).isEqualTo("AVAILABLE");
        assertThat(data.get("nextCursor").isNull()).isTrue();
        JsonNode manifest = data.get("manifest");
        assertThat(manifest.get("dictionaryVersion").asString()).isEqualTo("attribute-1");
        assertThat(manifest.get("dictionaryContentSha256").asString()).isEqualTo("b".repeat(64));
        assertThat(manifest.get("popularityVersion").asString()).isEqualTo("batch-1");
        assertThat(manifest.get("mappingVersion").asString()).isEqualTo("home-category-v1.0");
        assertThat(manifest.get("itemCount").asInt()).isEqualTo(4);
        assertThat(data.get("items").findValuesAsString("productId")).containsExactly("001", "01", "1", "2");
        assertThat(data.at("/items/0")).isEqualTo(JSON.readTree("""
                {"productId":"001","productVersion":"3","recommendable":true,"saleStatus":"ON_SALE",
                 "departmentId":"34-한우","categoryId":"meat_egg","categoryName":"고기·달걀","homeCategoryId":"meat_egg",
                 "subcategoryId":null,"productTypeId":"10","attributeIds":["11"],
                 "price":{"amount":8900,"currency":"KRW"},"popularityScore":82.5,
                 "safetyInfoStatus":"COMPLETE","safetyMetadataVersion":"allergen-1","ingredientInfoStatus":"COMPLETE","ingredientIds":[],
                 "allergenIds":["MILK","SOY"],
                 "allergens":[{"allergenCode":"MILK","relationType":"CONTAINS","verificationStatus":"VERIFIED"},
                              {"allergenCode":"MILK","relationType":"MAY_CONTAIN","verificationStatus":"VERIFIED"},
                              {"allergenCode":"SOY","relationType":"CONTAINS","verificationStatus":"VERIFIED"}]}
                """));
        // 배치 기록이 없으면 상품 속성에서 취향용 속성만 고른다.
        assertThat(data.at("/items/1/attributeIds")).isEqualTo(JSON.readTree("[\"11\"]"));
        assertThat(data.get("items").findValuesAsString("saleStatus"))
                .containsExactly("ON_SALE", "SOLD_OUT", "UNKNOWN", "ON_SALE");
        // 품절(01), 판매 상태와 가격 미확인(1), 원천이 추천 불가로 정한 상품(2)은 추천하지 않는다.
        assertThat(data.get("items").findValues("recommendable").stream().map(JsonNode::asBoolean))
                .containsExactly(true, false, false, false);
        // 검수되지 않았거나 알레르기 정보가 없으면 확인된 것으로 보지 않는다.
        assertThat(data.get("items").findValuesAsString("safetyInfoStatus"))
                .containsExactly("COMPLETE", "INCOMPLETE", "INCOMPLETE", "INCOMPLETE");
        assertThat(data.at("/items/2/price/amount").isNull()).isTrue();
    }

    @Test
    void consumerCanVerifyHashOverAllPagesOfOneRelease() throws Exception {
        publisher.publish();
        var items = JSON.createArrayNode();
        JsonNode page = data("size", "3");
        String version = page.get("catalogVersion").asString();
        JsonNode manifest = page.get("manifest");
        page.get("items").forEach(items::add);
        // 받는 도중 새 발행판이 나와도 처음 받던 발행판을 끝까지 준다.
        jdbc.execute("UPDATE catalog.product SET price_krw=9000 WHERE product_id='2'");
        publisher.publish();
        while (!page.get("nextCursor").isNull()) {
            page = data("cursor", page.get("nextCursor").asString());
            assertThat(page.get("catalogVersion").asString()).isEqualTo(version);
            assertThat(page.get("manifest")).isEqualTo(manifest);
            page.get("items").forEach(items::add);
        }
        assertThat(items).hasSize(manifest.get("itemCount").asInt());
        byte[] canonical = new JsonCanonicalizer(items.toString()).getEncodedUTF8();
        assertThat(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonical)))
                .isEqualTo(manifest.get("manifestHash").asString());
        assertThat(data().get("catalogVersion").asString()).isNotEqualTo(version);
    }

    @Test
    void sameContentIsNotRepublishedAndKnownPairIsUnchanged() throws Exception {
        JsonNode first = publish();
        JsonNode again = publish();
        assertThat(again).isEqualTo(first);
        String version = first.get("catalogVersion").asString();
        String hash = first.at("/manifest/manifestHash").asString();
        assertThat(data("knownVersion", version, "knownManifestHash", hash)).isEqualTo(JSON.createObjectNode()
                .put("status", "UNCHANGED").put("catalogVersion", version).put("manifestHash", hash));
        assertThat(data("knownVersion", "old", "knownManifestHash", hash).get("status").asString()).isEqualTo("AVAILABLE");
        assertThat(data("knownVersion", version, "knownManifestHash", "0".repeat(64)).get("status").asString())
                .isEqualTo("AVAILABLE");
    }

    @Test
    void returningToEarlierContentReusesItsRelease() throws Exception {
        String first = publish().get("catalogVersion").asString();
        jdbc.execute("UPDATE catalog.product SET price_krw=9000 WHERE product_id='2'");
        assertThat(publish().get("catalogVersion").asString()).isNotEqualTo(first);
        jdbc.execute("UPDATE catalog.product SET price_krw=10 WHERE product_id='2'");
        assertThat(publish().get("catalogVersion").asString()).isEqualTo(first);
    }

    @Test
    void revokedReleaseIsNeitherServedNorRepublished() throws Exception {
        error(call(), 503, "SNAPSHOT_NOT_READY");
        publisher.publish();
        JsonNode page = data("size", "1");
        jdbc.update("UPDATE catalog.catalog_release SET status='REVOKED' WHERE catalog_version=?",
                page.get("catalogVersion").asString());
        error(call("cursor", page.get("nextCursor").asString()), 409, "SNAPSHOT_REVOKED");
        error(call(), 503, "SNAPSHOT_NOT_READY");
        publisher.publish();
        error(call(), 503, "SNAPSHOT_NOT_READY");
        // 관계없는 상품이 바뀌어도 사람이 풀기 전에는 발행하지 않는다.
        jdbc.execute("UPDATE catalog.product SET price_krw=9000 WHERE product_id='2'");
        publisher.publish();
        error(call(), 503, "SNAPSHOT_NOT_READY");
        jdbc.execute("DELETE FROM catalog.recommendation_publication");
        assertThat(publish().get("status").asString()).isEqualTo("AVAILABLE");
        // 철회했던 내용으로 되돌아가면 현재 판을 유지한다.
        jdbc.execute("UPDATE catalog.product SET price_krw=10 WHERE product_id='2'");
        assertThat(publish().at("/items/3/price/amount").asInt()).isEqualTo(9000);
    }

    @Test
    void revokedKnownReleaseIsDistinguishedFromNoRelease() throws Exception {
        String hash = "0".repeat(64);
        error(call("knownVersion", "rec-unknown", "knownManifestHash", hash), 503, "SNAPSHOT_NOT_READY");

        JsonNode first = publish();
        String old = first.get("catalogVersion").asString();
        jdbc.execute("UPDATE catalog.product SET price_krw=9000 WHERE product_id='2'");
        JsonNode second = publish();
        String[] known = {"knownVersion", second.get("catalogVersion").asString(),
                "knownManifestHash", second.at("/manifest/manifestHash").asString()};
        jdbc.update("UPDATE catalog.catalog_release SET status='REVOKED' WHERE catalog_version=?", known[1]);
        error(call(known), 409, "SNAPSHOT_REVOKED");
        // 철회되지 않은 이전 판, 모르는 버전, 적재 배치 기록은 철회로 알리지 않는다.
        jdbc.execute("UPDATE catalog.catalog_release SET status='REVOKED' WHERE catalog_version='batch-1'");
        for (String version : List.of(old, "rec-unknown", "batch-1", "rec-\0")) {
            error(call("knownVersion", version, "knownManifestHash", hash), 503, "SNAPSHOT_NOT_READY");
        }

        // 발행을 다시 시작하려고 현재 판을 비운 동안에도 철회로 알리고, 새 판이 나오면 바로 새 판을 준다.
        jdbc.execute("DELETE FROM catalog.recommendation_publication");
        error(call(known), 409, "SNAPSHOT_REVOKED");
        jdbc.execute("UPDATE catalog.product SET price_krw=8000 WHERE product_id='2'");
        publisher.publish();
        JsonNode replaced = data(known);
        assertThat(replaced.get("status").asString()).isEqualTo("AVAILABLE");
        assertThat(replaced.get("catalogVersion").asString()).isNotIn(old, known[1]);
    }

    @Test
    void cursorExpiresAndReleaseIsDeletedAfterItsRetention() throws Exception {
        publisher.publish();
        JsonNode page = data("size", "1");
        String version = page.get("catalogVersion").asString();
        String cursor = page.get("nextCursor").asString();
        String decoded = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
        String expired = "1" + decoded.substring(decoded.indexOf('\n'));
        error(call("cursor", Base64.getUrlEncoder().encodeToString(expired.getBytes(StandardCharsets.UTF_8))),
                409, "SNAPSHOT_CURSOR_EXPIRED");

        jdbc.execute("UPDATE catalog.product SET price_krw=9000 WHERE product_id='2'");
        publisher.publish();
        // 새 발행판이 나온 지 24시간이 지나기 전에는 이전 발행판을 지우지 않는다.
        jdbc.execute("UPDATE catalog.catalog_release SET published_at=published_at - interval '23 hours'");
        publisher.publish();
        assertThat(data("cursor", cursor).get("catalogVersion").asString()).isEqualTo(version);
        jdbc.execute("UPDATE catalog.catalog_release SET published_at=published_at - interval '2 hours'");
        publisher.publish();
        error(call("cursor", cursor), 409, "SNAPSHOT_CURSOR_EXPIRED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM catalog.catalog_release_item WHERE catalog_version=?",
                Integer.class, version)).isZero();
        // 상품 적재 배치의 기록은 지우지 않는다.
        assertThat(jdbc.queryForObject("SELECT count(*) FROM catalog.catalog_release WHERE catalog_version='batch-1'",
                Integer.class)).isOne();
        assertThat(data().get("status").asString()).isEqualTo("AVAILABLE");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "UPDATE catalog.product SET category_id=null WHERE product_id='2'",
            "UPDATE catalog.product SET catalog_version='batch-2' WHERE product_id='2'",
            "UPDATE catalog.dictionary_release SET status='DRAFT' WHERE dictionary_version='allergen-1'",
            "UPDATE catalog.dictionary_release SET status='DRAFT' WHERE dictionary_version='attribute-1'",
            """
            INSERT INTO catalog.dictionary_release VALUES ('draft',repeat('c',64),'DRAFT');
            INSERT INTO catalog.attribute_definition VALUES ('11','draft','s','taste','고소','고소',true,'taste');
            UPDATE catalog.product_attribute SET dictionary_version='draft' WHERE product_id='01'""",
            "UPDATE catalog.product SET deleted_at=now()",
            """
            INSERT INTO catalog.dictionary_release VALUES ('other',repeat('c',64),'PUBLISHED');
            INSERT INTO catalog.ingredient VALUES ('milk','우유','우유','other',true);
            INSERT INTO catalog.product_ingredient VALUES ('001','milk','{}')"""})
    void unverifiableDataKeepsTheCurrentRelease(String change) throws Exception {
        JsonNode before = publish();
        jdbc.execute(change);
        assertThatThrownBy(publisher::publish).isInstanceOf(IllegalStateException.class);
        assertThat(data()).isEqualTo(before);
    }

    @Test
    void ingredientLinksOfTheSameDictionaryAreIncluded() throws Exception {
        jdbc.execute("""
                INSERT INTO catalog.ingredient VALUES ('egg','달걀','달걀','attribute-1',true),
                    ('old','옛재료','옛재료','attribute-1',false);
                INSERT INTO catalog.product_ingredient VALUES ('001','egg','{}'),('001','old','{}')
                """);
        assertThat(publish().at("/items/0/ingredientIds")).isEqualTo(JSON.readTree("[\"egg\"]"));

        // 재료 연결을 검수하기 전이면 연결이 있어도 내보내지 않고, 확인되지 않았다고 알린다.
        var unreviewed = new RecommendationPublisher(source, releases, new SearchProperties(null, "allergen-1",
                Set.of("MILK", "SOY"), false, null, null), JSON);
        new TransactionTemplate(transactions).executeWithoutResult(status -> unreviewed.publish());
        JsonNode item = data().at("/items/0");
        assertThat(item.get("ingredientIds")).isEmpty();
        assertThat(item.get("ingredientInfoStatus").asString()).isEqualTo("INCOMPLETE");
        assertThat(item.get("safetyInfoStatus").asString()).isEqualTo("COMPLETE");
    }

    @Test
    void invalidParametersAre400AndKeyIsRequired() throws Exception {
        publisher.publish();
        String cursor = data("size", "1").get("nextCursor").asString();
        for (var params : List.of(new String[]{"size", "0"}, new String[]{"size", "501"}, new String[]{"size", "x"},
                new String[]{"knownVersion", "v"}, new String[]{"knownManifestHash", "0".repeat(64)},
                new String[]{"cursor", "!!"}, new String[]{"cursor", ""}, new String[]{"cursor", "YWJj"},
                new String[]{"cursor", cursor, "size", "1"},
                new String[]{"cursor", cursor, "knownVersion", "v", "knownManifestHash", "h"})) {
            error(call(params), 400, "VALIDATION_ERROR");
        }
        error(mvc.perform(get(PATH)), 401, "UNAUTHORIZED");
        error(mvc.perform(get(PATH).header("X-Internal-Key", "wrong")), 401, "UNAUTHORIZED");
    }
}
