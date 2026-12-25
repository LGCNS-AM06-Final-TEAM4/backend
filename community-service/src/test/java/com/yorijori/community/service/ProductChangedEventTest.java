package com.yorijori.community.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;

import com.yorijori.community.repository.ProductSnapshotRepository;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.SmartLifecycle;
import org.springframework.dao.TransientDataAccessResourceException;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * EVT-006을 실제 Valkey 스트림에 넣어 PostgreSQL의 product_snapshot까지 반영되는지 확인한다.
 * catalog-service의 발행(WBS 3.2.1)이 아직 없어 테스트가 직접 발행한다.
 */
@SpringBootTest(properties = {"events.enabled=true", "events.retry-delay=100ms", "events.unknown-hold=1s"})
@ActiveProfiles("pgtest")
@Testcontainers(disabledWithoutDocker = true)
@Tag("postgres")
class ProductChangedEventTest {

    private static final String STREAM = "catalog-events";
    private static final String GROUP = "community-service";
    private static final String DEAD_STREAM = STREAM + ":" + GROUP + ":dead";

    @Container
    @ServiceConnection
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:18-alpine")
            .withUrlParam("currentSchema", "community");

    @Container
    @ServiceConnection(name = "redis")
    static GenericContainer<?> valkey = new GenericContainer<>("valkey/valkey:8.1").withExposedPorts(6379);

    @Autowired
    private StringRedisTemplate redis;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    @Qualifier("eventWorkers")
    private SmartLifecycle subscriber;

    @MockitoSpyBean
    private ProductSnapshotRepository productSnapshots;

    @BeforeEach
    void cleanUp() {
        subscriber.stop();
        redis.delete(List.of(STREAM, DEAD_STREAM));
        jdbc.update("DELETE FROM product_snapshot");
        jdbc.update("DELETE FROM inbox_event");
        subscriber.start();
    }

    @AfterEach
    void stop() {
        subscriber.stop();
    }

    @Test
    void savesPriceAndSoldOut() {
        publish("e1", """
                {"productId":"p1","changeType":"CREATED","sourceRevision":1,"name":"두부","brand":"풀무원",
                 "price":3000,"discountPrice":2500,"soldOut":false,"categoryId":"c1",
                 "allergenLabels":[{"allergenCode":"SOY","relationType":"CONTAINS","verificationStatus":"VERIFIED"}]}""");
        awaitAcknowledged();

        Map<String, Object> row = product("p1");
        assertThat((BigDecimal) row.get("list_price_krw")).isEqualByComparingTo("3000");
        assertThat((BigDecimal) row.get("price_krw")).isEqualByComparingTo("2500");
        assertThat(row).containsEntry("is_sold_out", false).containsEntry("brand", "풀무원")
                .containsEntry("catalog_version", "cat-v1");
        assertThat(jdbc.queryForObject("SELECT allergen_labels -> 0 ->> 'allergenCode' || (source_payload ->> 'categoryId') "
                + "FROM product_snapshot WHERE product_id = 'p1'", String.class)).isEqualTo("SOYc1");

        publish("e2", updated("p1", 2, 2000, true));
        awaitAcknowledged();

        row = product("p1");
        // 판매가가 없으면 정가가 판매가다
        assertThat((BigDecimal) row.get("price_krw")).isEqualByComparingTo("2000");
        assertThat(row).containsEntry("is_sold_out", true);
    }

    @Test
    void appliesSameEventOnlyOnce() {
        publish("e1", updated("p1", 1, 1000, false));
        publish("e1", updated("p1", 2, 9999, true));
        awaitAcknowledged();

        assertThat((BigDecimal) product("p1").get("price_krw")).isEqualByComparingTo("1000");
        assertThat(inboxCount()).isEqualTo(1);
    }

    @Test
    void skipsOnlyOutdatedProductsInOneEvent() {
        publish("e1", updated("p1", 5, 5000, false) + "," + updated("p2", 1, 100, false));
        publish("e2", updated("p1", 5, 1, true) + "," + updated("p2", 2, 200, true));
        awaitAcknowledged();

        assertThat((BigDecimal) product("p1").get("price_krw")).isEqualByComparingTo("5000");
        assertThat((BigDecimal) product("p2").get("price_krw")).isEqualByComparingTo("200");
    }

    @Test
    void deletedProductKeepsRowAndIsNotRevivedByOutdatedChange() {
        publish("e1", updated("p1", 1, 1000, false));
        publish("e2", deleted("p1", 3) + "," + deleted("unknown", 3));
        publish("e3", updated("p1", 2, 2000, false) + "," + updated("unknown", 2, 2000, false));
        awaitAcknowledged();

        for (String productId : List.of("p1", "unknown")) {
            assertThat(product(productId)).containsEntry("is_sold_out", true)
                    .extractingByKey("deleted_at").isNotNull();
        }

        publish("e4", updated("p1", 4, 4000, false));
        awaitAcknowledged();
        assertThat(product("p1")).containsEntry("deleted_at", null).containsEntry("is_sold_out", false);
    }

    @Test
    void invalidEventIsSetAsideWithoutPartialSaveAndNextEventIsProcessed() {
        publishRaw(Map.of("eventType", "ProductChanged", "payload", "{}"));
        publish("bad-json", "{");
        publish("bad-type", "{\"productId\":\"p1\",\"changeType\":\"UNKNOWN\",\"sourceRevision\":1,\"name\":\"a\"}");
        // 첫 상품은 정상, 둘째 상품은 이름이 없음 → 첫 상품도 저장되면 안 된다
        publish("no-name", updated("p2", 1, 100, false)
                + ",{\"productId\":\"p3\",\"changeType\":\"CREATED\",\"sourceRevision\":1}");
        publish("ok", updated("p4", 1, 100, false));
        awaitAcknowledged();

        assertThat(redis.opsForStream().size(DEAD_STREAM)).isEqualTo(4);
        assertThat(jdbc.queryForList("SELECT product_id FROM product_snapshot", String.class)).containsExactly("p4");
        assertThat(jdbc.queryForList("SELECT event_id FROM inbox_event", String.class)).containsExactly("ok");
    }

    @Test
    void retriesUntilDatabaseRecovers() {
        // 재시도 한도(5회)보다 오래 이어지는 DB 장애에도 이벤트를 버리지 않는다
        doThrow(new TransientDataAccessResourceException("db down")).when(productSnapshots).save(any(), any(), any());
        publish("e1", updated("p1", 1, 1000, false));

        await().during(Duration.ofSeconds(1)).atMost(Duration.ofSeconds(3)).until(() -> pendingCount() == 1);
        assertThat(inboxCount()).isZero();

        doCallRealMethod().when(productSnapshots).save(any(), any(), any());
        awaitAcknowledged();
        assertThat(product("p1")).isNotNull();
        assertThat(redis.hasKey(DEAD_STREAM)).isFalse();
    }

    @Test
    void unexpectedFailureIsSetAsideAfterFiveAttempts() {
        doThrow(new IllegalStateException("bug")).when(productSnapshots).save(any(), any(), any());
        publish("e1", updated("p1", 1, 1000, false));
        awaitAcknowledged();

        assertThat(redis.opsForStream().size(DEAD_STREAM)).isEqualTo(1);
        assertThat(inboxCount()).isZero();
    }

    @Test
    void resumesUnacknowledgedEventAfterRestart() {
        subscriber.stop();
        redis.delete(STREAM);
        redis.opsForStream().createGroup(STREAM, ReadOffset.from("0"), GROUP);
        publish("e1", updated("p1", 1, 1000, false));
        // 받기만 하고 확인하기 전에 서비스가 멈춘 상황
        redis.opsForStream().read(Consumer.from(GROUP, GROUP), StreamOffset.create(STREAM, ReadOffset.lastConsumed()));
        assertThat(pendingCount()).isEqualTo(1);

        subscriber.start();
        awaitAcknowledged();
        assertThat(product("p1")).isNotNull();
    }

    @Test
    void unknownEventIsSetAsideAfterHold() {
        publishRaw(Map.of("eventType", "SomethingElse", "payload", "x"));
        await().atMost(Duration.ofSeconds(10)).ignoreExceptions().until(() -> pendingCount() == 1);
        awaitAcknowledged();

        assertThat(redis.opsForStream().size(DEAD_STREAM)).isEqualTo(1);
        assertThat(inboxCount()).isZero();
    }

    private static String updated(String productId, int revision, int price, boolean soldOut) {
        return """
                {"productId":"%s","changeType":"UPDATED","sourceRevision":%d,"name":"상품","price":%d,"soldOut":%s}"""
                .formatted(productId, revision, price, soldOut);
    }

    private static String deleted(String productId, int revision) {
        return "{\"productId\":\"%s\",\"changeType\":\"DELETED\",\"sourceRevision\":%d}".formatted(productId, revision);
    }

    private void publish(String eventId, String products) {
        Map<String, String> fields = new HashMap<>();
        fields.put("eventId", eventId);
        fields.put("eventType", "ProductChanged");
        fields.put("aggregateType", "ProductBatch");
        fields.put("aggregateId", UUID.randomUUID().toString());
        fields.put("aggregateRevision", "1");
        fields.put("schemaVersion", "1");
        fields.put("occurredAt", "2026-12-22T05:00:00Z");
        fields.put("payload", """
                {"catalogVersion":"cat-v1","changedAt":"2026-12-22T05:00:00Z","products":[%s]}""".formatted(products));
        publishRaw(fields);
    }

    private void publishRaw(Map<String, String> fields) {
        redis.opsForStream().add(MapRecord.create(STREAM, fields));
    }

    /** 지금까지 넣은 이벤트를 모두 받아 확인(XACK)까지 끝낼 때까지 기다린다. */
    private void awaitAcknowledged() {
        String lastId = redis.<String, String>opsForStream()
                .reverseRange(STREAM, Range.unbounded()).get(0).getId().getValue();
        await().atMost(Duration.ofSeconds(15)).ignoreExceptions().until(() ->
                redis.opsForStream().groups(STREAM).stream().anyMatch(group ->
                        group.lastDeliveredId().equals(lastId) && group.pendingCount() == 0));
    }

    private long pendingCount() {
        return redis.opsForStream().pending(STREAM, GROUP).getTotalPendingMessages();
    }

    private int inboxCount() {
        return jdbc.queryForObject("SELECT count(*) FROM inbox_event", Integer.class);
    }

    private Map<String, Object> product(String productId) {
        return jdbc.queryForMap("SELECT * FROM product_snapshot WHERE product_id = ?", productId);
    }
}
