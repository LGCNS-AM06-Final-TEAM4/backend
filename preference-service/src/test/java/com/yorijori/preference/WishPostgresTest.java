package com.yorijori.preference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

@SpringBootTest(properties = {
        "INTERNAL_API_KEY=test-only", "spring.cloud.config.enabled=false", "eureka.client.enabled=false",
        "spring.datasource.password=test-only", "spring.data.redis.password=test-only",
        "management.health.redis.enabled=false"
})
@AutoConfigureMockMvc
@Testcontainers(disabledWithoutDocker = true)
@Tag("postgres")
class WishPostgresTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:18-alpine")
            .withUrlParam("currentSchema","preference");
    private static final String API = "/api/v1/wishes";
    private static HttpServer server;
    private static final AtomicInteger calls = new AtomicInteger();
    private static volatile String reply;
    private static volatile String requested;

    @DynamicPropertySource
    static void catalog(DynamicPropertyRegistry registry) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/internal/v1/products/batch", exchange -> {
            calls.incrementAndGet();
            requested = new String(exchange.getRequestBody().readAllBytes(),StandardCharsets.UTF_8);
            boolean ok = "test-only".equals(exchange.getRequestHeaders().getFirst("X-Internal-Key"))
                    && "POST".equals(exchange.getRequestMethod()) && reply != null;
            byte[] response = (ok ? reply : "{}").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type","application/json");
            exchange.sendResponseHeaders(ok ? 200 : 503,response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        registry.add("clients.catalog.url",() -> "http://127.0.0.1:"+server.getAddress().getPort());
    }

    @AfterAll
    static void close() {
        if (server != null) server.stop(0);
    }

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate db;
    @Autowired com.yorijori.preference.service.ActivityService activity;
    @Autowired JsonMapper json;
    final String user = key();

    private static String key() { return UUID.randomUUID().toString(); }

    @BeforeEach
    void prepare() {
        calls.set(0);
        reply = null;
        db.update("""
                INSERT INTO preference.catalog_replica_state(catalog_version,dictionary_version,manifest_hash)
                VALUES ('v1','d1','h') ON CONFLICT DO NOTHING
                """);
        db.update("""
                INSERT INTO preference.product_snapshot(product_id,name,catalog_version,source_revision,
                    list_price_krw,price_krw,is_sold_out,source_payload)
                VALUES (?,'food','v1',1,2000,1200,false,'{"categoryId":"food"}'),
                       (?,'drink','v1',1,2000,1500,true,'{"categoryId":"drink"}')
                """,user+"a",user+"b");
    }

    private JsonNode send(MockHttpServletRequestBuilder request, int code) throws Exception {
        var response = mvc.perform(request.header("X-User-Id",user)).andExpect(status().is(code))
                .andReturn().getResponse();
        return json.readTree(response.getContentAsByteArray()).path(code==200 ? "data" : "error");
    }

    private MockHttpServletRequestBuilder write(MockHttpServletRequestBuilder request, String key) {
        return request.header("Preference-Epoch","0").header("Idempotency-Key",key);
    }

    private JsonNode add(String suffix) throws Exception {
        return send(write(put(API+"/"+user+suffix),key()),200);
    }

    private JsonNode remove(JsonNode row, int code) throws Exception {
        return send(write(delete(API+"/"+row.path("productId").asString()),key())
                .header("If-Match",row.path("wishTag").asString()),code);
    }

    @Test
    void removingLastWishReplaysFromNonEmptyCheckpoint() throws Exception {
        var row = add("a");
        assertThat(count("general_activity_day")).isOne();
        remove(row,200);
        assertThat(count("general_activity_day")).isZero();
        activity.rebuild(user,0);
        assertThat(count("general_activity_day")).isZero();
        assertThat(db.queryForObject("""
                SELECT through_change_ord FROM preference.preference_checkpoint WHERE user_id=?
                """,Long.class,user)).isEqualTo(2L);
    }

    private ObjectNode target(JsonNode row) {
        var t = json.createObjectNode();
        for (String k : new String[]{"productId","activeAddEventId","wishlistRevision"}) t.set(k,row.get(k));
        return t;
    }

    private JsonNode batch(String payload, String key, int code) throws Exception {
        return send(write(post(API+"/batch-delete"),key).contentType(MediaType.APPLICATION_JSON).content(payload),code);
    }

    private int count(String table) {
        return db.queryForObject("SELECT count(*) FROM preference."+table+" WHERE user_id=?",Integer.class,user);
    }

    @Test
    void replayAndEpoch() throws Exception {
        String key = key();
        var first = send(write(put(API+"/"+user+"a"),key),200);
        assertThat(add("a")).isEqualTo(first);
        assertThat(send(write(put(API+"/"+user+"b"),key),422).path("code").asString())
                .isEqualTo("COMMAND_PAYLOAD_MISMATCH");
        assertThat(remove(first,200).path("wishCount").asInt()).isZero();
        remove(first,200);
        assertThat(send(write(put(API+"/"+user+"a"),key),200)).isEqualTo(first);
        assertThat(count("wishlist")).isZero();
        assertThat(count("wishlist_event")).isEqualTo(2);
        db.update("UPDATE preference.user_preference SET preference_epoch=1 WHERE user_id=?",user);
        assertThat(send(write(put(API+"/"+user+"a"),key),409).path("code").asString()).isEqualTo("STALE_EPOCH");
    }

    @Test
    void changedSelectionRollsBackAndSameRemovalCanBeProved() throws Exception {
        var a = add("a");
        var b = add("b");
        remove(b,200);
        var newer = add("b");
        assertThat(newer.path("wishTag")).isNotEqualTo(b.path("wishTag"));
        remove(b,409);
        String stale = "{\"targets\":["+target(a)+","+target(b)+"]}";
        assertThat(batch(stale,key(),409).path("code").asString()).isEqualTo("WISH_CONFLICT");
        assertThat(count("wishlist")).isEqualTo(2);
        remove(newer,200);
        remove(b,409);
        String valid = "{\"targets\":["+target(a)+","+target(newer)+"]}";
        String key = key();
        var done = batch(valid,key,200);
        assertThat(done.path("removedCount").asInt()).isOne();
        assertThat(batch(valid,key,200)).isEqualTo(done);
        assertThat(batch(valid,key(),200).path("removedCount").asInt()).isZero();
        assertThat(count("wishlist_event")).isEqualTo(6);
    }

    @Test
    void filterCursorStatusAndDisplayChange() throws Exception {
        var first = add("a");
        add("b");
        var page = send(get(API).param("size","1"),200);
        assertThat(page.at("/items/0/soldOut").asBoolean()).isTrue();
        assertThat(page.path("allCount").asInt()).isEqualTo(2);
        assertThat(page.path("categoryCounts").size()).isEqualTo(2);
        String cursor = page.path("nextCursor").asString();
        send(get(API).param("categoryId","food").param("cursor",cursor),409);
        var second = send(get(API).param("cursor",cursor),200);
        assertThat(second.at("/items/0/discountRate").asInt()).isEqualTo(40);
        assertThat(second.at("/items/0/wishTag")).isEqualTo(first.path("wishTag"));
        db.update("UPDATE preference.product_snapshot SET price_krw=900 WHERE product_id=?",user+"a");
        var food = send(get(API).param("categoryId","food"),200);
        assertThat(food.path("totalCount").asInt()).isOne();
        assertThat(food.at("/items/0/discountPrice").asInt()).isEqualTo(900);
        assertThat(food.at("/items/0/wishTag")).isEqualTo(first.path("wishTag"));
        var status = send(get(API+"/status").param("productIds",user+"a","missing"),200);
        assertThat(status.at("/items/0/wishTag")).isEqualTo(first.path("wishTag"));
        assertThat(status.at("/items/1/wishTag").isNull()).isTrue();
        assertThat(calls.get()).isZero();
    }

    @Test
    void onlyMissingProductsUseAuthenticatedBatchAndMissingDisplayRemainsRemovable() throws Exception {
        add("a");
        reply = """
                {"success":true,"data":{"items":[{"productId":"remote","name":"remote","imageUrls":["img"],
                 "price":3000,"discountPrice":2100,"soldOut":false,"categoryId":"food","brand":"test",
                 "attributes":[{"attributeId":"hot","kind":"taste"}],"dictionaryVersion":"v2"}],"notFoundIds":[]}}
                """;
        var remote = send(write(put(API+"/remote"),key()),200);
        assertThat(send(get(API),200).at("/items/0/imageUrl").asString()).isEqualTo("img");
        assertThat(requested).isEqualTo("{\"productIds\":[\"remote\"]}");
        assertThat(db.queryForObject("""
                SELECT frozen_attribute_ids->>0 FROM preference.wishlist_event WHERE user_id=? AND product_id='remote'
                """,String.class,user)).isEqualTo("hot");
        reply = """
                {"success":true,"data":{"items":[],"notFoundIds":["remote"]}}
                """;
        var list = send(get(API),200);
        assertThat(list.path("allCount").asInt()).isEqualTo(2);
        assertThat(list.at("/items/0/wishTag")).isEqualTo(remote.path("wishTag"));
        assertThat(list.at("/items/0/soldOut").isNull()).isTrue();
        reply = null;
        send(get(API),503);
        remove(remote,200);
        send(write(put(API+"/remote"),key()),503);
        assertThat(count("wishlist")).isOne();
        reply = "{\"success\":true,\"data\":{\"items\":[],\"notFoundIds\":[\"remote\"]}}";
        send(write(put(API+"/remote"),key()),404);
    }

    @Test
    void invalidSelectionsAndHeaders() throws Exception {
        var t = target(add("a")).toString();
        assertThat(batch("{\"targets\":[]}",key(),400).path("code").asString()).isEqualTo("EMPTY_SELECTION");
        assertThat(batch("{\"targets\":["+t+","+t+"]}",key(),400).path("code").asString()).isEqualTo("DUPLICATE_TARGET");
        assertThat(batch("{\"targets\":["+String.join(",",Collections.nCopies(101,t))+"]}",key(),400)
                .path("code").asString()).isEqualTo("TOO_MANY_TARGETS");
        batch("{\"targets\":["+t+"],\"all\":true}",key(),400);
        batch("{\"productIds\":[\"a\"]}",key(),400);
        send(put(API+"/anything"),400);
        send(write(delete(API+"/"+user+"a"),key()),400);
        send(get(API+"/status").param("productIds",String.join(",",Collections.nCopies(51,"a"))),400);
        assertThat(count("wishlist")).isOne();
    }

    @Test
    void oneHundredTargetsAreRemovedTogether() throws Exception {
        db.update("""
                INSERT INTO preference.product_snapshot(product_id,name,catalog_version,source_revision,price_krw)
                SELECT ? || i,'bulk','v1',1,500 FROM generate_series(1,100) i
                """,user);
        var request = json.createObjectNode();
        var targets = request.putArray("targets");
        for (int i=1; i<=100; i++) targets.add(target(add(Integer.toString(i))));
        assertThat(send(get(API).param("size","100"),200).path("items").size()).isEqualTo(100);
        var removed = batch(request.toString(),key(),200);
        assertThat(removed.path("removedCount").asInt()).isEqualTo(100);
        assertThat(removed.path("wishCount").asInt()).isZero();
        assertThat(count("wishlist_event")).isEqualTo(200);
        assertThat(db.queryForObject("""
                SELECT count(*) FROM preference.product_day_contribution
                 WHERE user_id=? AND effective_positive_signal<>0
                """,Integer.class,user)).isZero();
    }

    @Test
    void removingPreResetWishDoesNotRecreateOldContribution() throws Exception {
        var row = add("a");
        db.update("DELETE FROM preference.product_day_contribution WHERE user_id=?",user);
        db.update("UPDATE preference.user_preference SET preference_epoch=1 WHERE user_id=?",user);
        send(delete(API+"/"+user+"a").header("Idempotency-Key",key()).header("Preference-Epoch","1")
                .header("If-Match",row.path("wishTag").asString()),200);
        assertThat(count("product_day_contribution")).isZero();
        assertThat(count("wishlist")).isZero();
    }

    @Test
    void concurrentAddsCreateOneEvent() throws Exception {
        var pool = Executors.newFixedThreadPool(2);
        var start = new CyclicBarrier(2);
        Callable<JsonNode> work = () -> {
            start.await(5,TimeUnit.SECONDS);
            return add("a");
        };
        try {
            var a = pool.submit(work);
            var b = pool.submit(work);
            assertThat(a.get(10,TimeUnit.SECONDS)).isEqualTo(b.get(10,TimeUnit.SECONDS));
            assertThat(count("wishlist_event")).isOne();
            assertThat(count("product_day_contribution")).isOne();
        } finally {
            pool.shutdownNow();
        }
    }
}
