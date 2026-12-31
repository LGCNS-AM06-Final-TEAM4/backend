package com.yorijori.catalog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.yorijori.catalog.service.ProductChangePublisher;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 상품 변경 이벤트(EVT-006). 발행할 내용은 outbox_event로, 실제 전송은 Valkey 스트림으로 확인한다. */
@SpringBootTest(properties = {"INTERNAL_API_KEY=test-only-key", "spring.cloud.config.enabled=false", "eureka.client.enabled=false",
        "spring.data.redis.password=", "catalog.recommendation.publish-schedule-enabled=false",
        "catalog.search.popular-schedule-enabled=false", "catalog.product-changed.publish-schedule-enabled=false",
        "events.enabled=true", "events.outbox.poll-delay=100ms"})
@Testcontainers(disabledWithoutDocker = true)
@ExtendWith(OutputCaptureExtension.class)
@Tag("postgres")
class ProductChangedEventPostgresTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Container
    @ServiceConnection
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:18-alpine")
            .withUrlParam("currentSchema", "catalog");
    @Container
    static final GenericContainer<?> valkey = new GenericContainer<>("valkey/valkey:8.1-alpine").withExposedPorts(6379);

    @Autowired JdbcTemplate jdbc;
    @Autowired StringRedisTemplate redis;
    @Autowired ProductChangePublisher publisher;
    @Autowired PlatformTransactionManager transactions;

    @DynamicPropertySource
    static void redisAddress(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.host", valkey::getHost);
        registry.add("spring.data.redis.port", () -> valkey.getMappedPort(6379));
    }

    @BeforeEach
    void seed() {
        jdbc.execute("""
                TRUNCATE catalog.product, catalog.ingredient, catalog.dictionary_release, catalog.category,
                    catalog.catalog_release, catalog.outbox_event, catalog.product_change_state CASCADE;
                INSERT INTO catalog.category(category_id,name) VALUES ('meat_egg','고기·달걀');
                INSERT INTO catalog.dictionary_release VALUES ('attribute-1',repeat('b',64),'PUBLISHED');
                INSERT INTO catalog.attribute_definition VALUES
                    ('11','attribute-1','s','taste','고소','고소',true,'taste'),
                    ('12','attribute-1','s','storage','냉장','냉장',false,'storage');
                INSERT INTO catalog.ingredient VALUES ('egg','달걀','달걀','attribute-1',true);
                INSERT INTO catalog.catalog_release VALUES ('catalog-b1','{"batchId":"b1"}','VALIDATED',null);
                INSERT INTO catalog.product(product_id,name,brand,department,category_id,category_path,image_url,product_url,
                    unit,price_krw,list_price_krw,is_sold_out,recommendable,semantic_id,source_review_count,
                    source_average_rating,catalog_version) VALUES
                    ('A','달걀 10구','농장','34-달걀','meat_egg','["정육","달걀"]','https://img/a.jpg','https://shop/a',
                        '1팩',8900,10000,false,true,'egg',12,4.50,'catalog-b1'),
                    ('B','두부',null,null,null,null,null,null,null,1500,null,null,null,null,null,null,'catalog-b1');
                INSERT INTO catalog.product_allergen VALUES ('EGG','CONTAINS','A','VERIFIED',null);
                INSERT INTO catalog.product_attribute VALUES ('A','attribute-1','12',null),('A','attribute-1','11',null);
                """);
    }

    @Test
    void firstRunPublishesEveryLoadedProductAsCreatedWithSpecFields() {
        publisher.publish();

        var event = onlyEvent();
        assertThat(event.path("loadBatchId").asString()).isEqualTo("b1");
        assertThat(event.path("catalogVersion").asString()).isEqualTo("catalog-b1");
        assertThat(event.path("changedAt").asString()).endsWith("Z");
        assertThat(OffsetDateTime.parse(event.path("changedAt").asString())).isAfter(OffsetDateTime.now().minusMinutes(5));
        // price는 정가, discountPrice는 판매가다. 정가가 없으면 채우지 않는다.
        assertThat(event.path("products")).isEqualTo(JSON.readTree("""
                [{"productId":"A","changeType":"CREATED","sourceRevision":1,"name":"달걀 10구","brand":"농장",
                  "department":"34-달걀","categoryId":"meat_egg","categoryLeaf":"달걀","imageUrl":"https://img/a.jpg",
                  "productUrl":"https://shop/a","unit":"1팩","price":10000,"discountPrice":8900,"soldOut":false,
                  "recommendable":true,"modeScope":"UNMAPPED","semanticId":"egg",
                  "allergenLabels":[{"allergenCode":"EGG","relationType":"CONTAINS","verificationStatus":"VERIFIED"}],
                  "reviewCount":12,"averageRating":4.50,"attributeIds":["11","12"]},
                 {"productId":"B","changeType":"CREATED","sourceRevision":1,"name":"두부","brand":null,
                  "department":null,"categoryId":null,"categoryLeaf":null,"imageUrl":null,
                  "productUrl":null,"unit":null,"price":null,"discountPrice":1500,"soldOut":null,
                  "recommendable":null,"modeScope":"UNMAPPED","semanticId":null,"allergenLabels":[],
                  "reviewCount":null,"averageRating":null,"attributeIds":[]}]
                """));
    }

    @Test
    void unchangedProductsAreNotPublishedAgain() {
        publisher.publish();
        jdbc.update("UPDATE catalog.product SET updated_at = now() + interval '1 hour'");
        publisher.publish();

        assertThat(events()).hasSize(1);
    }

    @Test
    void onlyTheChangedProductIsPublishedWithAHigherRevision() {
        publisher.publish();
        clearOutbox();
        jdbc.update("UPDATE catalog.product SET price_krw = 7900, is_sold_out = true WHERE product_id = 'A'");
        publisher.publish();

        var products = onlyEvent().path("products");
        assertThat(products).hasSize(1);
        assertThat(summary(products.get(0))).isEqualTo("A UPDATED 2");
        assertThat(products.get(0).path("discountPrice").asLong()).isEqualTo(7900);
        assertThat(products.get(0).path("soldOut").asBoolean()).isTrue();
    }

    @Test
    void allergenChangeAloneIsPublished() {
        publisher.publish();
        clearOutbox();
        jdbc.update("INSERT INTO catalog.product_allergen VALUES ('SOY','CONTAINS','B','VERIFIED',null)");
        publisher.publish();

        assertThat(summaries()).containsExactly("B UPDATED 2");
    }

    @Test
    void deletedAndMissingProductsArePublishedAsDeletedOnce() {
        publisher.publish();
        clearOutbox();
        jdbc.update("UPDATE catalog.product SET deleted_at = now() WHERE product_id = 'A'");
        jdbc.update("DELETE FROM catalog.product WHERE product_id = 'B'"); // 적재를 되돌리면 행이 사라진다
        publisher.publish();
        publisher.publish();

        assertThat(summaries()).containsExactly("A DELETED 2", "B DELETED 2");
        assertThat(onlyEvent().path("catalogVersion").asString()).isEqualTo("catalog-b1");
    }

    @Test
    void restoredProductIsPublishedAsCreatedWithAHigherRevision() {
        publisher.publish();
        jdbc.update("UPDATE catalog.product SET deleted_at = now() WHERE product_id = 'A'");
        publisher.publish();
        clearOutbox();
        jdbc.update("UPDATE catalog.product SET deleted_at = NULL WHERE product_id = 'A'");
        publisher.publish();

        assertThat(summaries()).containsExactly("A CREATED 3");
    }

    @Test
    void revisionIsAlwaysAboveTheOneReceiversMayHaveCopiedThroughTheApi() {
        // 주문 서비스는 API-CAT-I01로 받은 상품의 판과 같거나 낮은 이벤트를 무시한다.
        jdbc.update("UPDATE catalog.product SET source_revision = 7 WHERE product_id = 'A'");
        publisher.publish();
        assertThat(summaries()).containsExactly("A CREATED 8", "B CREATED 1");

        clearOutbox();
        jdbc.update("UPDATE catalog.product SET name = '새 이름', source_revision = 3 WHERE product_id = 'A'");
        publisher.publish();
        assertThat(summaries()).containsExactly("A UPDATED 9");
    }

    @Test
    void productRevisionIsTheSameAsTheAnnouncedOne() {
        publisher.publish();
        assertThat(productRevisions()).containsExactly("A 1", "B 1");

        jdbc.update("UPDATE catalog.product SET is_sold_out = true WHERE product_id = 'A'");
        jdbc.update("UPDATE catalog.product SET deleted_at = now() WHERE product_id = 'B'");
        clearOutbox();
        publisher.publish();

        assertThat(summaries()).containsExactly("A UPDATED 2", "B DELETED 2");
        assertThat(productRevisions()).containsExactly("A 2", "B 2");
    }

    @Test
    void onlyProductsWhoseRevisionChangedAppearInTheIncrementalCopy() {
        // 변경분 조회(API-CAT-I03 updatedSince)는 updated_at으로 고른다.
        publisher.publish();
        jdbc.update("UPDATE catalog.product SET updated_at = '2026-01-01T00:00:00Z'");
        jdbc.update("UPDATE catalog.product SET price_krw = 7900 WHERE product_id = 'A'");
        publisher.publish();

        assertThat(jdbc.queryForList("SELECT product_id FROM catalog.product WHERE updated_at > '2026-01-01T00:00:00Z'",
                String.class)).containsExactly("A");
    }

    @Test
    void lowerRevisionIsRestoredWithoutAnEventWhenTheContentIsTheSame() {
        // 번호를 통일하기 전에 알린 상품이거나, 같은 내용을 다시 적재해 0으로 돌아간 상품이다.
        publisher.publish();
        clearOutbox();
        jdbc.update("UPDATE catalog.product SET source_revision = 0 WHERE product_id = 'A'");
        publisher.publish();

        assertThat(events()).isEmpty();
        assertThat(productRevisions()).containsExactly("A 1", "B 1");
    }

    @Test
    void revisionRaisedByHandIsNotLoweredByAReload() {
        publisher.publish();
        clearOutbox();
        jdbc.update("UPDATE catalog.product SET source_revision = 7 WHERE product_id = 'A'");
        publisher.publish();
        jdbc.update("UPDATE catalog.product SET source_revision = 0 WHERE product_id = 'A'");
        publisher.publish();

        assertThat(events()).isEmpty();
        assertThat(productRevisions()).containsExactly("A 7", "B 1");
    }

    @Test
    void lowerRevisionOfADeletedProductIsRestoredToo() {
        jdbc.update("UPDATE catalog.product SET deleted_at = now() WHERE product_id = 'A'");
        publisher.publish();
        clearOutbox();
        jdbc.update("UPDATE catalog.product SET source_revision = 0 WHERE product_id = 'A'");
        publisher.publish();

        assertThat(events()).isEmpty();
        assertThat(productRevisions()).containsExactly("A 1", "B 1");
    }

    @Test
    void reloadedProductContinuesFromTheLastAnnouncedRevision() {
        publisher.publish();
        jdbc.update("DELETE FROM catalog.product WHERE product_id = 'B'");
        publisher.publish();
        clearOutbox();
        jdbc.update("INSERT INTO catalog.product(product_id,name,price_krw,catalog_version) VALUES ('B','두부',1500,'catalog-b1')");
        publisher.publish();

        assertThat(summaries()).containsExactly("B CREATED 3");
        assertThat(productRevisions()).containsExactly("A 1", "B 3");
    }

    @Test
    void valuesReceiversRejectAreNotSent(CapturedOutput output) {
        // 한 상품의 잘못된 값 때문에 같이 묶인 상품까지 받는 쪽에서 격리되면 안 된다.
        jdbc.update("""
                UPDATE catalog.product SET price_krw = -1, list_price_krw = 10.5, source_review_count = -1,
                    source_average_rating = -1, category_path = jsonb_build_array(repeat('가', 101)) WHERE product_id = 'A'
                """);
        jdbc.update("UPDATE catalog.product SET name = U&' \\00A0' WHERE product_id = 'B'");
        publisher.publish();

        assertThat(summaries()).containsExactly("A CREATED 1");
        var product = onlyEvent().path("products").get(0);
        for (String field : List.of("price", "discountPrice", "reviewCount", "averageRating", "categoryLeaf")) {
            assertThat(product.path(field).isNull()).as(field).isTrue();
        }
        assertThat(output).contains("이름이 없는 상품");
    }

    @Test
    void productsAreSplitIntoEventsOfOneHundredPerCatalogVersion() {
        jdbc.update("""
                INSERT INTO catalog.product(product_id,name,catalog_version)
                SELECT 'P' || lpad(n::text, 4, '0'), '상품 ' || n, 'catalog-b2' FROM generate_series(1, 650) n
                """);
        publisher.publish();

        var events = events();
        assertThat(events).extracting(e -> e.path("catalogVersion").asString() + " " + e.path("products").size())
                .containsExactly("catalog-b1 2", "catalog-b2 100", "catalog-b2 100", "catalog-b2 100", "catalog-b2 100",
                        "catalog-b2 100", "catalog-b2 100", "catalog-b2 50");
        var ids = new HashSet<String>();
        events.forEach(e -> e.path("products").forEach(p -> ids.add(p.path("productId").asString())));
        assertThat(ids).hasSize(652);
        assertThat(events.get(1).path("loadBatchId").isNull()).isTrue();
        assertThat(jdbc.queryForList("SELECT aggregate_revision FROM catalog.outbox_event ORDER BY aggregate_revision", Long.class))
                .doesNotHaveDuplicates();
    }

    @Test
    void nothingIsRecordedWhenThePublishingTransactionRollsBack() {
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            publisher.publish();
            status.setRollbackOnly();
        });
        assertThat(events()).isEmpty();
        assertThat(productRevisions()).containsExactly("A 0", "B 0");

        publisher.publish();
        assertThat(summaries()).containsExactly("A CREATED 1", "B CREATED 1");
    }

    @Test
    void anotherServerPublishingAtTheSameTimeIsSkipped() throws Exception {
        try (var other = jdbc.getDataSource().getConnection()) {
            other.setAutoCommit(false);
            other.createStatement().execute("SELECT pg_advisory_xact_lock(hashtext('catalog.product-change-publish'))");
            assertThat(publisher.publish()).isFalse();
            other.rollback();
        }
        assertThat(events()).isEmpty();
    }

    @Test
    void eventReachesTheCatalogStreamWithTheCommonEnvelope() {
        publisher.publish();
        String eventId = jdbc.queryForObject("SELECT event_id FROM catalog.outbox_event", String.class);

        var sent = new ArrayList<Map<Object, Object>>();
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            sent.clear();
            redis.opsForStream().range("catalog-events", Range.unbounded()).forEach(r -> sent.add(r.getValue()));
            assertThat(sent).anySatisfy(fields -> assertThat(fields.get("eventId")).isEqualTo(eventId));
        });
        var fields = sent.stream().filter(f -> eventId.equals(f.get("eventId"))).findFirst().orElseThrow();
        assertThat(fields).containsEntry("eventType", "ProductChanged").containsEntry("aggregateType", "Catalog")
                .containsEntry("aggregateId", "catalog-b1").containsEntry("schemaVersion", "1");
        assertThat(JSON.readTree((String) fields.get("payload")).path("products")).hasSize(2);
    }

    private List<String> productRevisions() {
        return jdbc.queryForList("SELECT product_id || ' ' || source_revision FROM catalog.product ORDER BY 1", String.class);
    }

    private void clearOutbox() {
        jdbc.update("DELETE FROM catalog.outbox_event");
    }

    private List<JsonNode> events() {
        return jdbc.queryForList("SELECT payload::text FROM catalog.outbox_event WHERE event_type = 'ProductChanged' "
                + "ORDER BY aggregate_revision", String.class).stream().map(JSON::readTree).toList();
    }

    private JsonNode onlyEvent() {
        assertThat(events()).hasSize(1);
        return events().get(0);
    }

    private List<String> summaries() {
        var result = new ArrayList<String>();
        events().forEach(e -> e.path("products").forEach(p -> result.add(summary(p))));
        return result;
    }

    private static String summary(JsonNode product) {
        return product.path("productId").asString() + " " + product.path("changeType").asString() + " "
                + product.path("sourceRevision").asLong();
    }
}
