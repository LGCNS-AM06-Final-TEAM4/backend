package com.yorijori.preference;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import com.yorijori.preference.service.HomeSupply;
import com.yorijori.preference.service.HomeCartCounts;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import java.util.Optional;
import java.util.List;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.yorijori.preference.repository.SwipeRepository;
import java.util.UUID;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

@SpringBootTest(properties = {
        "preference.home.approved-dictionary=d1", "preference.home.approved-safety-metadata=v1",
        "INTERNAL_API_KEY=test-only", "spring.cloud.config.enabled=false", "eureka.client.enabled=false",
        "spring.datasource.password=test-only", "spring.data.redis.password=test-only",
        "management.health.redis.enabled=false"
})
@AutoConfigureMockMvc
@Testcontainers(disabledWithoutDocker = true)
@Tag("postgres")
class SwipePostgresTest {
    @Container
    @ServiceConnection
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:18-alpine")
            .withUrlParam("currentSchema", "preference");

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate db;
    @Autowired SwipeRepository repository;
    @Autowired com.yorijori.preference.service.ActivityService activity;
    @Autowired JsonMapper json;
    private final String user = UUID.randomUUID().toString();
    private static final String SWIPE = "/swipes";
    private static final String UNDO = "/swipes/undo";
    private static final String FEEDBACK = "/dislike-feedbacks";
    private static final String ADVANCE = "/sessions/current/advance";

    @BeforeEach
    void prepare() {
        db.update("INSERT INTO preference.user_preference(user_id,confirmed_like_count) VALUES (?,9)", user);
        db.update("""
                INSERT INTO preference.onboarding(user_id,questionnaire_version,usage_contexts,favorite_food_ids,
                       allergy_selection_status,completed_at) VALUES (?,'v1','[]','[]','NONE',now())
                """, user);
        db.update("""
                INSERT INTO preference.swipe_session(session_id,user_id,generation,scope_key,mode,status,navigation_state)
                VALUES (?,?,0,'ALL','POPULAR','ACTIVE','{"writerId":"w","currentSlotNo":1,"nextSlotNo":2}')
                """, user, user);
        db.update("""
                INSERT INTO preference.recommendation_snapshot(snapshot_id,user_id,session_id,preference_epoch,
                   authority_revision,constraint_version,session_generation,catalog_version,payload)
                VALUES (?,?,?,0,0,0,0,'v1','{}')
                """, user, user, user);
        db.update("""
                INSERT INTO preference.catalog_replica_state(catalog_version,dictionary_version,manifest_hash)
                VALUES ('v1','d1','hash') ON CONFLICT DO NOTHING
                """);
        for (int i=1; i<=3; i++) {
            String product = user + i;
            db.update("""
                    INSERT INTO preference.product_snapshot(product_id,name,catalog_version,source_revision,price_krw,source_payload)
                    VALUES (?,'food','v1',1,1200,?::jsonb)
                    """, product, """
                    {"recommendationV2":{"catalogVersion":"v1","productVersion":"1","ingredientInfoStatus":"COMPLETE",
                    "productId":"%s","recommendable":true,"saleStatus":"ON_SALE",
                    "safetyInfoStatus":"COMPLETE","safetyMetadataVersion":"v1","allergenIds":[],"ingredientIds":["egg"]}}
                    """.formatted(product));
            db.update("""
                    INSERT INTO preference.swipe_slot(slot_no,session_id,product_id,snapshot_id,slot_state,delivery_context)
                    VALUES (?,?,?,?,'FROZEN',?::jsonb)
                    """, i,user,product,user, """
                    {"writerId":"w","assignmentGeneration":0,"policyVersion":"5.11","actualType":"POPULAR",
                     "frozenRole":"%s","gateEvidence":"READY","cardToken":"t%d","nextSlotNo":%d,
                     "card":{"name":"food","price":1200,"soldOut":false,"imageUrls":["food.jpg"],"rating":4,"reviewCount":3,
                     "requestedSlotType":"POPULAR","relaxationLevel":0,"slotType":"POPULAR","ingredients":[{"semanticId":"egg","name":"달걀"}]}}
                    """.formatted(i==1 ? "CURRENT" : "NEXT", i, i+1));
        }
        expose(1);
    }

    private void expose(int i) {
        db.update("""
                UPDATE preference.swipe_slot SET exposed_at=now(),slot_state='EXPOSED',
                  delivery_context=delivery_context||jsonb_build_object('firstExposure',?::jsonb,'countedExposureId',slot_no::text)
                 WHERE session_id=? AND slot_no=?
                """,repository.exposureEvidence(user+i, "v1").orElseThrow().toString(), user, i);
    }

    private ObjectNode command(int revision, int slot) {
        var body = json.createObjectNode().put("commandId",UUID.randomUUID().toString()).put("sessionId",user)
                .put("scopeGeneration","0").put("epoch","0").put("expectedAuthorityRevision",String.valueOf(revision));
        if (slot > 0) body.put("cardToken","t"+slot).put("productId",user+slot);
        return body;
    }

    private MockHttpServletRequestBuilder request(String path, ObjectNode body) {
        return post("/api/v1/home"+path).header("X-User-Id",user).contentType(MediaType.APPLICATION_JSON).content(body.toString());
    }

    private JsonNode send(String path, ObjectNode body, int code) throws Exception {
        var response = mvc.perform(request(path,body)).andExpect(status().is(code)).andReturn().getResponse();
        return json.readTree(response.getContentAsByteArray()).path(code>=400 ? "error" : "data");
    }

    private String scalar(String sql) {
        return db.queryForObject(sql,String.class,user);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void resetAfterRealSwipeClearsPendingSafetyAndFencesOldCommand(boolean staged) throws Exception {
        db.update("UPDATE preference.user_preference SET confirmed_like_count=0 WHERE user_id=?",user);
        var first = command(0,1).put("direction","RIGHT");
        send(SWIPE,first,200);
        expose(2);
        var feedback = command(1,2).put("reason","CANNOT_EAT");
        if (staged) feedback.putArray("semanticIds").add("egg");
        var result = send(FEEDBACK,feedback,202);
        assertThat(result.hasNonNull("safetyActionId")).isEqualTo(staged);
        String through = staged ? "0" : "1";
        assertThat(scalar("SELECT confirmed_like_count FROM preference.user_preference WHERE user_id=?")).isEqualTo(through);
        mvc.perform(post("/api/v1/preferences/me/reset").header("X-User-Id",user)
                .contentType(MediaType.APPLICATION_JSON).content(json.createObjectNode()
                        .put("commandId",UUID.randomUUID().toString()).put("expectedEpoch","0").toString()))
                .andExpect(status().isOk());
        assertThat(send(SWIPE,first,409).path("code").asString()).isEqualTo("STALE_EPOCH");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> activity.rebuild(user,0))
                .isInstanceOf(IllegalStateException.class);
        activity.rebuild(user,1);
        assertThat(scalar("SELECT count(*) FROM preference.general_activity_day WHERE user_id=?")).isEqualTo("0");
        for (String table : List.of("user_constraint","swipe_action","swipe_session","product_day_contribution",
                "recommendation_snapshot","preference_change_journal")) {
            assertThat(scalar("SELECT count(*) FROM preference." + table + " WHERE user_id=?")).isEqualTo("0");
        }
        assertThat(scalar("SELECT count(*) FROM preference.swipe_slot WHERE session_id=?")).isEqualTo("0");
        assertThat(scalar("SELECT payload->>'cannotEatSemanticIds' FROM preference.outbox_event WHERE aggregate_id=?"))
                .isEqualTo("[]");
        assertThat(scalar("SELECT constraint_version FROM preference.user_preference WHERE user_id=?")).isEqualTo("2");
        assertThat(scalar("SELECT count(*) FROM preference.command_receipt WHERE user_id=? AND response_payload->'body' IS NOT NULL"))
                .isEqualTo("0");
        var response = mvc.perform(get("/internal/v1/preferences/users/{user}/combination-context",user)
                .header("X-Internal-Key","test-only")).andExpect(status().isOk()).andReturn().getResponse();
        var context = json.readTree(response.getContentAsByteArray());
        assertThat(context.at("/versions/throughEventOrd").asString()).isEqualTo(through);
        assertThat(context.at("/generalPreference/status").asString()).isEqualTo("EMPTY");
        assertThat(context.at("/safety/pendingExclusions").size()).isZero();
    }

    @Test
    void addingWishAfterTwoConfirmedLikesPreservesTheirFullWeight() throws Exception {
        send(SWIPE,command(0,1).put("direction","RIGHT"),200);
        expose(2);
        send(SWIPE,command(1,2).put("direction","UP"),200);
        db.update("""
                INSERT INTO preference.swipe_action(action_id,user_id,session_id,command_id,product_id,preference_epoch,
                  event_ord,action_type,status,occurred_at,activity_date,committed_at,frozen_attribute_ids,
                  dictionary_version,catalog_version,scoring_policy_version,applied_weight,payload)
                SELECT ?,user_id,session_id,?,product_id,preference_epoch,2,action_type,status,occurred_at,activity_date,
                  committed_at,frozen_attribute_ids,dictionary_version,catalog_version,scoring_policy_version,applied_weight,payload
                FROM preference.swipe_action WHERE user_id=? AND status='CONFIRMED'
                """,UUID.randomUUID().toString(),UUID.randomUUID().toString(),user);
        mvc.perform(put("/api/v1/wishes/"+user+"1").header("X-User-Id",user).header("Preference-Epoch","0")
                .header("Idempotency-Key",UUID.randomUUID())).andExpect(status().isOk());
        assertThat(scalar("SELECT effective_positive_signal::float8 FROM preference.product_day_contribution WHERE user_id=?"))
                .isEqualTo("2");
    }

    @Test
    void wishWhilePendingDoesNotMoveCardOrUnlockAndOnlyAddsTheDifference() throws Exception {
        send(SWIPE,command(0,1).put("direction","RIGHT"),200);
        String path = "/api/v1/wishes/"+user+"1";
        var response = mvc.perform(put(path).header("X-User-Id",user).header("Preference-Epoch","0")
                .header("Idempotency-Key",UUID.randomUUID())).andExpect(status().isOk()).andReturn().getResponse();
        var wish = json.readTree(response.getContentAsByteArray()).path("data");
        assertThat(scalar("SELECT confirmed_like_count FROM preference.user_preference WHERE user_id=?")).isEqualTo("9");
        assertThat(scalar("SELECT status FROM preference.swipe_action WHERE user_id=?")).isEqualTo("PENDING");
        assertThat(scalar("SELECT like_signal::int FROM preference.product_day_contribution WHERE user_id=?")).isEqualTo("0");
        expose(2);
        send(SWIPE,command(wish.path("authorityRevision").asInt(),2).put("direction","UP"),200);
        String score = "SELECT effective_positive_signal::float8 FROM preference.product_day_contribution WHERE user_id=?";
        assertThat(scalar(score)).isEqualTo("1.5");
        assertThat(scalar("SELECT allocation_evidence->>'wishExtra' FROM preference.product_day_contribution WHERE user_id=?"))
                .isEqualTo("0.50000000");
        // 다음 날 해제를 재현한다. 당시 상품과 속성은 이미 변경될 수 있다.
        for (String table : List.of("wishlist_event","swipe_action","product_day_contribution")) {
            db.update("UPDATE preference."+table+" SET activity_date=activity_date-1 WHERE user_id=?",user);
        }
        db.update("UPDATE preference.product_snapshot SET deleted_at=now() WHERE product_id=?",user+"1");
        mvc.perform(delete(path).header("X-User-Id",user).header("Preference-Epoch","0")
                .header("Idempotency-Key",UUID.randomUUID()).header("If-Match",wish.path("wishTag").asString()))
                .andExpect(status().isOk());
        assertThat(scalar(score)).isEqualTo("1");
        assertThat(scalar("SELECT confirmed_like_count FROM preference.user_preference WHERE user_id=?")).isEqualTo("10");
    }

    @Test
    void confirmOnlyOnceAndReplayAfterMoving() throws Exception {
        var first = command(0,1).put("direction","RIGHT").put("slotType","EXPLORE");
        var a = send(SWIPE,first,200);
        assertThat(a.at("/unlock/likeCount").asInt()).isEqualTo(9);
        assertThat(scalar("SELECT payload->>'slotType' FROM preference.swipe_action WHERE user_id=?")).isEqualTo("POPULAR");
        assertThat(send(SWIPE,command(1,2).put("direction","LEFT"),409).path("code").asString()).isEqualTo("EXPOSURE_REQUIRED");
        expose(2);
        var b = send(SWIPE,command(1,2).put("direction","UP"),200);
        assertThat(b.path("confirmedActionId")).isEqualTo(a.path("pendingActionId"));
        assertThat(b.at("/unlock/unlockedNow").asBoolean()).isTrue();
        assertThat(send(SWIPE,first,200)).isEqualTo(a);
        send(SWIPE,first.put("direction","LEFT"),422);
        assertThat(scalar("SELECT next_event_ord FROM preference.user_preference WHERE user_id=?")).isEqualTo("2");
    }

    @Test
    void undoRestoresAndResumesWithoutCountingAgain() throws Exception {
        var a = send(SWIPE,command(0,1).put("direction","LEFT"),200);
        expose(2);
        var undo = command(1,0).put("cardToken","t2").put("pendingActionId",a.path("pendingActionId").asString());
        var restored = send(UNDO,undo,200);
        String token = restored.at("/restoredCard/cardToken").asString();
        assertThat(token).isNotEqualTo("t1");
        assertThat(send(UNDO,undo,200)).isEqualTo(restored);
        send(UNDO,command(2,0).put("cardToken",token).put("pendingActionId",undo.path("pendingActionId").asString()),409);
        send(SWIPE,command(2,1).put("direction","UP").put("cardToken",token),200);
        assertThat(scalar("SELECT count(exposed_at) FROM preference.swipe_slot WHERE session_id=?")).isEqualTo("2");
        assertThat(scalar("SELECT count(*) FROM preference.swipe_action WHERE user_id=? AND status='CANCELLED'")).isEqualTo("1");
    }

    @Test
    void stagedSafetyKeepsPendingUntilAdvance() throws Exception {
        var a = send(SWIPE,command(0,1).put("direction","RIGHT"),200);
        expose(2);
        db.update("UPDATE preference.swipe_slot SET slot_state='PREPARING' WHERE session_id=? AND slot_no=3",user);
        var feedback = command(1,2).put("reason","CANNOT_EAT");
        var b = send(FEEDBACK,feedback,202);
        assertThat(b.path("actionStatus").asString()).isEqualTo("STAGED_SAFETY");
        assertThat(scalar("SELECT status FROM preference.swipe_action WHERE user_id=? AND action_type='LIKE'")).isEqualTo("PENDING");
        assertThat(scalar("SELECT target_id FROM preference.user_constraint WHERE user_id=?")).isEqualTo(user+"2");
        send(SWIPE,command(2,2).put("direction","UP"),409);
        var advance = command(2,0).put("safetyActionId",b.path("safetyActionId").asString());
        send(ADVANCE,advance,503);
        db.update("UPDATE preference.swipe_slot SET slot_state='FROZEN' WHERE session_id=? AND slot_no=3",user);
        var done = send(ADVANCE,advance,200);
        assertThat(done.path("pendingActionId")).isEqualTo(b.path("safetyActionId"));
        assertThat(done.path("confirmedActionId")).isEqualTo(a.path("pendingActionId"));
        assertThat(send(ADVANCE,advance,200)).isEqualTo(done);
        assertThat(send(FEEDBACK,feedback,202)).isEqualTo(b);
        assertThat(scalar("SELECT count(*) FROM preference.swipe_action WHERE user_id=?")).isEqualTo("2");
    }

    @Test
    void ingredientSafetyInvalidatesPreparedCardsAndRejectsUnknownIds() throws Exception {
        var body = command(0,1).put("reason","CANNOT_EAT");
        body.putArray("semanticIds").add("missing");
        send(FEEDBACK,body,400);
        body.putArray("semanticIds").add("egg");
        var result = send(FEEDBACK,body,202);
        assertThat(result.path("invalidatedProductIds").size()).isEqualTo(2);
        assertThat(scalar("SELECT count(*) FROM preference.user_constraint WHERE user_id=?")).isEqualTo("1");
        assertThat(scalar("SELECT count(*) FROM preference.swipe_action WHERE user_id=?")).isEqualTo("1");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void missingPriceClassification(boolean legacy) throws Exception {
        db.update("UPDATE preference.user_preference SET confirmed_like_count=0 WHERE user_id=?",user);
        if (legacy) {
            db.update("""
                    UPDATE preference.swipe_slot SET delivery_context=jsonb_set(delivery_context,'{firstExposure}','{}')
                    WHERE session_id=? AND slot_no=1
                    """,user);
            changeProduct(1,"version");
        } else {
            db.update("UPDATE preference.product_snapshot SET department='food' WHERE product_id=?",user+"1");
            expose(1);
        }
        var error = send(FEEDBACK,command(0,1).put("reason","TOO_EXPENSIVE"),409);
        assertThat(error.path("code").asString()).isEqualTo("STALE_EXPOSURE");
        assertThat(scalar("SELECT count(*) FROM preference.swipe_action WHERE user_id=?")).isEqualTo("0");
        assertThat(scalar("SELECT authority_revision FROM preference.user_preference WHERE user_id=?")).isEqualTo("0");
        // 가격 이외의 피드백은 같은 카드에서 계속 사용할 수 있다.
        send(FEEDBACK,command(0,1).put("reason","JUST_DISLIKE"),202);
    }

    private void classifiedProduct() {
        db.update("""
                UPDATE preference.product_snapshot SET department='food',
                    source_payload=jsonb_set(source_payload,'{recommendationV2,productTypeId}','"snack"')
                WHERE product_id=?
                """,user+"1");
    }

    @ParameterizedTest
    @ValueSource(strings = {"current","legacySnapshot","legacyCard"})
    void priceFeedbackReachesContextWithOriginalClassification(String source) throws Exception {
        db.update("UPDATE preference.user_preference SET confirmed_like_count=0 WHERE user_id=?",user);
        classifiedProduct();
        if (source.equals("current")) {
            expose(1);
        } else {
            db.update("""
                    UPDATE preference.swipe_slot SET delivery_context=jsonb_set(delivery_context,'{firstExposure}','{}')
                    WHERE session_id=? AND slot_no=1
                    """,user);
            if (source.equals("legacyCard")) {
                changeProduct(1,"version");
                db.update("""
                        UPDATE preference.swipe_slot SET delivery_context=jsonb_set(delivery_context,'{card}',
                            (delivery_context->'card') || '{"departmentId":"old","productTypeId":"001","discountPrice":900}')
                        WHERE session_id=? AND slot_no=1
                        """,user);
            }
        }
        send(FEEDBACK,command(0,1).put("reason","TOO_EXPENSIVE"),202);
        expose(2);
        send(SWIPE,command(1,2).put("direction","UP"),200);
        assertThat(scalar("SELECT status FROM preference.swipe_action WHERE user_id=? AND action_type='PRICE_DISLIKE'"))
                .isEqualTo("CONFIRMED");
        var response = mvc.perform(get("/internal/v1/preferences/users/{user}/combination-context",user)
                .header("X-Internal-Key","test-only")).andExpect(status().isOk()).andReturn().getResponse();
        var group = json.readTree(response.getContentAsByteArray()).at("/pricePreference/groups/0");
        boolean old = source.equals("legacyCard");
        assertThat(group.path("departmentId").asString()).isEqualTo(old ? "old" : "food");
        assertThat(group.path("productTypeId").asString()).isEqualTo(old ? "001" : "snack");
        assertThat(group.at("/observations/0/priceKrw").asString()).isEqualTo(old ? "900" : "1200");
    }

    @Test
    void buttonSourcesCannotBeUndoneAndUseSeparateChannels() throws Exception {
        classifiedProduct();
        expose(1);
        var a = send(FEEDBACK,command(0,1).put("reason","TOO_EXPENSIVE"),202);
        expose(2);
        var undo = command(1,0).put("cardToken","t2").put("pendingActionId",a.path("pendingActionId").asString());
        assertThat(send(UNDO,undo,409).path("code").asString()).isEqualTo("NOT_UNDOABLE");
        send(FEEDBACK,command(1,2).put("reason","JUST_DISLIKE"),202);
        assertThat(scalar("SELECT action_type FROM preference.swipe_action WHERE user_id=? AND status='CONFIRMED'"))
                .isEqualTo("PRICE_DISLIKE");
        assertThat(scalar("SELECT action_type FROM preference.swipe_action WHERE user_id=? AND status='PENDING'"))
                .isEqualTo("GENERAL_MODAL");
        assertThat(scalar("SELECT confirmed_like_count FROM preference.user_preference WHERE user_id=?")).isEqualTo("9");
    }

    @Test
    void immediateSafetyAndOutboxShareCommittedRevision() throws Exception {
        var result = send(FEEDBACK,command(0,1).put("reason","CANNOT_EAT"),202);
        assertThat(result.path("pendingActionId").asString()).isNotBlank();
        assertThat(scalar("SELECT aggregate_revision FROM preference.outbox_event WHERE aggregate_id=?")).isEqualTo("1");
        assertThat(scalar("SELECT status FROM preference.swipe_action WHERE user_id=?")).isEqualTo("PENDING");
    }

    @Test
    void rejectedInputsLeaveNoState() throws Exception {
        var body = command(0,1).put("direction","RIGHT");
        send(SWIPE,body.deepCopy().put("scopeGeneration",0),400);
        send(SWIPE,body.deepCopy().put("epoch","1"),409);
        send(SWIPE,body.deepCopy().put("sessionId","other"),409);
        send(SWIPE,body.deepCopy().put("cardToken","t2"),409);
        send(SWIPE,body.deepCopy().put("inputSource","GESTURE"),400);
        var invalid = command(0,1).put("reason","JUST_DISLIKE");
        invalid.putArray("semanticIds").add("egg");
        send(FEEDBACK,invalid,400);
        db.update("UPDATE preference.swipe_slot SET slot_state='PREPARING' WHERE session_id=? AND slot_no=2",user);
        assertThat(send(SWIPE,body,503).path("code").asString()).isEqualTo("CARD_NOT_READY");
        db.update("UPDATE preference.swipe_session SET navigation_state=navigation_state||'{\"exhausted\":true}' WHERE user_id=?",user);
        assertThat(send(SWIPE,body,409).path("code").asString()).isEqualTo("NO_NEXT_CARD");
        assertThat(scalar("SELECT count(*) FROM preference.command_receipt WHERE user_id=?")).isEqualTo("0");
    }

    @Test
    void failedFinalWriteRollsBackMovementSafetyAndReceipt() throws Exception {
        var body = command(0,1).put("reason","CANNOT_EAT");
        db.execute("ALTER TABLE preference.outbox_event ADD CONSTRAINT fail_swipe CHECK (aggregate_id <> '"+user+"')");
        try {
            send(FEEDBACK,body,500);
            assertThat(scalar("SELECT count(*) FROM preference.swipe_action WHERE user_id=?")).isEqualTo("0");
            assertThat(scalar("SELECT count(*) FROM preference.user_constraint WHERE user_id=?")).isEqualTo("0");
            assertThat(scalar("SELECT count(*) FROM preference.command_receipt WHERE user_id=?")).isEqualTo("0");
            assertThat(scalar("SELECT navigation_state->>'currentSlotNo' FROM preference.swipe_session WHERE user_id=?"))
                    .isEqualTo("1");
        } finally {
            db.execute("ALTER TABLE preference.outbox_event DROP CONSTRAINT fail_swipe");
        }
        send(FEEDBACK,body,202);
    }

    @Test
    void unsafeRestoreDoesNotCancelAndOldEpochCannotReplay() throws Exception {
        var body = command(0,1).put("direction","UP");
        var a = send(SWIPE,body,200);
        expose(2);
        db.update("UPDATE preference.product_snapshot SET is_sold_out=true WHERE product_id=?",user+"1");
        var undo = command(1,0).put("cardToken","t2").put("pendingActionId",a.path("pendingActionId").asString());
        assertThat(send(UNDO,undo,409).path("code").asString()).isEqualTo("RESTORE_NOT_ALLOWED");
        assertThat(scalar("SELECT status FROM preference.swipe_action WHERE user_id=?")).isEqualTo("PENDING");
        db.update("UPDATE preference.user_preference SET preference_epoch=1 WHERE user_id=?",user);
        assertThat(send(SWIPE,body,409).path("code").asString()).isEqualTo("STALE_EPOCH");
    }

    private void changeProduct(int slot, String change) {
        String product = user + slot;
        switch (change) {
            case "soldOut" -> db.update("UPDATE preference.product_snapshot SET is_sold_out=true WHERE product_id=?", product);
            case "disabled" -> db.update("UPDATE preference.product_snapshot SET recommendable=false WHERE product_id=?", product);
            case "version" -> db.update("""
                    UPDATE preference.product_snapshot SET catalog_version='v2',price_krw=9000,
                           source_payload=jsonb_set(jsonb_set(source_payload,'{recommendationV2,catalogVersion}','"v2"'),
                                                   '{recommendationV2,ingredientIds}','["milk"]')
                     WHERE product_id=?
                    """, product);
            default -> throw new IllegalArgumentException(change);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"soldOut", "disabled", "version"})
    void ingredientExclusionUsesFirstExposure(String change) throws Exception {
        changeProduct(1, change);
        var body = command(0,1).put("reason","CANNOT_EAT");
        body.putArray("semanticIds").add("milk");
        send(FEEDBACK,body,400);
        body.putArray("semanticIds").add("egg");
        var staged = send(FEEDBACK,body,202);
        assertThat(staged.path("actionStatus").asString()).isEqualTo("STAGED_SAFETY");
        assertThat(send(FEEDBACK,body,202)).isEqualTo(staged);
        assertThat(scalar("SELECT target_id FROM preference.user_constraint WHERE user_id=?")).isEqualTo("egg");
        assertThat(scalar("SELECT source_action_id FROM preference.user_constraint WHERE user_id=?"))
                .isEqualTo(staged.path("safetyActionId").asString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"soldOut", "disabled", "version"})
    void productExclusionStillAdvancesToEligibleNext(String change) throws Exception {
        changeProduct(1, change);
        var result = send(FEEDBACK,command(0,1).put("reason","CANNOT_EAT"),202);
        assertThat(result.hasNonNull("pendingActionId")).isTrue();
        assertThat(scalar("SELECT target_id FROM preference.user_constraint WHERE user_id=?")).isEqualTo(user+"1");
    }

    @ParameterizedTest
    @ValueSource(strings = {"soldOut", "disabled", "version"})
    void actionRetainsOriginalPriceAndCatalog(String change) throws Exception {
        changeProduct(1, change);
        send(SWIPE,command(0,1).put("direction","UP"),200);
        assertThat(scalar("SELECT catalog_version FROM preference.swipe_action WHERE user_id=?")).isEqualTo("v1");
        assertThat(scalar("SELECT price_krw::int FROM preference.swipe_action WHERE user_id=?")).isEqualTo("1200");
        expose(2);
        changeProduct(2, change);
        send(FEEDBACK,command(1,2).put("reason","JUST_DISLIKE"),202);
        assertThat(scalar("SELECT status FROM preference.swipe_action WHERE user_id=? AND action_type='SKIP'"))
                .isEqualTo("CONFIRMED");
    }

    @ParameterizedTest
    @ValueSource(strings = {"soldOut", "disabled", "version"})
    void undoChecksDestinationAndDoesNotResumeUnavailableCard(String change) throws Exception {
        var a = send(SWIPE,command(0,1).put("direction","UP"),200);
        expose(2);
        changeProduct(2, change);
        var undo = command(1,0).put("cardToken","t2").put("pendingActionId",a.path("pendingActionId").asString());
        var restored = send(UNDO,undo,200);
        var retry = command(2,1).put("direction","UP").put("cardToken",restored.at("/restoredCard/cardToken").asString());
        assertThat(send(SWIPE,retry,503).path("code").asString()).isEqualTo("CARD_NOT_READY");
    }

    @Test
    void earlierSlotWithOnlyDeliveredCardStillAcceptsDisplayedIngredient() throws Exception {
        db.update("""
                UPDATE preference.swipe_slot SET delivery_context=jsonb_set(delivery_context,'{firstExposure}','{}')
                 WHERE session_id=? AND slot_no=1
                """, user);
        changeProduct(1, "version");
        var body = command(0,1).put("reason","CANNOT_EAT");
        body.putArray("semanticIds").add("milk");
        send(FEEDBACK,body,400);
        body.putArray("semanticIds").add("egg");
        send(FEEDBACK,body,202);
        assertThat(scalar("SELECT target_id FROM preference.user_constraint WHERE user_id=?")).isEqualTo("egg");
    }

    @Test
    void unavailableNextKeepsPendingOnCurrentCard() throws Exception {
        var a = send(SWIPE,command(0,1).put("direction","RIGHT"),200);
        expose(2);
        changeProduct(2, "soldOut");
        changeProduct(3, "disabled");
        send(FEEDBACK,command(1,2).put("reason","JUST_DISLIKE"),503);
        var staged = send(FEEDBACK,command(1,2).put("reason","CANNOT_EAT"),202);
        assertThat(staged.path("actionStatus").asString()).isEqualTo("STAGED_SAFETY");
        assertThat(scalar("SELECT action_id FROM preference.swipe_action WHERE user_id=? AND status='PENDING'"))
                .isEqualTo(a.path("pendingActionId").asString());
    }

    @Test
    void replicaReplacedKeepsSafetyButRejectsStaleNext() throws Exception {
        db.update("UPDATE preference.catalog_replica_state SET catalog_version='v2',dictionary_version='d2'");
        try {
            send(SWIPE,command(0,1).put("direction","UP"),503);
            var body = command(0,1).put("reason","CANNOT_EAT");
            body.putArray("semanticIds").add("egg");
            assertThat(send(FEEDBACK,body,202).path("actionStatus").asString()).isEqualTo("STAGED_SAFETY");
            assertThat(scalar("SELECT dictionary_version FROM preference.swipe_action WHERE user_id=?")).isEqualTo("d1");
            assertThat(scalar("SELECT target_id FROM preference.user_constraint WHERE user_id=?")).isEqualTo("egg");
        } finally {
            db.update("UPDATE preference.catalog_replica_state SET catalog_version='v1',dictionary_version='d1'");
        }
    }

    @Test
    void competingCommandsSerialize() throws Exception {
        var barrier = new CyclicBarrier(2);
        var pool = Executors.newFixedThreadPool(2);
        try {
            Callable<Integer> task = () -> {
                var body = command(0,1).put("direction","LEFT");
                barrier.await(5,TimeUnit.SECONDS);
                return mvc.perform(request(SWIPE,body)).andReturn().getResponse().getStatus();
            };
            var one = pool.submit(task);
            var two = pool.submit(task);
            assertThat(java.util.List.of(one.get(10,TimeUnit.SECONDS),two.get(10,TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(200,409);
            assertThat(scalar("SELECT count(*) FROM preference.command_receipt WHERE user_id=?")).isEqualTo("1");
        } finally {
            pool.shutdownNow();
        }
    }

    @MockitoBean HomeSupply supply;
    @MockitoBean HomeCartCounts cart;
    private static final String SCOPE = "/sessions/current/scope";

    private ObjectNode fresh() {
        return json.createObjectNode().put("commandId",UUID.randomUUID().toString());
    }

    private JsonNode home(String path, ObjectNode body, int statusCode) throws Exception {
        String url = "/api/v1/home"+path;
        var request = body==null ? get(url) : put(url).contentType(MediaType.APPLICATION_JSON).content(body.toString());
        var response = mvc.perform(request.header("X-User-Id",user)).andExpect(status().is(statusCode))
                .andReturn().getResponse();
        return json.readTree(response.getContentAsByteArray()).path(statusCode>=400 ? "error" : "data");
    }

    private ObjectNode card(int n) {
        var card = json.createObjectNode().put("productId",user+n).put("name","food").put("price",1200)
                .put("slotType","POPULAR").put("requestedSlotType","POPULAR").put("relaxationLevel",0)
                .put("soldOut",false).put("reasonAvailable",false).put("rating",4).put("reviewCount",3);
        card.putArray("ingredients").addObject().put("semanticId","egg").put("name","달걀");
        card.putArray("imageUrls").add("food.jpg");
        return card;
    }

    private void supply(long version, ObjectNode... cards) {
        when(supply.load(any())).thenReturn(Optional.of(new HomeSupply.Batch(version,"v1","5.11",
                List.of(cards),null,cards.length==0)));
    }

    @Test
    void cardCursorDoesNotMoveCurrentAndOnlyProvenEmptyBatchExhausts() throws Exception {
        supply(7,card(1),card(2));
        var opened = home(SCOPE,fresh().put("mode","POPULAR"),200);
        String path = "/cards?sessionId="+opened.get("sessionId").asString()
                +"&scopeGeneration="+opened.get("scopeGeneration").asString();
        var first = home(path+"&size=1",null,200);
        assertThat(first.at("/cards/0")).isEqualTo(opened.at("/cards/0"));
        var next = home(path+"&cursor="+first.get("nextCursor").asString(),null,200);
        assertThat(next.at("/cards/0")).isEqualTo(opened.at("/cards/1"));
        String after = path+"&cursor="+next.get("nextCursor").asString();
        when(supply.load(any())).thenReturn(Optional.empty());
        home(after,null,503);
        assertThat(home(path,null,200).get("cards")).isEqualTo(opened.get("cards"));
        supply(7,card(3));
        var page = home(after,null,200);
        assertThat(page.at("/cards/0/productId").asString()).isEqualTo(user+"3");
        assertThat(home(after,null,200)).isEqualTo(page);
        assertThat(home(path,null,200).at("/cards/0")).isEqualTo(opened.at("/cards/0"));
        supply(7);
        var end = home(path+"&cursor="+page.get("nextCursor").asString(),null,200);
        assertThat(end.path("exhausted").asBoolean()).isTrue();
        assertThat(end.get("cards").size()).isZero();
        assertThat(home(path,null,200).path("exhausted").asBoolean()).isFalse();
        home(path+"&cursor=unknown",null,409);
        home(path+"&size=0",null,400);
        home(path+"&size=2&size=3",null,400);
        home(path+"&other=1",null,400);
        home("/cards?sessionId=wrong&scopeGeneration=0",null,409);
    }

    @Test
    void stagedRecoveryHidesExcludedSourceAndLinksOnlySafeReplacement() throws Exception {
        send(SWIPE,command(0,1).put("direction","RIGHT"),200);
        expose(2);
        db.update("UPDATE preference.swipe_slot SET slot_state='INVALIDATED' WHERE session_id=? AND slot_no=3",user);
        var staged = send(FEEDBACK,command(1,2).put("reason","CANNOT_EAT"),202);
        String path = "/cards?sessionId="+user+"&scopeGeneration=0";
        var waiting = home(path,null,200);
        assertThat(waiting.at("/stagedSafety/safetyActionId")).isEqualTo(staged.get("safetyActionId"));
        assertThat(waiting.path("cards").size()).isZero();
        assertThat(waiting.path("authorityRevision").asString()).isEqualTo("2");
        assertThat(waiting.path("pendingActionId").isString()).isTrue();
        supply(9,card(3));
        assertThat(home(path,null,200).path("cards").size()).isZero();
        send(ADVANCE,command(2,0).put("safetyActionId",staged.get("safetyActionId").asString()),200);
        assertThat(home(path,null,200).at("/cards/0/productId").asString()).isEqualTo(user+"3");
    }

    @Test
    void homeSupplyFailureAndLockedModeDoNotReplaceSession() throws Exception {
        var create = fresh().put("mode","POPULAR");
        assertThat(home(SCOPE,create,503).path("code").asString()).isEqualTo("CARDS_NOT_READY");
        home(SCOPE,fresh().put("mode","PERSONAL"),403);
        home(SCOPE,fresh().put("mode","PERSONAL").put("categoryId","veg"),400);
        home(SCOPE,command(0,0).put("mode","POPULAR").put("epoch","1"),409);
        home(SCOPE,command(1,0).put("mode","POPULAR"),409);
        supply(7,card(1).putNull("name"));
        home(SCOPE,create,503);
        assertThat(scalar("SELECT status FROM preference.swipe_session WHERE user_id=?")).isEqualTo("ACTIVE");
        supply(7,card(1),card(2));
        var result = home(SCOPE,create,200);
        assertThat(result.path("cards").size()).isEqualTo(2);
        assertThat(home(SCOPE,create,200)).isEqualTo(result);
        home(SCOPE,create.put("view","LIST"),422);
        assertThat(scalar("SELECT count(*) FROM preference.swipe_session WHERE status='ACTIVE' AND user_id=?")).isEqualTo("1");
    }

    @Test
    void homeListingAndReturnPreservePendingUntilRealChange() throws Exception {
        var pending = send(SWIPE,command(0,1).put("direction","RIGHT"),200).path("pendingActionId");
        var list = home(SCOPE,command(1,0).put("mode","POPULAR").put("view","LIST"),200);
        assertThat(list.path("pendingActionId")).isEqualTo(pending);
        String path = "/products?sessionId="+user+"&scopeGeneration=0&epoch=0&snapshotVersion=0&anchorProductId="+user+"2";
        home(path,null,503);
        supply(0,card(1));
        home(path,null,409);
        supply(0,card(2),card(3));
        assertThat(home(path,null,200).at("/items/0/productId").asString()).isEqualTo(user+"2");
        home(path+"&restart=true",null,400);
        home(SCOPE,command(2,0).put("mode","POPULAR"),400);
        var back = home(SCOPE,command(2,0).put("mode","POPULAR").put("anchorProductId",user+"2")
                .put("snapshotVersion","0"),200);
        assertThat(back.path("pendingActionId")).isEqualTo(pending);
        assertThat(scalar("SELECT count(exposed_at) FROM preference.swipe_slot WHERE session_id=?")).isEqualTo("1");
        var change = command(3,0).put("mode","POPULAR").put("categoryId","veg");
        when(supply.load(any())).thenReturn(Optional.empty());
        home(SCOPE,change,503);
        assertThat(scalar("SELECT status FROM preference.swipe_action WHERE user_id=?")).isEqualTo("PENDING");
        supply(1,card(3));
        var changed = home(SCOPE,change,200);
        assertThat(changed.path("confirmedActionId")).isEqualTo(pending);
        assertThat(scalar("""
                SELECT payload->>'confirmedActionId' FROM preference.preference_change_journal
                WHERE user_id=? AND change_ord=4
                """)).isEqualTo(pending.asString());
        String bucket = scalar("SELECT bucket_payload FROM preference.general_activity_day WHERE user_id=?");
        assertThat(json.readTree(bucket).path("likeCount").asString()).isEqualTo("1");
        // 영수증과 집계 사본도 사라진 구형 SCOPE를 확정 원본에서 복구한다.
        db.update("DELETE FROM preference.preference_checkpoint WHERE user_id=?",user);
        db.update("DELETE FROM preference.general_activity_day WHERE user_id=?",user);
        db.update("DELETE FROM preference.command_receipt WHERE user_id=?",user);
        db.update("""
                UPDATE preference.preference_change_journal SET payload=payload-'confirmedActionId'
                WHERE user_id=? AND change_type='SCOPE'
                """,user);
        activity.rebuild(user,0);
        assertThat(scalar("SELECT bucket_payload FROM preference.general_activity_day WHERE user_id=?")).isEqualTo(bucket);
        assertThat(changed.at("/unlock/unlockedNow").asBoolean()).isTrue();
        assertThat(home("/unlock-status",null,200).path("likeCount").asInt()).isEqualTo(10);
        assertThat(scalar("SELECT count(*) FROM preference.user_guide_history WHERE user_id=?")).isEqualTo("3");
    }

    @Test
    void homeStagedRecoveryDoesNotShowExcludedCard() throws Exception {
        db.update("UPDATE preference.swipe_slot SET slot_state='PREPARING' WHERE session_id=? AND slot_no=2",user);
        var staged = send(FEEDBACK,command(0,1).put("reason","CANNOT_EAT"),202);
        assertThat(home(SCOPE,fresh().put("mode","POPULAR"),409).path("code").asString()).isEqualTo("SAFETY_ADVANCE_REQUIRED");
        home(SCOPE,command(1,0).put("mode","POPULAR").put("categoryId","other"),409);
        var resumed = home(SCOPE,command(1,0).put("mode","POPULAR"),200);
        assertThat(resumed.at("/stagedSafety/safetyActionId")).isEqualTo(staged.path("safetyActionId"));
        assertThat(resumed.path("cards").isEmpty()).isTrue();
    }

    @Test
    void homePersonalExposureIsCountedOnceAndSummaryNeedsExhaustion() throws Exception {
        db.update("UPDATE preference.user_preference SET personalization_unlocked=true,confirmed_like_count=10 WHERE user_id=?",user);
        supply(5,card(2).put("slotType","PERSONAL"),card(3).put("slotType","EXPLORE"));
        var session = home(SCOPE,command(0,0).put("mode","PERSONAL"),200);
        var event = fresh().put("sessionId",user).put("scopeGeneration","1").put("epoch","0")
                .put("clientVisibleAt","2026-12-20T00:00:00Z").put("cardToken",session.at("/cards/1/cardToken").asString());
        send("/impressions",event,409);
        event.put("cardToken",session.at("/cards/0/cardToken").asString());
        send("/impressions",event,200);
        send("/impressions",event,200);
        send("/impressions",event.put("commandId",UUID.randomUUID().toString()),200);
        send("/impressions",event.put("clientVisibleAt","2026-12-20T00:00:01Z"),422);
        assertThat(scalar("SELECT navigation_state->>'personalPosition' FROM preference.swipe_session WHERE user_id=?")).isEqualTo("1");
        assertThat(scalar("SELECT authority_revision FROM preference.user_preference WHERE user_id=?")).isEqualTo("1");
        home("/daily-summary",null,503);
        supply(6);
        var end = home(SCOPE,command(1,0).put("scopeGeneration","1").put("mode","PERSONAL").put("restart",true),200);
        assertThat(end.path("exhausted").asBoolean()).isTrue();
        var summary = home("/daily-summary",null,200);
        assertThat(summary.path("viewedCount").asInt()).isEqualTo(2);
        assertThat(summary.path("cartAddedCount").isNull()).isTrue();
        when(cart.since(any(),any())).thenReturn(Optional.of(new HomeCartCounts.Counts(0,2)));
        assertThat(home("/daily-summary",null,200).path("currentCartCount").asInt()).isEqualTo(2);
        when(cart.since(any(),any())).thenThrow(new HomeCartCounts.Unavailable());
        assertThat(home("/daily-summary",null,200).path("currentCartCount").isNull()).isTrue();
        db.update("UPDATE preference.user_preference SET constraint_version=1 WHERE user_id=?",user);
        home("/daily-summary",null,503);
    }

    @Test
    void homeTakeoverRevokesOldTokenAndConcurrentFirstDisplayCountsOnce() throws Exception {
        send(SWIPE,command(0,1).put("direction","RIGHT"),200);
        var takeover = home(SCOPE,command(1,0).put("mode","POPULAR").put("takeover",true),200);
        String token = takeover.at("/cards/0/cardToken").asString();
        assertThat(token).isNotEqualTo("t2");
        var event = fresh().put("sessionId",user).put("scopeGeneration","0").put("epoch","0")
                .put("clientVisibleAt","2026-12-20T00:00:00Z").put("cardToken","t2");
        send("/impressions",event,409);
        var barrier = new CyclicBarrier(2);
        var pool = Executors.newFixedThreadPool(2);
        try {
            Callable<Integer> display = () -> {
                var body = event.deepCopy().put("commandId",UUID.randomUUID().toString()).put("cardToken",token);
                barrier.await(5,TimeUnit.SECONDS);
                return mvc.perform(request("/impressions",body)).andReturn().getResponse().getStatus();
            };
            var a = pool.submit(display);
            var b = pool.submit(display);
            assertThat(List.of(a.get(10,TimeUnit.SECONDS),b.get(10,TimeUnit.SECONDS))).containsExactly(200,200);
        } finally {
            pool.shutdownNow();
        }
        assertThat(scalar("SELECT count(exposed_at) FROM preference.swipe_slot WHERE session_id=?")).isEqualTo("2");
        assertThat(scalar("SELECT navigation_state->>'personalPosition' FROM preference.swipe_session WHERE user_id=?")).isNull();
    }

    private String unlockWithOpenIntro(boolean shown) throws Exception {
        var first = home(SCOPE,command(0,0).put("mode","POPULAR"),200);
        String token = first.at("/guideClaims/0/claimToken").asString();
        if (shown) home("/guides/HOME_INTRO",fresh().put("claimToken",token).put("action","SHOWN"),200);
        send(SWIPE,command(1,1).put("direction","RIGHT"),200);
        expose(2);
        send(SWIPE,command(2,2).put("direction","UP"),200);
        return token;
    }

    @ParameterizedTest
    @ValueSource(booleans = {true,false})
    void homeGuideShownIntroDoesNotBlockUnlockAfterWriterChange(boolean takeover) throws Exception {
        String token = unlockWithOpenIntro(true);
        supply(7,card(1),card(2));
        var change = takeover ? command(3,0).put("takeover",true) : fresh();
        var result = home(SCOPE,change.put("mode","POPULAR"),200);
        assertThat(result.at("/guideClaims/0/guideCode").asString("")).isEqualTo("FIRST_UNLOCK_MODAL");
        assertThat(result.path("guideClaims").size()).isEqualTo(1);
        assertThat(home(SCOPE,change,200)).isEqualTo(result);
        var stale = home("/guides/HOME_INTRO",fresh().put("claimToken",token).put("action","COMPLETED"),409);
        assertThat(stale.path("code").asString()).isEqualTo("STALE_CLAIM");
        assertThat(scalar("""
                SELECT claim_token FROM preference.user_guide_history WHERE user_id=? AND guide_code='HOME_INTRO'
                  AND shown_at IS NOT NULL AND terminal_at IS NULL AND terminal_action IS NULL
                """)).isEqualTo(token);
        home("/unlock-status/modal-seen",fresh().put("claimToken",result.at("/guideClaims/0/claimToken").asString()),200);
    }

    @Test
    void homeGuideActiveIntroCanStillFinishBeforeUnlockModal() throws Exception {
        String token = unlockWithOpenIntro(true);
        var resume = home(SCOPE,command(3,0).put("mode","POPULAR"),200);
        assertThat(resume.path("guideClaims").isEmpty()).isTrue();
        home("/guides/HOME_INTRO",fresh().put("claimToken",token).put("action","COMPLETED"),200);
        var next = home(SCOPE,command(4,0).put("mode","POPULAR"),200);
        assertThat(next.at("/guideClaims/0/guideCode").asString()).isEqualTo("FIRST_UNLOCK_MODAL");
    }

    @Test
    void homeGuideUnacknowledgedIntroStaysReservedAfterTakeover() throws Exception {
        String token = unlockWithOpenIntro(false);
        var result = home(SCOPE,command(3,0).put("mode","POPULAR").put("takeover",true),200);
        assertThat(result.path("guideClaims").isEmpty()).isTrue();
        assertThat(scalar("""
                SELECT claim_token FROM preference.user_guide_history WHERE user_id=? AND guide_code='HOME_INTRO'
                  AND shown_at IS NULL AND terminal_at IS NULL
                """)).isEqualTo(token);
    }

    @Test
    void homeGuideClaimsRequireDisplayAndTerminalActionsMatchCode() throws Exception {
        var first = home(SCOPE,command(0,0).put("mode","POPULAR"),200);
        String token = first.at("/guideClaims/0/claimToken").asString();
        var guide = fresh().put("claimToken",token).put("action","COMPLETED");
        home("/guides/HOME_INTRO",guide,409);
        home("/guides/HOME_INTRO",guide.put("action","LATER"),400);
        home("/guides/HOME_INTRO",guide.put("action","SHOWN"),200);
        home("/guides/HOME_INTRO",guide,200);
        home("/guides/HOME_INTRO",fresh().put("claimToken",token).put("action","SKIPPED"),200);
        send(SWIPE,command(1,1).put("direction","RIGHT"),200);
        expose(2);
        send(SWIPE,command(2,2).put("direction","UP"),200);
        var modal = home(SCOPE,command(3,0).put("mode","POPULAR"),200);
        assertThat(modal.at("/guideClaims/0/guideCode").asString()).isEqualTo("FIRST_UNLOCK_MODAL");
        String claim = modal.at("/guideClaims/0/claimToken").asString();
        home("/unlock-status/modal-seen",fresh().put("claimToken",claim),200);
        home("/guides/FIRST_UNLOCK_MODAL",fresh().put("claimToken",claim).put("action","LATER"),200);
        assertThat(home("/unlock-status",null,200).path("firstUnlockModalPending").asBoolean()).isFalse();
        assertThat(home("/categories",null,200).at("/items/0/name").asString()).isEqualTo("전체");
    }
}
