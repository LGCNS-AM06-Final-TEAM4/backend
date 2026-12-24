package com.yorijori.catalog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import java.util.Collections;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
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
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

@SpringBootTest(properties = {"INTERNAL_API_KEY=test-only-key", "spring.cloud.config.enabled=false", "eureka.client.enabled=false",
        "spring.data.redis.password=test-only-not-used", "management.health.redis.enabled=false"})
@AutoConfigureMockMvc
@ActiveProfiles("inventory-test")
@Testcontainers(disabledWithoutDocker = true)
@Tag("postgres")
class CatalogOperationsPostgresTest {
    @Container
    @ServiceConnection
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:18-alpine")
            .withUrlParam("currentSchema", "catalog");

    private static final String BATCH = "/internal/v1/products/batch";
    private static final String INVENTORY = "/internal/v1/inventory/operations";
    private static final String RESULT = "$.data.results[0]";
    private static final String ITEM = "$.data.items[0]";
    @Autowired JdbcTemplate jdbc;
    @Autowired MockMvc mvc;
    @Autowired DataSource dataSource;

    @BeforeEach
    void seed() {
        jdbc.execute("""
                TRUNCATE catalog.product, catalog.ingredient, catalog.dictionary_release CASCADE;
                INSERT INTO catalog.product(product_id,name,catalog_version,list_price_krw,price_krw,is_sold_out,
                    image_url,category_path,source_revision) VALUES
                    ('01','A','v',1000,790,false,'main','["food","milk"]',17),
                    ('1','B','v',null,null,null,null,null,0),
                    ('2','C','v',100,90,true,null,null,1), ('3','D','v',100,80,false,null,null,1);
                UPDATE catalog.product SET deleted_at=now() WHERE product_id='3';
                INSERT INTO catalog.product_option VALUES ('a','01','A',850,'ON_SALE'),
                    ('b','01','B',900,'SOLD_OUT'),('c','01','C',null,'UNKNOWN');
                INSERT INTO catalog.inventory(sku_id,available_quantity) VALUES ('a',1),('b',null);
                """);
    }

    private ResultActions postInternal(String path, String body) throws Exception {
        return mvc.perform(post(path).header("X-Internal-Key", "test-only-key")
                .contentType("application/json").content(body));
    }

    private ResultActions batch(String ids) throws Exception {
        return postInternal(BATCH, "{\"productIds\":[" + ids + "]}");
    }

    @Test
    void batchPreservesIdsAndUnknownsAndSeparatesOptionPrice() throws Exception {
        batch("\"01\",\"3\",\"1\",\"2\",\"missing\",\"01\"").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.notFoundIds", contains("3","missing")))
                .andExpect(jsonPath("$.data.items[*].productId", contains("01","1","2")))
                .andExpect(jsonPath("$.data.items[*].saleStatus", contains("ON_SALE","UNKNOWN","SOLD_OUT")))
                .andExpect(jsonPath(ITEM + ".price").value(1000))
                .andExpect(jsonPath(ITEM + ".discountPrice").value(790))
                .andExpect(jsonPath(ITEM + ".discountRate").value(21))
                .andExpect(jsonPath(ITEM + ".sourceRevision").value("17"))
                .andExpect(jsonPath(ITEM + ".categoryPath", contains("food","milk")))
                .andExpect(jsonPath(ITEM + ".imageVersion", notNullValue()))
                .andExpect(jsonPath("$.data.items[1].imageVersion", nullValue()))
                .andExpect(jsonPath("$.data.items[1].soldOut", nullValue()))
                .andExpect(jsonPath("$.data.items[1].discountPrice", nullValue()))
                .andExpect(jsonPath("$.data.items[1].imageUrls", empty()));
        mvc.perform(get("/api/v1/products/01").principal(() -> "member"))
                .andExpect(jsonPath("$.data.options[*].skuId", contains("a","b","c")))
                .andExpect(jsonPath("$.data.options[0].price").value(850))
                .andExpect(jsonPath("$.data.options[1].saleStatus").value("SOLD_OUT"))
                .andExpect(jsonPath("$.data.options[2].price", nullValue()));
    }

    @Test
    void nestedDataUsesLinkedRowsAndGalleryOrder() throws Exception {
        jdbc.execute("""
                INSERT INTO catalog.product_image VALUES ('1','01','last','GALLERY',2),
                    ('2','01','main','GALLERY',1),('3','01','hidden','DETAIL',0);
                INSERT INTO catalog.product_allergen VALUES ('MILK','MAY_CONTAIN','01','UNVERIFIED',null);
                INSERT INTO catalog.ingredient VALUES ('milk','우유','우유','d',true);
                INSERT INTO catalog.product_ingredient VALUES ('01','milk','{}');
                INSERT INTO catalog.dictionary_release VALUES ('d',repeat('a',64),'PUBLISHED');
                INSERT INTO catalog.attribute_definition VALUES ('x','d','food','kind','value','value',true,'role');
                INSERT INTO catalog.product_attribute VALUES ('01','d','x',null);
                """);
        batch("\"01\"").andExpect(status().isOk())
                .andExpect(jsonPath(ITEM + ".imageUrls", contains("main","last")))
                .andExpect(jsonPath(ITEM + ".allergens[0].relationType").value("MAY_CONTAIN"))
                .andExpect(jsonPath(ITEM + ".dictionaryVersion").value("d"))
                .andExpect(jsonPath(ITEM + ".ingredients[0].name").value("우유"))
                .andExpect(jsonPath(ITEM + ".attributes[0].value").value("value"));
    }

    @Test
    void unpublishedDictionaryDoesNotLeakOrHidePublishedLinks() throws Exception {
        jdbc.execute("""
                INSERT INTO catalog.dictionary_release VALUES ('draft',repeat('b',64),'DRAFT'),
                    ('live',repeat('a',64),'PUBLISHED');
                INSERT INTO catalog.ingredient VALUES ('x','초안','초안','draft',true),('y','공개','공개','live',true);
                UPDATE catalog.product SET semantic_id='x' WHERE product_id IN ('01','1');
                INSERT INTO catalog.product_ingredient VALUES ('01','x','{}'),('01','y','{}'),('1','x','{}');
                INSERT INTO catalog.attribute_definition VALUES
                    ('a','draft','food','kind','hidden','hidden',true,'role'),
                    ('b','live','food','kind','visible','visible',true,'role');
                INSERT INTO catalog.product_attribute VALUES ('01','draft','a',null),('01','live','b',null),
                    ('1','draft','a',null);
                """);
        batch("\"01\",\"1\"").andExpect(status().isOk())
                .andExpect(jsonPath(ITEM + ".semanticId", nullValue()))
                .andExpect(jsonPath(ITEM + ".dictionaryVersion").value("live"))
                .andExpect(jsonPath(ITEM + ".ingredients[*].semanticId", contains("y")))
                .andExpect(jsonPath(ITEM + ".attributes[*].attributeId", contains("b")))
                .andExpect(jsonPath("$.data.items[1].dictionaryVersion", nullValue()))
                .andExpect(jsonPath("$.data.items[1].ingredients", empty()))
                .andExpect(jsonPath("$.data.items[1].attributes", empty()));
    }

    @Test
    void limitsBeforeDeduplication() throws Exception {
        String ids = String.join(",", Collections.nCopies(200, "\"01\""));
        batch(ids).andExpect(status().isOk());
        batch(ids + ",\"01\"").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("TOO_MANY_IDS"));
        batch("1").andExpect(status().isBadRequest());
        batch("null").andExpect(status().isBadRequest());
    }

    private String body(String command, String order, String type, String sku, String quantity) {
        return """
                {"commandId":"%s","orderId":"%s","operationType":"%s","items":[{"skuId":"%s","quantity":%s}]}
                """.formatted(command, order, type, sku, quantity);
    }

    private ResultActions run(String command, String type, int quantity) throws Exception {
        return postInternal(INVENTORY, body(command, "order", type, "a", Integer.toString(quantity)));
    }

    @Test
    void requiresOneValidInternalKeyEvenWithPrincipalAndRole() throws Exception {
        for (String path : new String[]{BATCH, INVENTORY}) {
            var request = post(path).principal(() -> "order-service").with(http -> {
                http.addUserRole("ORDER_SERVICE");
                return http;
            }).contentType("application/json").content("{}");
            mvc.perform(request).andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.error.code").value("UNAUTHORIZED"));
            mvc.perform(post(path).header("X-Internal-Key", "wrong").contentType("application/json").content("{}"))
                    .andExpect(status().isUnauthorized());
            mvc.perform(post(path).header("X-Internal-Key", "test-only-key", "wrong")
                    .contentType("application/json").content("{}")).andExpect(status().isUnauthorized());
        }
        assertStock(1,0,0,0);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0","-1","1.2","\"1\"","2147483648","null"})
    void invalidQuantity(String quantity) throws Exception {
        postInternal(INVENTORY, body("r","o","RESERVE","a",quantity)).andExpect(status().isBadRequest());
    }

    @Test
    void rejectsInvalidCommandsBeforeChangingStock() throws Exception {
        for (String invalid : new String[]{body(" ","o","RESERVE","a","1"),
                body("r","o","OTHER","a","1"), body("r","o","RESERVE","a".repeat(65),"1"),
                body("r","o","RESERVE","a","1").replace("[{", "[{}, {")}) {
            postInternal(INVENTORY, invalid).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"));
        }
        assertStock(1,0,0,0);
    }

    @Test
    void receiptFailureRollsBackStock() throws Exception {
        jdbc.execute("ALTER TABLE catalog.inventory_operation ADD CONSTRAINT reject_test CHECK (command_id <> 'fail')");
        try {
            run("fail","RESERVE",1).andExpect(status().isInternalServerError());
            assertStock(1,0,0,0);
        } finally {
            jdbc.execute("ALTER TABLE catalog.inventory_operation DROP CONSTRAINT reject_test");
        }
    }

    @Test
    void unknownAndUninitialized() throws Exception {
        for (String sku : new String[]{"b","c","x"}) {
            postInternal(INVENTORY, body("r","o","RESERVE",sku,"1"))
                    .andExpect(status().is(sku.equals("x") ? 404 : 503))
                    .andExpect(jsonPath("$.error.code").value(sku.equals("x") ? "SKU_NOT_FOUND" : "INVENTORY_NOT_READY"));
        }
    }

    @Test
    void releaseAndReplayOriginalResults() throws Exception {
        run("r","RESERVE",1).andExpect(jsonPath(RESULT + ".status").value("RESERVED"));
        var sold = body("s","other","RESERVE","a","1");
        postInternal(INVENTORY,sold).andExpect(jsonPath(RESULT + ".status").value("SOLD_OUT"));
        run("l","RELEASE",1).andExpect(jsonPath(RESULT + ".availableQuantity").value(1))
                .andExpect(jsonPath(RESULT + ".inventoryVersion").value("2"));
        run("r","RESERVE",1).andExpect(jsonPath(RESULT + ".inventoryVersion").value("1"))
                .andExpect(jsonPath(RESULT + ".availableQuantity").value(0));
        postInternal(INVENTORY,sold).andExpect(jsonPath(RESULT + ".status").value("SOLD_OUT"));
        run("l","RELEASE",1).andExpect(jsonPath(RESULT + ".status").value("RELEASED"));
        assertStock(1,0,2,3);
    }

    @Test
    void insufficientCommitAndInvalidTransitions() throws Exception {
        run("i","RESERVE",2).andExpect(jsonPath(RESULT + ".status").value("INSUFFICIENT"));
        assertStock(1,0,0,1);
        run("z","COMMIT",1).andExpect(status().isConflict());
        run("r","RESERVE",1).andExpect(status().isOk());
        run("i","RESERVE",2).andExpect(jsonPath(RESULT + ".availableQuantity").value(1));
        run("r","RESERVE",2).andExpect(status().is(422));
        run("d","RESERVE",1).andExpect(status().isConflict());
        run("w","RELEASE",2).andExpect(status().isConflict());
        run("c","COMMIT",1).andExpect(jsonPath(RESULT + ".status").value("COMMITTED"));
        run("x","RELEASE",1).andExpect(status().isConflict());
        assertStock(0,0,2,3);
    }

    @Test
    void inFlightCommandDoesNotWait() throws Exception {
        try (var connection = dataSource.getConnection(); var statement = connection.createStatement()) {
            connection.setAutoCommit(false);
            statement.execute("SELECT pg_advisory_xact_lock(1, hashtext('r'))");
            run("r","RESERVE",1).andExpect(status().isConflict())
                    .andExpect(jsonPath("$.error.code").value("COMMAND_IN_PROGRESS"));
            connection.rollback();
        }
        assertStock(1,0,0,0);
    }

    @Test
    void lastUnitRace() throws Exception {
        var pool = Executors.newFixedThreadPool(2);
        var barrier = new CyclicBarrier(2);
        try {
            var futures = java.util.stream.Stream.of("1","2").map(id -> pool.submit(() -> {
                barrier.await(10, TimeUnit.SECONDS);
                return postInternal(INVENTORY,body(id,id,"RESERVE","a","1")).andExpect(status().isOk())
                        .andReturn().getResponse().getContentAsString();
            })).toList();
            String results = futures.get(0).get(15,TimeUnit.SECONDS) + futures.get(1).get(15,TimeUnit.SECONDS);
            assertThat(results).contains("RESERVED","SOLD_OUT");
            assertStock(0,1,1,2);
        } finally {
            pool.shutdownNow();
        }
    }

    private void assertStock(int available, int reserved, int version, int commands) {
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM catalog.inventory WHERE sku_id='a' AND available_quantity=?
                AND reserved_quantity=? AND inventory_version=?
                """, Integer.class, available, reserved, version)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM catalog.inventory_operation",Integer.class))
                .isEqualTo(commands);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM catalog.outbox_event",Integer.class)).isZero();
    }
}
