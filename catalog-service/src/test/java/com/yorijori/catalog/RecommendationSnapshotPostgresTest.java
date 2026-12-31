package com.yorijori.catalog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.yorijori.catalog.config.SearchProperties;
import com.yorijori.catalog.repository.RecommendationReleaseRepository;
import com.yorijori.catalog.repository.RecommendationSourceRepository;
import com.yorijori.catalog.service.CatalogPublishScheduler;
import com.yorijori.catalog.service.IngredientImporter;
import com.yorijori.catalog.service.ProductChangePublisher;
import com.yorijori.catalog.service.RecommendationPublisher;
import com.yorijori.catalog.service.SubcategoryMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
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
import tools.jackson.databind.node.ObjectNode;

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
    @Autowired ProductChangePublisher changes;
    @Autowired IngredientImporter importer;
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
    void scheduledReleaseUsesTheRevisionRaisedInTheSameRun() throws Exception {
        jdbc.execute("TRUNCATE catalog.product_change_state, catalog.outbox_event");
        var scheduler = new CatalogPublishScheduler(changes, publisher, true, true);
        scheduler.publish();
        assertThat(data().get("items").findValuesAsString("productVersion")).containsExactly("4", "1", "1", "1");

        // 취향 서비스는 품절이 바뀌었는데 상품 판이 그대로인 추천판을 거부한다.
        jdbc.update("UPDATE catalog.product SET is_sold_out = true WHERE product_id = '001'");
        scheduler.publish();
        assertThat(data().at("/items/0/saleStatus").asString()).isEqualTo("SOLD_OUT");
        assertThat(data().at("/items/0/productVersion").asString()).isEqualTo("5");
        String version = data().get("catalogVersion").asString();

        // 같은 내용을 다시 적재해 판이 0으로 돌아가도 더 작은 판의 추천판을 내지 않는다.
        jdbc.update("UPDATE catalog.product SET source_revision = 0");
        scheduler.publish();
        assertThat(data().get("catalogVersion").asString()).isEqualTo(version);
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
                 "safetyInfoStatus":"COMPLETE","safetyMetadataVersion":"allergen-1","ingredientInfoStatus":"INCOMPLETE","ingredientIds":[],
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
    void subcategoryComesFromTheFullPathAndUnknownPathIsNull() throws Exception {
        String before = publish().get("catalogVersion").asString();
        jdbc.execute("""
                UPDATE catalog.product SET department='11-밀키트', category_path='["밀키트","떡볶이","기타 떡볶이"]' WHERE product_id='001';
                UPDATE catalog.product SET department='11-밀키트', category_path='["밀키트","떡볶이"]' WHERE product_id='01';
                UPDATE catalog.product SET category_path='"밀키트"' WHERE product_id='1'""");
        JsonNode after = publish();
        assertThat(after.get("catalogVersion").asString()).isNotEqualTo(before);
        assertThat(after.at("/items/0/subcategoryId").asString()).isEqualTo("sub-0039");
        for (int i = 1; i < 4; i++) {
            assertThat(after.at("/items/" + i + "/subcategoryId").isNull()).isTrue();
        }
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

    private static final String EGG = """
            {"semanticId":"egg","canonicalName":"달걀","approvalStatus":"APPROVED"}""";
    private static final String MILK = """
            {"semanticId":"milk","canonicalName":"우유","approvalStatus":"APPROVED"}""";

    private static String reviewed(String id, String label, String... semanticIdAndText) {
        var links = new ArrayList<String>();
        for (int i = 0; i < semanticIdAndText.length; i += 2) {
            links.add("{\"semanticId\":\"%s\",\"evidenceText\":\"%s\"}".formatted(semanticIdAndText[i], semanticIdAndText[i + 1]));
        }
        return "{\"productId\":\"%s\",\"reviewStatus\":\"VERIFIED\",\"labelText\":\"%s\",\"reviewer\":\"r\",\"reviewedAt\":\"2026-12-29T00:00:00Z\",\"ingredients\":[%s]}"
                .formatted(id, label, String.join(",", links));
    }

    /** 001은 재료 둘, 01은 확인된 빈 목록, 2는 재료 하나, 1은 미검수인 파일. */
    private static String reviewFile() {
        return reviewFile(reviewed("001", "달걀(국산), 우유", "egg", "달걀(국산)", "milk", "우유"), reviewed("01", "정제수"),
                reviewed("2", "우유", "milk", "우유"), "{\"productId\":\"1\",\"reviewStatus\":\"UNVERIFIED\"}");
    }

    private static String reviewFile(String... products) {
        return "{\"schemaVersion\":\"ingredient-import-1\",\"dictionaryVersion\":\"attribute-1\",\"catalogVersion\":\"batch-1\",\"ingredients\":["
                + EGG + "," + MILK + "],\"products\":[" + String.join(",", products) + "]}";
    }

    private String load(String file) throws Exception {
        byte[] content = file.getBytes(StandardCharsets.UTF_8);
        return importer.importFile(content, HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content))).version();
    }

    /** 상품 ID별 재료 상태와 재료 ID. */
    private static List<String> ingredients(JsonNode data) {
        return data.get("items").valueStream().map(item -> item.get("productId").asString() + " "
                + item.get("ingredientInfoStatus").asString() + " " + item.get("ingredientIds")).toList();
    }

    /** 발행판에 실린 재료사전 적재 버전. 필드가 없으면 null이고, 값이 null인 필드는 허용하지 않는다. */
    private static String ingredientVersion(JsonNode data) {
        JsonNode version = data.get("manifest").get("ingredientReleaseVersion");
        return version == null ? null : version.stringValue();
    }

    private static List<String> manifestFields(JsonNode data) {
        return List.copyOf(data.get("manifest").propertyNames());
    }

    private static final String[] MANIFEST = {"dictionaryVersion", "dictionaryContentSha256", "popularityVersion", "mappingVersion",
            "itemCount", "manifestHash"};
    private static final List<String> REVIEWED = List.of("001 COMPLETE [\"egg\",\"milk\"]", "01 COMPLETE []",
            "1 INCOMPLETE []", "2 COMPLETE [\"milk\"]");
    private static final List<String> UNKNOWN = List.of("001 INCOMPLETE []", "01 INCOMPLETE []", "1 INCOMPLETE []", "2 INCOMPLETE []");

    @Test
    void ingredientInfoStatusFollowsEachProductReview() throws Exception {
        JsonNode before = publish();
        assertThat(ingredients(before)).as("적재 기록 없음").isEqualTo(UNKNOWN);
        assertThat(manifestFields(before)).containsExactlyInAnyOrder(MANIFEST);
        String original = before.toString();
        String version = load(reviewFile());
        JsonNode after = publish();
        assertThat(ingredients(after)).isEqualTo(REVIEWED);
        assertThat(version).matches("ingredient-[0-9a-f]{64}");
        assertThat(ingredientVersion(after)).isEqualTo(version);
        assertThat(manifestFields(after)).contains(MANIFEST).hasSize(MANIFEST.length + 1);

        // 재료 두 필드 말고는 바뀌지 않는다.
        for (JsonNode data : List.of(before, after)) {
            data.get("items").forEach(item -> ((ObjectNode) item).remove(List.of("ingredientInfoStatus", "ingredientIds")));
        }
        assertThat(after.get("items")).isEqualTo(before.get("items"));

        // 설정이 꺼져 있으면 검수 기록이 있어도 내보내지 않는다.
        var disabled = new RecommendationPublisher(source, releases, new SearchProperties(null, "allergen-1",
                Set.of("MILK", "SOY"), false, null, null), new SubcategoryMapper(JSON), JSON);
        new TransactionTemplate(transactions).executeWithoutResult(status -> disabled.publish());
        assertThat(ingredients(data())).isEqualTo(UNKNOWN);
        assertThat(data().toString()).as("재료를 적재하기 전과 같은 발행판").isEqualTo(original);
        assertThat(data().at("/items/0/safetyInfoStatus").asString()).isEqualTo("COMPLETE");
    }

    @Test
    void productMissingFromTheReviewIsIncomplete() throws Exception {
        load(reviewFile(reviewed("001", "정제수")));
        assertThat(ingredients(publish())).containsExactly("001 COMPLETE []", "01 INCOMPLETE []", "1 INCOMPLETE []", "2 INCOMPLETE []");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "UPDATE catalog.ingredient SET active=false WHERE semantic_id='egg'",
            "UPDATE catalog.product_ingredient SET evidence='{}' WHERE semantic_id='egg'",
            "UPDATE catalog.product_ingredient SET evidence=evidence||'{\"text\":\"새우\"}' WHERE semantic_id='egg'",
            "UPDATE catalog.product_ingredient SET evidence=evidence||'{\"type\":\"PRODUCT_NAME\"}' WHERE semantic_id='egg'",
            "UPDATE catalog.product_ingredient SET evidence=evidence||'{\"reviewer\":\"other\"}' WHERE semantic_id='egg'"})
    void invalidLinkMakesOnlyThatProductIncomplete(String change) throws Exception {
        load(reviewFile());
        publisher.publish();
        jdbc.execute(change);
        JsonNode data = publish();
        assertThat(ingredients(data)).containsExactly("001 INCOMPLETE []", "01 COMPLETE []", "1 INCOMPLETE []",
                "2 COMPLETE [\"milk\"]");
        assertThat(manifestFields(data)).containsExactlyInAnyOrder(MANIFEST);
    }

    @Test
    void movedOrReplacedLinkWithTheSameTotalIsDetected() throws Exception {
        load(reviewFile());
        jdbc.execute("UPDATE catalog.product_ingredient SET product_id='01' WHERE product_id='001' AND semantic_id='milk'");
        assertThat(ingredients(publish())).containsExactly("001 INCOMPLETE []", "01 INCOMPLETE []", "1 INCOMPLETE []",
                "2 COMPLETE [\"milk\"]");
        load(reviewFile());
        assertThat(ingredients(publish())).isEqualTo(REVIEWED);
        // 근거는 그대로 두고 같은 상품에서 재료만 바꾼다.
        jdbc.execute("UPDATE catalog.product_ingredient SET semantic_id='egg' WHERE product_id='2'");
        assertThat(ingredients(publish())).containsExactly("001 COMPLETE [\"egg\",\"milk\"]", "01 COMPLETE []",
                "1 INCOMPLETE []", "2 INCOMPLETE []");
    }

    @Test
    void releaseWithoutIngredientIdsIsIncompleteUntilTheSameFileIsReloaded() throws Exception {
        String version = load(reviewFile());
        jdbc.update("UPDATE catalog.catalog_release_item SET payload=payload-'ingredientIds' WHERE catalog_version=?", version);
        assertThat(ingredients(publish())).isEqualTo(UNKNOWN);
        assertThat(load(reviewFile())).isEqualTo(version);
        assertThat(ingredients(publish())).isEqualTo(REVIEWED);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "DELETE FROM catalog.product_ingredient WHERE product_id='2'",
            "INSERT INTO catalog.product_ingredient VALUES ('1','egg','{}')",
            "UPDATE catalog.catalog_release SET manifest=manifest-'links' WHERE starts_with(catalog_version,'ingredient-')",
            "UPDATE catalog.catalog_release SET manifest=manifest||'{\"dictionaryVersion\":\"old\"}' WHERE starts_with(catalog_version,'ingredient-')",
            "UPDATE catalog.product SET catalog_version='batch-2'",
            "UPDATE catalog.catalog_release SET status='REVOKED' WHERE starts_with(catalog_version,'ingredient-')"})
    void unverifiableReviewMakesEveryProductIncomplete(String change) throws Exception {
        load(reviewFile());
        assertThat(ingredients(publish())).isEqualTo(REVIEWED);
        jdbc.execute(change);
        JsonNode data = publish();
        assertThat(ingredients(data)).isEqualTo(UNKNOWN);
        assertThat(manifestFields(data)).containsExactlyInAnyOrder(MANIFEST);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "UPDATE catalog.ingredient SET canonical_name='새우', normalized_name='새우' WHERE semantic_id='egg'",
            "INSERT INTO catalog.ingredient VALUES ('soy','대두','대두','attribute-1',true)",
            "INSERT INTO catalog.ingredient_alias VALUES ('a1','egg','계란','계란')",
            "UPDATE catalog.catalog_release_item SET payload=payload||'{\"labelText\":\"새우\"}' WHERE product_id='01' AND starts_with(catalog_version,'ingredient-')",
            "UPDATE catalog.catalog_release SET manifest=manifest||'{\"contentSha256\":\"0\"}' WHERE starts_with(catalog_version,'ingredient-')",
            "UPDATE catalog.catalog_release SET manifest=manifest-'appliedContentSha256' WHERE starts_with(catalog_version,'ingredient-')"})
    void changedDictionaryOrRecordHidesOnlyTheReleaseVersion(String change) throws Exception {
        load(reviewFile());
        JsonNode before = publish();
        jdbc.execute(change);
        JsonNode data = publish();
        assertThat(manifestFields(data)).containsExactlyInAnyOrder(MANIFEST);
        assertThat(data.get("items")).isEqualTo(before.get("items"));
        assertThat(data.get("catalogVersion")).isNotEqualTo(before.get("catalogVersion"));
    }

    @Test
    void recordWithoutAppliedHashIsFilledByReloadingTheSameFile() throws Exception {
        String version = load(reviewFile());
        jdbc.update("UPDATE catalog.catalog_release SET manifest=manifest-'appliedContentSha256' WHERE catalog_version=?", version);
        assertThat(ingredientVersion(publish())).isNull();
        assertThat(load(reviewFile())).isEqualTo(version);
        assertThat(ingredientVersion(publish())).isEqualTo(version);
    }

    @Test
    void ingredientIdChangeUnderTheSameDictionaryIsANewRelease() throws Exception {
        String oldVersion = load(reviewFile());
        JsonNode before = publish();
        String newVersion = load(reviewFile().replace("\"egg\"", "\"egg-2\""));
        // 적재만 하고 발행하지 않은 동안에는 이전 판이 그대로 나간다.
        assertThat(data()).isEqualTo(before);
        JsonNode after = publish();
        assertThat(ingredients(after)).contains("001 COMPLETE [\"egg-2\",\"milk\"]");
        assertThat(newVersion).isNotEqualTo(oldVersion);
        assertThat(ingredientVersion(after)).isEqualTo(newVersion);
        for (String field : List.of("dictionaryVersion", "dictionaryContentSha256", "popularityVersion", "mappingVersion", "itemCount")) {
            assertThat(after.get("manifest").get(field)).as(field).isEqualTo(before.get("manifest").get(field));
        }
        assertThat(after.at("/manifest/manifestHash")).isNotEqualTo(before.at("/manifest/manifestHash"));
        // 이미 발행한 판의 내용은 바뀌지 않는다.
        assertThat(releases.find(before.get("catalogVersion").asString()).orElseThrow().manifest())
                .isEqualTo(before.get("manifest"));
    }

    @Test
    void fileThatChangesNoItemStillChangesTheRelease() throws Exception {
        load(reviewFile());
        JsonNode before = publish();
        String version = load(reviewFile().replace("\"canonicalName\":\"달걀\"", "\"canonicalName\":\"달걀\",\"aliases\":[\"계란\"]"));
        publisher.publish();
        String hash = before.at("/manifest/manifestHash").asString();
        JsonNode after = data("knownVersion", before.get("catalogVersion").asString(), "knownManifestHash", hash);
        assertThat(after.get("status").asString()).isEqualTo("AVAILABLE");
        assertThat(after.at("/manifest/manifestHash").asString()).as("상품 목록만의 해시는 같다").isEqualTo(hash);
        assertThat(ingredientVersion(after)).isEqualTo(version);
        assertThat(data("knownVersion", after.get("catalogVersion").asString(), "knownManifestHash", hash).get("status").asString())
                .isEqualTo("UNCHANGED");
    }

    @Test
    void revokedReviewDoesNotFallBackAndReloadingRecovers() throws Exception {
        String good = load(reviewFile());
        String release = publish().get("catalogVersion").asString();
        // 연결 수가 같아도, 이전 기록으로 대신하면 우유가 빠진 001이 확인된 목록으로 나간다.
        String bad = load(reviewFile(reviewed("001", "달걀(국산)", "egg", "달걀(국산)"), reviewed("01", "달걀", "egg", "달걀"),
                reviewed("2", "우유", "milk", "우유")));
        assertThat(ingredients(publish())).contains("001 COMPLETE [\"egg\"]", "01 COMPLETE [\"egg\"]");
        jdbc.update("UPDATE catalog.catalog_release SET status='REVOKED' WHERE catalog_version=?", bad);
        JsonNode revoked = publish();
        assertThat(ingredients(revoked)).isEqualTo(UNKNOWN);
        assertThat(ingredientVersion(revoked)).isNull();

        assertThat(load(reviewFile())).isEqualTo(good);
        JsonNode recovered = publish();
        assertThat(ingredients(recovered)).isEqualTo(REVIEWED);
        assertThat(ingredientVersion(recovered)).isEqualTo(good);
        assertThat(recovered.get("catalogVersion").asString()).isEqualTo(release);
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
