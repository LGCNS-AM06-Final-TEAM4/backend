package com.yorijori.preference;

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
                    {"recommendationV2":{"productId":"%s","recommendable":true,"saleStatus":"ON_SALE",
                    "safetyInfoStatus":"COMPLETE","safetyMetadataVersion":"v1","allergenIds":[],"ingredientIds":["egg"]}}
                    """.formatted(product));
            db.update("""
                    INSERT INTO preference.swipe_slot(slot_no,session_id,product_id,snapshot_id,slot_state,delivery_context)
                    VALUES (?,?,?,?,'FROZEN',?::jsonb)
                    """, i,user,product,user, """
                    {"writerId":"w","assignmentGeneration":0,"policyVersion":"5.11","actualType":"POPULAR",
                     "frozenRole":"%s","gateEvidence":"READY","cardToken":"t%d","nextSlotNo":%d,
                     "card":{"name":"food","ingredients":[{"semanticId":"egg","name":"달걀"}]}}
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

    @Test
    void buttonSourcesCannotBeUndoneAndUseSeparateChannels() throws Exception {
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
                           source_payload=jsonb_set(source_payload,'{recommendationV2,ingredientIds}','["milk"]')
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
}
