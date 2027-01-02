package com.yorijori.catalog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sun.net.httpserver.HttpServer;
import com.yorijori.catalog.service.RecommendationPublisher;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * WBS 2.3.7. 취향 서비스 응답을 Mock 객체가 아닌 실제 HTTP로 받고, 재고는 주문 1건의 처음부터 끝까지를 이어서 확인한다.
 * 기능별 세부 규칙은 ProductSearchPostgresTest와 CatalogOperationsPostgresTest가 맡는다.
 */
@SpringBootTest(properties = {
        "INTERNAL_API_KEY=test-only", "spring.cloud.config.enabled=false", "eureka.client.enabled=false",
        "spring.data.redis.password=test-only-not-used", "management.health.redis.enabled=false",
        "catalog.search.token-key=dGVzdC1vbmx5LXJhbmRvbS1rZXktMzItYnl0ZXMtbG9uZyEh",
        "catalog.recommendation.publish-schedule-enabled=false",
        "catalog.search.dictionary-version=d1", "catalog.search.allergen-codes=MILK,SOY"
})
@AutoConfigureMockMvc
@ActiveProfiles("inventory-test")
@Testcontainers(disabledWithoutDocker = true)
@ExtendWith(OutputCaptureExtension.class)
@Tag("postgres")
class CatalogIntegrationPostgresTest {
    @Container
    @ServiceConnection
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:18-alpine")
            .withUrlParam("currentSchema", "catalog");

    private static final String NO_ALLERGY = supply("", "d1");
    private static final String MILK_ALLERGY = supply("\"MILK\"", "d1");
    private static final ExecutorService preferenceThreads = Executors.newCachedThreadPool();
    private static final HttpServer preference = startPreference();
    private static volatile int preferenceStatus;
    private static volatile String preferenceBody;
    private static volatile long preferenceDelayMillis;

    @Autowired JdbcTemplate jdbc;
    @Autowired MockMvc mvc;
    @Autowired RecommendationPublisher publisher;

    @DynamicPropertySource
    static void preferenceUrl(DynamicPropertyRegistry registry) {
        registry.add("catalog.search.preference-url",
                () -> "http://127.0.0.1:" + preference.getAddress().getPort());
    }

    @AfterAll
    static void stopPreference() {
        preference.stop(0);
        preferenceThreads.shutdownNow();
    }

    @BeforeEach
    void seed() {
        preferenceStatus = 200;
        preferenceBody = NO_ALLERGY;
        preferenceDelayMillis = 0;
        jdbc.execute("""
                TRUNCATE catalog.product, catalog.dictionary_release, catalog.recent_search_state,
                    catalog.search_query_execution, catalog.inventory_operation, catalog.category,
                    catalog.catalog_release, catalog.recommendation_publication CASCADE;
                INSERT INTO catalog.dictionary_release VALUES ('d1',repeat('a',64),'PUBLISHED',now());
                INSERT INTO catalog.product(product_id,name,catalog_version,source_revision,list_price_krw,price_krw,
                    popularity_score,is_sold_out) VALUES
                    ('milk','간식 우유','v',1,2000,1000,99.9,false),
                    ('soy','간식 두유','v',1,2000,1500,50,false),
                    ('raw','간식 미검수','v',1,NULL,900,10,NULL);
                INSERT INTO catalog.product_allergen VALUES
                    ('MILK','CONTAINS','milk','VERIFIED','검수'),('SOY','CONTAINS','soy','VERIFIED','검수');
                INSERT INTO catalog.product_option VALUES ('sku','milk','기본',1000,'ON_SALE');
                """);
    }

    @Test
    void allergySuppliedOverHttpFiltersSearch() throws Exception {
        search().andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[*].productId", contains("milk", "soy", "raw")));
        preferenceBody = MILK_ALLERGY;
        // 검수되지 않은 상품은 안전하다고 볼 수 없어 함께 빠진다.
        search().andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[*].productId", contains("soy")));
    }

    @Test
    void preferenceFailureStopsSearchButNotProductSupply() throws Exception {
        for (int failure : new int[]{404, 503}) {
            preferenceStatus = failure;
            assertSearchNotReady();
        }
        preferenceStatus = 200;
        for (String broken : List.of("{}", "not json", supply("", "other-version"), supply("\"UNKNOWN\"", "d1"))) {
            preferenceBody = broken;
            assertSearchNotReady();
        }
        // 실패한 검색은 실행 기록을 남기지 않는다.
        assertThat(jdbc.queryForObject("SELECT count(*) FROM catalog.search_query_execution", Integer.class)).isZero();

        // 취향 서비스가 고장 나도 주문이 쓰는 일괄 조회와 상품 상세는 답한다.
        batch().andExpect(status().isOk());
        mvc.perform(get("/api/v1/products/milk").header("X-User-Id", "member")).andExpect(status().isOk());

        preferenceBody = NO_ALLERGY;
        search().andExpect(status().isOk());
    }

    @Test
    void slowPreferenceTimesOutInsteadOfSkippingAllergyFilter() throws Exception {
        preferenceDelayMillis = 4_000; // SearchHttpClient의 읽기 제한 3초보다 길다.
        assertSearchNotReady();
    }

    @Test
    void batchSuppliesCurrentPriceAndSaleStateWithoutTouchingStock() throws Exception {
        stock(5);
        batch().andExpect(jsonPath("$.data.items[*].discountPrice", contains(1000, 1500, 900)))
                .andExpect(jsonPath("$.data.items[*].saleStatus", contains("ON_SALE", "ON_SALE", "UNKNOWN")));
        jdbc.update("UPDATE catalog.product SET is_sold_out=true WHERE product_id='milk'");
        jdbc.update("UPDATE catalog.product SET price_krw=1600 WHERE product_id='soy'");
        batch().andExpect(jsonPath("$.data.items[*].discountPrice", contains(1000, 1600, 900)))
                .andExpect(jsonPath("$.data.items[*].saleStatus", contains("SOLD_OUT", "ON_SALE", "UNKNOWN")));
        assertStock(5, 0, 0);
        assertThat(operations()).isEmpty();
    }

    @Test
    void changeAfterPublicationReachesHomeDisplayButNotTheRelease() throws Exception {
        jdbc.execute("""
                INSERT INTO catalog.category(category_id,name) VALUES ('dairy','유제품');
                INSERT INTO catalog.dictionary_release VALUES ('a1',repeat('b',64),'PUBLISHED',now());
                INSERT INTO catalog.attribute_definition VALUES ('1','a1','s','taste','고소','고소',true,'taste');
                INSERT INTO catalog.product_attribute VALUES ('milk','a1','1',NULL);
                UPDATE catalog.product SET category_id='dairy', image_url='https://img/'||product_id, is_sold_out=false;
                """);
        publisher.publish();
        String release = recommendation();
        display().andExpect(jsonPath("$.data.items[*].price.amount", contains(1000, 1500, 900)));

        jdbc.execute("""
                UPDATE catalog.product SET price_krw=1100 WHERE product_id='milk';
                UPDATE catalog.product SET is_sold_out=true WHERE product_id='soy';
                UPDATE catalog.product SET image_url=NULL WHERE product_id='raw';
                """);
        assertThat(recommendation()).isEqualTo(release);
        display().andExpect(jsonPath("$.data.items[*].productId", contains("milk", "soy")))
                .andExpect(jsonPath("$.data.items[*].price.amount", contains(1100, 1500)))
                .andExpect(jsonPath("$.data.items[*].saleStatus", contains("ON_SALE", "SOLD_OUT")))
                .andExpect(jsonPath("$.data.missingProductIds", contains("raw")));

        publisher.publish();
        assertThat(recommendation()).isNotEqualTo(release);
        snapshot().andExpect(jsonPath("$.data.items[*].productId", contains("milk", "raw", "soy")))
                .andExpect(jsonPath("$.data.items[*].price.amount", contains(1100, 900, 1500)))
                .andExpect(jsonPath("$.data.items[*].recommendable", contains(true, true, false)));
    }

    @Test
    void repeatedPurchaseChangesStockOnce(CapturedOutput output) throws Exception {
        stock(5);
        for (int attempt = 0; attempt < 2; attempt++) {
            inventory("reserve", "order", "RESERVE", 2).andExpect(status().isOk());
        }
        for (int attempt = 0; attempt < 2; attempt++) {
            inventory("commit", "order", "COMMIT", 2).andExpect(status().isOk());
        }
        assertStock(3, 0, 2);
        assertThat(operations()).containsExactly("order RESERVE 2 RESERVED 3 1", "order COMMIT 2 COMMITTED 3 2");
        assertLogged(output, "reserve", "order", "RESERVE", "RESERVED", 3, 1, false);
        assertLogged(output, "reserve", "order", "RESERVE", "RESERVED", 3, 1, true);
        assertLogged(output, "commit", "order", "COMMIT", "COMMITTED", 3, 2, false);
        assertLogged(output, "commit", "order", "COMMIT", "COMMITTED", 3, 2, true);
    }

    @Test
    void lastUnitIsSoldToOneOrder() throws Exception {
        stock(1);
        var barrier = new CyclicBarrier(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            var orders = List.of("first", "second").stream().map(order -> pool.submit(() -> {
                barrier.await(10, TimeUnit.SECONDS);
                String reserved = inventory("reserve-" + order, order, "RESERVE", 1).andExpect(status().isOk())
                        .andReturn().getResponse().getContentAsString();
                if (reserved.contains("\"RESERVED\"")) {
                    inventory("commit-" + order, order, "COMMIT", 1).andExpect(status().isOk());
                    return "bought";
                }
                assertThat(reserved).contains("\"SOLD_OUT\"");
                return "sold out";
            })).toList();
            assertThat(List.of(orders.get(0).get(20, TimeUnit.SECONDS), orders.get(1).get(20, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder("bought", "sold out");
        } finally {
            pool.shutdownNow();
        }
        assertStock(0, 0, 2);
        assertThat(operations()).hasSize(3);
    }

    @Test
    void failedPaymentReturnsStock(CapturedOutput output) throws Exception {
        stock(5);
        inventory("reserve", "order", "RESERVE", 2).andExpect(status().isOk());
        assertStock(3, 2, 1);
        inventory("release", "order", "RELEASE", 2).andExpect(status().isOk());
        assertStock(5, 0, 2);
        assertThat(operations()).containsExactly("order RESERVE 2 RESERVED 3 1", "order RELEASE 2 RELEASED 5 2");
        assertLogged(output, "release", "order", "RELEASE", "RELEASED", 5, 2, false);
    }

    private ResultActions search() throws Exception {
        return mvc.perform(get("/api/v1/products/search").header("X-User-Id", "member").param("keyword", "간식"));
    }

    private void assertSearchNotReady() throws Exception {
        search().andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error.code").value("SAFETY_CONTEXT_NOT_READY"));
    }

    private ResultActions batch() throws Exception {
        return internal("/internal/v1/products/batch", "{\"productIds\":[\"milk\",\"soy\",\"raw\"]}");
    }

    private ResultActions display() throws Exception {
        return internal("/internal/v1/products/display-batch", "{\"productIds\":[\"milk\",\"soy\",\"raw\"]}")
                .andExpect(status().isOk());
    }

    private ResultActions snapshot() throws Exception {
        return mvc.perform(get("/internal/v2/catalog/recommendation-snapshot").header("X-Internal-Key", "test-only"))
                .andExpect(status().isOk());
    }

    private String recommendation() throws Exception {
        return snapshot().andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private ResultActions inventory(String command, String order, String type, int quantity) throws Exception {
        return internal("/internal/v1/inventory/operations", """
                {"commandId":"%s","orderId":"%s","operationType":"%s","items":[{"skuId":"sku","quantity":%d}]}
                """.formatted(command, order, type, quantity));
    }

    private ResultActions internal(String path, String body) throws Exception {
        return mvc.perform(post(path).header("X-Internal-Key", "test-only").contentType("application/json").content(body));
    }

    private void stock(int available) {
        jdbc.update("INSERT INTO catalog.inventory(sku_id,available_quantity) VALUES ('sku',?)", available);
    }

    private void assertStock(int available, int reserved, int version) {
        assertThat(jdbc.queryForObject("SELECT concat_ws(' ',available_quantity,reserved_quantity,inventory_version) "
                + "FROM catalog.inventory WHERE sku_id='sku'", String.class))
                .isEqualTo(available + " " + reserved + " " + version);
    }

    private List<String> operations() {
        return jdbc.queryForList("SELECT concat_ws(' ',order_id,operation_type,quantity,status,result_available_quantity,"
                + "result_inventory_version) FROM catalog.inventory_operation ORDER BY created_at", String.class);
    }

    private static void assertLogged(CapturedOutput output, String command, String order, String type, String result,
            int available, int version, boolean replay) {
        assertThat(output).contains("Inventory command=" + command + " order=" + order + " operation=" + type
                + " status=" + result + " available=" + available + " version=" + version + " replay=" + replay);
    }

    private static String supply(String codes, String version) {
        return """
                {"success":true,"data":{"allergenCodes":[%s],"customAllergens":[],"dictionaryVersion":"%s",
                 "constraintVersion":"1"},"error":null}
                """.formatted(codes, version);
    }

    private static HttpServer startPreference() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            server.setExecutor(preferenceThreads);
            server.createContext("/", exchange -> {
                boolean expected = "/internal/v1/users/member/allergens".equals(exchange.getRequestURI().getPath())
                        && "test-only".equals(exchange.getRequestHeaders().getFirst("X-Internal-Key"));
                try {
                    Thread.sleep(preferenceDelayMillis);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                byte[] body = preferenceBody.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(expected ? preferenceStatus : 401, body.length);
                exchange.getResponseBody().write(body);
                exchange.close();
            });
            server.start();
            return server;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
