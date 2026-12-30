package com.yorijori.preference.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.response.ApiResponse;
import com.yorijori.preference.client.CatalogSnapshotApi;
import com.yorijori.preference.domain.CatalogRelease;
import com.yorijori.preference.dto.HomeCommand;
import com.yorijori.preference.dto.ReasonQuery;
import com.yorijori.preference.dto.SwipeCommand;
import com.yorijori.preference.exception.SwipeErrorCode;
import com.yorijori.preference.repository.CatalogReplicaRepository;
import com.yorijori.preference.repository.HomeRepository;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.PlatformTransactionManager;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 실제 점수 계산, 배정, 노출 수락을 거친 근거를 PREF-020으로 읽는다. 문구는 테스트 예시다. */
@SpringBootTest(properties = {"spring.cloud.config.enabled=false", "eureka.client.enabled=false",
        "spring.data.redis.password=test-only", "management.health.redis.enabled=false", "INTERNAL_API_KEY=test-only",
        "preference.snapshot.enabled=true", "preference.snapshot.initial-delay-ms=3600000",
        "preference.ranking.dictionary-version=d1", "preference.ranking.template-version=t1",
        "preference.ranking.messages[10]=열 번 속성 예시 문구", "preference.ranking.messages[2]=두 번 속성 예시 문구",
        "preference.home.approved-dictionary=d1", "preference.home.approved-safety-metadata=v1"})
@Testcontainers(disabledWithoutDocker = true)
@Tag("postgres")
class RecommendationReasonFlowPostgresTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:18-alpine")
            .withUrlParam("currentSchema", "preference");

    @Autowired JdbcTemplate db;
    @Autowired JsonMapper json;
    @Autowired CatalogIndex index;
    @Autowired CatalogReplicaRepository replicas;
    @Autowired HomeRepository home;
    @Autowired HomeService homeService;
    @Autowired SwipeService swipe;
    @Autowired RecommendationQueue queue;
    @Autowired RecommendationReasonService reasons;
    @MockitoBean CatalogSnapshotApi api;
    private final String user = UUID.randomUUID().toString();
    private String session;

    @AfterEach
    void awaitRefresh() {
        Awaitility.await().atMost(10,TimeUnit.SECONDS).until(queue::idle);
    }

    @BeforeEach
    void prepare() {
        db.update("DELETE FROM preference.catalog_replica_state");
        db.update("INSERT INTO preference.user_preference(user_id,confirmed_like_count,personalization_unlocked) VALUES (?,10,true)",user);
        db.update("""
                INSERT INTO preference.onboarding(user_id,questionnaire_version,usage_contexts,favorite_food_ids,
                    allergy_selection_status,completed_at) VALUES (?,'v1','[]','[]','NONE',now())
                """,user);
        when(api.display(any(),any())).thenAnswer(call -> {
            var body = json.createObjectNode();
            body.putArray("missingProductIds");
            var rows = body.putArray("items");
            for (String id : call.<CatalogSnapshotApi.DisplayRequest>getArgument(1).productIds()) {
                rows.addObject().put("productId",id).put("productVersion","3").put("name","상품").put("saleStatus","ON_SALE")
                        .put("imageVersion","img").put("imageUrl","img.jpg").putObject("price").put("currency","KRW").put("amount",900);
            }
            return ApiResponse.ok(body);
        });
        // 10과 2는 가중치가 같고 30은 더 크다. 30에는 검수 문구를 등록하지 않았다.
        wish("a","[\"10\",\"2\"]",1);
        wish("b","[\"30\"]",2);
        wish("c","[\"30\"]",3);
    }

    private void wish(String product, String attributes, int order) {
        String id = UUID.randomUUID().toString();
        db.update("""
                INSERT INTO preference.wishlist_event(event_id,user_id,command_id,product_id,event_type,preference_epoch,
                    activity_date,signal,frozen_attribute_ids,dictionary_version,scoring_policy_version)
                VALUES (?,?,?,?,'ADD',0,'2026-12-09',1.5,?::jsonb,'d1','wishlist-taste-e-w04-v1')
                """,id,user,id,product,attributes);
        db.update("INSERT INTO preference.wishlist VALUES (?,?,?,now(),?)",product,user,id,order);
    }

    private void publish(String version, List<String> products) {
        var attributes = Map.of("silent",List.of("10","30"),"tie",List.of("10","2"),"plain",List.<String>of(),"last",List.<String>of());
        var items = new ArrayList<JsonNode>();
        var copies = new HashMap<String,JsonNode>();
        for (String id : products) {
            var item = json.createObjectNode().put("productId",id).put("productVersion","3").put("recommendable",true)
                    .put("saleStatus","ON_SALE").put("categoryId","c").put("homeCategoryId","c").put("categoryName","분류")
                    .put("subcategoryId","sub-"+id).put("departmentId","34").putNull("productTypeId").put("popularityScore",1)
                    .put("safetyMetadataVersion","v1").put("safetyInfoStatus","COMPLETE").put("ingredientInfoStatus","COMPLETE");
            item.putObject("price").put("amount",900).put("currency","KRW");
            item.putArray("ingredientIds");
            item.putArray("allergenIds");
            item.set("attributeIds",json.valueToTree(attributes.get(id)));
            items.add(item);
            copies.put(id,json.readTree("""
                    {"productId":"%s","name":"상품","price":1000,"discountPrice":900,"soldOut":false,"saleStatus":"ON_SALE",
                     "catalogVersion":"raw","sourceRevision":"3","deletedAt":null,"reviewCount":8,"rating":4,"ingredients":[]}
                    """.formatted(id)));
        }
        var definitions = new HashMap<String,CatalogRelease.Definition>();
        for (String id : List.of("10","2","30")) definitions.put(id,new CatalogRelease.Definition("food","taste","v"+id,true));
        var release = new CatalogRelease(version,"a".repeat(64),"d1",null,definitions,items);
        replicas.apply(replicas.current(),release,copies.values(),() -> null);
        index.publish(CatalogIndex.build(release,copies));
    }

    private JsonNode find(String product, String version, String token) {
        return reasons.find(user,product,new ReasonQuery(session,version),token);
    }

    private void missing(String product, String version, String token) {
        assertThatThrownBy(() -> find(product,version,token)).isInstanceOfSatisfying(BusinessException.class,
                e -> assertThat(e.getErrorCode()).isEqualTo(SwipeErrorCode.REASON_NOT_FOUND));
    }

    private JsonNode evidence(String product) {
        return json.readTree(db.queryForObject("""
                SELECT delivery_context->>'firstExposure' FROM preference.swipe_slot WHERE session_id=? AND product_id=? AND exposed_at IS NOT NULL
                """,String.class,session,product));
    }

    @Test
    void calculatedReasonsStayFrozenThroughSwipesTasteAndReleaseChanges() {
        publish("rec-a",List.of("silent","tie","plain","last"));
        var opened = homeService.command(user,"SCOPE",new HomeCommand.Scope(UUID.randomUUID().toString(),
                null,null,null,null,"PERSONAL",null,"CARD",null,null,null,null));
        session = opened.get("sessionId").asString();
        String generation = opened.get("scopeGeneration").asString();
        var order = new ArrayList<String>();
        var tokens = new HashMap<String,String>();
        var results = new HashMap<String,JsonNode>();
        for (int i=0; i<4; i++) {
            Awaitility.await().atMost(10,TimeUnit.SECONDS).until(queue::idle);
            var card = homeService.cards(user,new HomeCommand.Cards(session,generation,null,null)).at("/cards/0");
            String id = card.get("productId").asString();
            String token = card.get("cardToken").asString();
            homeService.command(user,"IMPRESSION",new HomeCommand.Impression(UUID.randomUUID().toString(),
                    session,generation,"0",token,"2026-12-30T01:00:00Z"));
            order.add(id);
            tokens.put(id,token);
            results.put(id,find(id,evidence(id).get("snapshotVersion").asString(),token));
            if (i==3) break;
            swipe.execute(user,SwipeCommand.Operation.SWIPE,new SwipeCommand(UUID.randomUUID().toString(),session,generation,"0",
                    Long.toString(home.state(user).revision()),token,id,SwipeCommand.Direction.RIGHT,null,null,null,null,null));
        }
        assertThat(order).startsWith("silent","tie").hasSize(4);
        // 문구가 없는 1위 속성 대신 문구가 있는 2위(10)를 쓰지 않는다.
        assertThat(evidence("silent").at("/selection/attributeId").asString()).isEqualTo("30");
        assertThat(results.get("silent")).isEqualTo(json.readTree("{\"reasonType\":\"NONE\",\"message\":null}"));
        // 동점은 숫자가 아니라 원형 ID의 코드 포인트 순서다.
        assertThat(evidence("tie").at("/selection/attributeId").asString()).isEqualTo("10");
        assertThat(results.get("tie")).isEqualTo(json.readTree("{\"reasonType\":\"ATTRIBUTE\",\"message\":\"열 번 속성 예시 문구\"}"));
        assertThat(evidence(order.get(2)).path("selection").has("attributeId")).isFalse();
        assertThat(results.get(order.get(2)).get("reasonType").asString()).isEqualTo("NONE");
        assertThat(evidence(order.get(3)).at("/selection/requestedType").asString()).isEqualTo("EXPLORE");
        assertThat(results.get(order.get(3)).get("reasonType").asString()).isEqualTo("NONE");

        // 스와이프로 취향이 확정돼 뒤 카드를 새 판으로 발행했다. 세션 판으로 조회하면 이유가 숨는다.
        String origin = evidence("tie").get("snapshotVersion").asString();
        String now = db.queryForObject("SELECT snapshot_revision::text FROM preference.swipe_session WHERE session_id=?",String.class,session);
        assertThat(now).isNotEqualTo(origin);
        missing("tie",now,tokens.get("tie"));

        wish("d","[\"2\"]",9);
        assertThat(find("tie",origin,tokens.get("tie"))).isEqualTo(results.get("tie"));

        // 새 추천판에 그대로 있는 상품은 유지하고 빠진 상품은 무효로 본다.
        publish("rec-b",List.of("silent","tie"));
        assertThat(find("tie",origin,tokens.get("tie"))).isEqualTo(results.get("tie"));
        missing(order.get(3),evidence(order.get(3)).get("snapshotVersion").asString(),tokens.get(order.get(3)));
        replicas.revoke("rec-b");
        missing("tie",origin,tokens.get("tie"));
    }

    @Test
    void unavailableConnectionIsReportedAsOutage() {
        var broken = mock(PlatformTransactionManager.class);
        when(broken.getTransaction(any())).thenThrow(new CannotCreateTransactionException("offline"));
        var service = new RecommendationReasonService(null,null,null,null,null,json,broken);
        assertThatThrownBy(() -> service.find(user,"p",new ReasonQuery("s","1"),"t")).isInstanceOfSatisfying(
                BusinessException.class, e -> assertThat(e.getErrorCode()).isEqualTo(SwipeErrorCode.REASON_UNAVAILABLE));
    }
}
