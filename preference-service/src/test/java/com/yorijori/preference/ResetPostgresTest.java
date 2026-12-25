package com.yorijori.preference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(properties = {
        "INTERNAL_API_KEY=test-only", "spring.cloud.config.enabled=false", "eureka.client.enabled=false",
        "spring.datasource.password=test-only", "spring.data.redis.password=test-only",
        "management.health.redis.enabled=false", "preference.home.approved-dictionary=d1"
})
@AutoConfigureMockMvc
@Testcontainers(disabledWithoutDocker = true)
@Tag("postgres")
class ResetPostgresTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:18-alpine")
            .withUrlParam("currentSchema","preference");
    private static final String API = "/api/v1/preferences/me/reset";
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate db;
    @Autowired JsonMapper json;
    @Autowired TransactionTemplate tx;
    final String user = key();
    final String command = key();

    private static String key() { return UUID.randomUUID().toString(); }

    @BeforeEach
    void prepare() {
        db.update("INSERT INTO preference.user_preference(user_id,authority_revision,pantry_revision) VALUES (?,10,4)",user);
        db.update("""
                INSERT INTO preference.onboarding(user_id,questionnaire_version,usage_contexts,favorite_food_ids,
                     allergy_selection_status,completed_at,revision) VALUES (?,'v1','[]','[]','NONE',now(),3)
                """,user);
        db.update("""
                INSERT INTO preference.catalog_replica_state(catalog_version,dictionary_version,manifest_hash)
                VALUES ('v1','d1','hash') ON CONFLICT DO NOTHING
                """);
    }

    private MockHttpServletRequestBuilder request(String id, String epoch) {
        return post(API).header("X-User-Id",user).contentType(MediaType.APPLICATION_JSON)
                .content(json.createObjectNode().put("commandId",id).put("expectedEpoch",epoch).toString());
    }

    private JsonNode reset(String id, String epoch, int expected) throws Exception {
        var response = mvc.perform(request(id,epoch)).andExpect(status().is(expected)).andReturn().getResponse();
        if (expected == 200) assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
        return json.readTree(response.getContentAsByteArray()).path(expected == 200 ? "data" : "error");
    }

    private String scalar(String sql) {
        return db.queryForObject(sql,String.class,user);
    }

    @Test
    void replayIsCheckedBeforeEpochButNeverBeforeWithdrawal() throws Exception {
        var first = reset(command,"0",200);
        assertThat(first.path("epoch").asString()).isEqualTo("1");
        assertThat(first.path("personalizationMode").asString()).isEqualTo("OFF");
        assertThat(first.at("/unlock/status").asString()).isEqualTo("LOCKED");
        assertThat(first.at("/unlock/likeCount").asInt()).isZero();
        assertThat(first.at("/unlock/target").asInt()).isEqualTo(10);
        assertThat(reset(key(),"0",409).path("code").asString()).isEqualTo("STALE_EPOCH");
        assertThat(reset(command,"1",422).path("code").asString()).isEqualTo("COMMAND_PAYLOAD_MISMATCH");
        reset(key(),"1",200);
        assertThat(reset(command,"0",200)).isEqualTo(first);
        mvc.perform(get("/api/v1/preferences/me").header("X-User-Id",user))
                .andExpect(status().isOk()).andExpect(header().string("Preference-Epoch","2"))
                .andExpect(header().string("Preference-Profile-Version","3"));
        db.update("INSERT INTO preference.privacy_operation VALUES (?,?,'lifetime','BLOCKED',now(),null)",key(),user);
        assertThat(reset(command,"0",403).path("code").asString()).isEqualTo("ACCOUNT_BLOCKED");
        reset(key(),"2",403);
        assertThat(scalar("SELECT preference_epoch FROM preference.user_preference WHERE user_id=?")).isEqualTo("2");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "00", "01", "-1", "1.0", " 0", "9223372036854775808"})
    void epochMustBeCanonical(String epoch) throws Exception {
        assertThat(reset(command,epoch,400).path("code").asString()).isEqualTo("VALIDATION_ERROR");
    }

    @Test
    void rejectsAmbiguousBodiesAndAnonymousCalls() throws Exception {
        mvc.perform(post(API).contentType(MediaType.APPLICATION_JSON).content("{}")).andExpect(status().isUnauthorized());
        reset("bad","0",400);
        for (String extra : List.of("0", "null", "\"0\",\"expectedEpoch\":\"0\"", "\"0\",\"userId\":\"someone\"")) {
            mvc.perform(post(API).contentType(MediaType.APPLICATION_JSON).header("X-User-Id",user)
                    .content("{\"commandId\":\"" + command + "\",\"expectedEpoch\":" + extra + "}"))
                    .andExpect(status().isBadRequest());
        }
        assertThat(scalar("SELECT count(*) FROM preference.command_receipt WHERE user_id=?")).isEqualTo("0");
    }

    @Test
    void preservesProfilePantryActiveWishAndGuideHistory() throws Exception {
        db.update("UPDATE preference.onboarding SET allergy_selection_status='SELECTED' WHERE user_id=?",user);
        db.update("""
                INSERT INTO preference.user_constraint(constraint_id,user_id,source_type,target_type,target_id,
                    display_name,status,mapping_status,mapping_dictionary_version)
                VALUES (?,?,'DIRECT','ALLERGEN','MILK','milk','ACTIVE','MAPPED','ADR-0001-2026-12-18-FINAL')
                """,key(),user);
        db.update("""
                INSERT INTO preference.pantry_item(pantry_item_id,name,category,dictionary_version)
                VALUES (?,'pepper','seasoning','p1')
                """,user);
        db.update("INSERT INTO preference.user_pantry_item(user_id,pantry_item_id) VALUES (?,?)",user,user);
        db.update("""
                UPDATE preference.user_preference SET personalization_enabled=true,personalization_unlocked=true,
                    confirmed_like_count=10,next_change_ord=4 WHERE user_id=?
                """,user);
        db.update("""
                INSERT INTO preference.user_guide_history
                    (user_id,source_lifecycle_key,guide_code,claim_token,claimed_at,shown_at)
                VALUES (?,?,'HOME_INTRO',?,now(),now()),(?,?,'FIRST_UNLOCK_MODAL',?,now(),null),
                       (?,?,'TASTE_TAB_COACHMARK',null,null,null)
                """,user,user,key(),user,user,key(),user,user);
        db.update("""
                INSERT INTO preference.pantry_input_entry(entry_id,user_id,raw_text,search_key,normalization_policy_version)
                VALUES (?,?,'salt','salt','1')
                """,key(),user);
        db.update("""
                INSERT INTO preference.wishlist_event(event_id,user_id,command_id,product_id,event_type,preference_epoch,
                    activity_date,signal,frozen_attribute_ids,dictionary_version,scoring_policy_version)
                VALUES (?,?,?,'p','ADD',0,current_date,1.5,'["a"]','d1','v1'),
                       (?,?,?,'removed','ADD',0,current_date,1.5,'[]','d1','v1')
                """,user,user,user,key(),user,key());
        db.update("INSERT INTO preference.wishlist VALUES ('p',?,?,now(),2)",user,user);
        db.update("""
                INSERT INTO preference.preference_change_journal
                    (change_ord,user_id,preference_epoch,authority_revision,change_type,reference_id,payload)
                VALUES (1,?,0,2,'WISH_ADD',?,'{"eventIds":["private"]}')
                """,user,user);
        db.update("""
                INSERT INTO preference.command_receipt(command_id,user_id,request_hash,preference_epoch,response_payload)
                VALUES (?,?,'hash',0,'{"operation":"PREF-005"}')
                """,key(),user);
        db.update("""
                INSERT INTO preference.user_constraint(constraint_id,user_id,source_type,target_type,target_id,
                    display_name,status) VALUES (?,?,'DIRECT','INGREDIENT','egg','egg','ACTIVE')
                """,key(),user);
        for (String table : List.of("general_activity_day","price_activity_day","modal_activity_day")) {
            db.update("INSERT INTO preference." + table + "(user_id,preference_epoch,activity_date,bucket_payload,last_event_ord)"
                    + " VALUES (?,0,current_date,'{}',0)",user);
        }
        reset(command,"0",200);
        assertThat(scalar("""
                SELECT count(*) FROM preference.user_preference WHERE user_id=? AND preference_epoch=1
                  AND authority_revision=11 AND session_generation=1 AND constraint_version=0 AND pantry_revision=4
                  AND confirmed_like_count=0 AND NOT personalization_unlocked AND NOT personalization_enabled
                """)).isEqualTo("1");
        assertThat(scalar("SELECT count(*) FROM preference.user_guide_history WHERE user_id=? AND claim_token IS NULL")).isEqualTo("3");
        assertThat(scalar("SELECT count(*) FROM preference.user_guide_history WHERE user_id=? AND terminal_action='RESET_SUPPRESSED'")).isEqualTo("2");
        assertThat(scalar("SELECT count(*) FROM preference.user_guide_history WHERE user_id=? AND shown_at IS NOT NULL")).isEqualTo("1");
        assertThat(scalar("SELECT raw_text FROM preference.pantry_input_entry WHERE user_id=?")).isEqualTo("salt");
        assertThat(scalar("SELECT target_id FROM preference.user_constraint WHERE user_id=? AND target_type='INGREDIENT'")).isEqualTo("egg");
        assertThat(scalar("SELECT target_id FROM preference.user_constraint WHERE user_id=? AND target_type='ALLERGEN'")).isEqualTo("MILK");
        assertThat(scalar("SELECT pantry_item_id FROM preference.user_pantry_item WHERE user_id=? AND owned")).isEqualTo(user);
        assertThat(scalar("SELECT product_id FROM preference.wishlist_event WHERE user_id=?")).isEqualTo("p");
        assertThat(scalar("SELECT revision FROM preference.wishlist WHERE user_id=?")).isEqualTo("2");
        assertThat(scalar("SELECT through_change_ord FROM preference.preference_checkpoint WHERE user_id=?")).isEqualTo("3");
        assertThat(scalar("SELECT count(*) FROM preference.command_receipt WHERE user_id=?")).isEqualTo("2");
        for (String table : List.of("general_activity_day","price_activity_day","modal_activity_day")) {
            assertThat(scalar("SELECT count(*) FROM preference." + table + " WHERE user_id=?")).isEqualTo("0");
        }
    }

    @Test
    void twoDifferentCommandsForSameEpochAdvanceOnlyOnce() throws Exception {
        var barrier = new CyclicBarrier(2);
        Callable<Integer> submit = () -> {
            barrier.await(5,TimeUnit.SECONDS);
            return mvc.perform(request(key(),"0")).andReturn().getResponse().getStatus();
        };
        var pool = Executors.newFixedThreadPool(2);
        try {
            var a = pool.submit(submit);
            var b = pool.submit(submit);
            assertThat(List.of(a.get(10,TimeUnit.SECONDS),b.get(10,TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(200,409);
        } finally {
            pool.shutdownNow();
        }
        assertThat(scalar("SELECT count(*) FROM preference.command_receipt WHERE user_id=?")).isEqualTo("1");
    }

    @Test
    void duplicateInFlightUsesSameAdvisoryLock() {
        tx.executeWithoutResult(status -> {
            db.queryForObject("SELECT pg_advisory_xact_lock(hashtextextended(?,0))::text",String.class,user+"/"+command);
            var result = CompletableFuture.supplyAsync(() -> {
                try { return reset(command,"0",409); }
                catch (Exception e) { throw new CompletionException(e); }
            }).orTimeout(10,TimeUnit.SECONDS).join();
            assertThat(result.path("code").asString()).isEqualTo("COMMAND_IN_PROGRESS");
        });
    }

    @Test
    void refusesCrossUserSessionReferenceWithoutDeletingEitherAccount() throws Exception {
        String other = key();
        db.update("INSERT INTO preference.user_preference(user_id) VALUES (?)",other);
        db.update("INSERT INTO preference.swipe_session(session_id,user_id,generation,scope_key,mode,status) VALUES (?,?,0,'ALL','POPULAR','ACTIVE')",user,user);
        db.update("""
                INSERT INTO preference.recommendation_snapshot(snapshot_id,user_id,session_id,preference_epoch,
                    authority_revision,constraint_version,session_generation,catalog_version,payload)
                VALUES (?,?,?,0,0,0,0,'v1','{}')
                """,key(),other,user);
        assertThat(reset(command,"0",503).path("code").asString()).isEqualTo("SAVE_FAILED");
        assertThat(scalar("SELECT user_id FROM preference.recommendation_snapshot WHERE session_id=?")).isEqualTo(other);
        assertThat(scalar("SELECT preference_epoch FROM preference.user_preference WHERE user_id=?")).isEqualTo("0");
    }

    @Test
    void futureBucketCannotLeakIntoNewEpoch() throws Exception {
        db.update("""
                INSERT INTO preference.general_activity_day(user_id,preference_epoch,activity_date,bucket_payload,last_event_ord)
                VALUES (?,0,current_date,'{}',0),(?,1,current_date,'{}',0)
                """,user,user);
        assertThat(reset(command,"0",503).path("code").asString()).isEqualTo("SAVE_FAILED");
        assertThat(scalar("SELECT count(*) FROM preference.general_activity_day WHERE user_id=?")).isEqualTo("2");
    }

    @Test
    void invalidEventBoundaryPreventsDeletion() throws Exception {
        db.update("UPDATE preference.user_preference SET next_event_ord=4 WHERE user_id=?",user);
        assertThat(reset(command,"0",503).path("code").asString()).isEqualTo("SAVE_FAILED");
        assertThat(scalar("SELECT preference_epoch FROM preference.user_preference WHERE user_id=?")).isEqualTo("0");
    }

    @Test
    void sameDirectIngredientRemainsWithoutDuplicateSafetyChange() throws Exception {
        db.update("INSERT INTO preference.swipe_session(session_id,user_id,generation,scope_key,mode,status) VALUES (?,?,0,'ALL','POPULAR','ACTIVE')",user,user);
        db.update("""
                INSERT INTO preference.swipe_action(action_id,user_id,session_id,command_id,product_id,preference_epoch,
                    action_type,status,occurred_at,activity_date,frozen_attribute_ids,dictionary_version,
                    catalog_version,scoring_policy_version,payload)
                VALUES (?,?,?,?,'p',0,'CANNOT_EAT','STAGED_SAFETY',now(),current_date,'[]','d1','v1','5.11','{}')
                """,user,user,user,key());
        db.update("""
                INSERT INTO preference.user_constraint(constraint_id,user_id,source_type,target_type,target_id,
                    display_name,status,preference_epoch,source_action_id)
                VALUES (?,?,'DIRECT','INGREDIENT','egg','egg','ACTIVE',null,null),
                       (?,?,'SWIPE','INGREDIENT','egg','egg','ACTIVE',0,?)
                """,key(),user,key(),user,user);
        reset(command,"0",200);
        assertThat(scalar("SELECT source_type FROM preference.user_constraint WHERE user_id=?")).isEqualTo("DIRECT");
        assertThat(scalar("SELECT constraint_version FROM preference.user_preference WHERE user_id=?")).isEqualTo("0");
        assertThat(scalar("SELECT count(*) FROM preference.outbox_event WHERE aggregate_id=?")).isEqualTo("0");
    }

    @Test
    void failureAtCheckpointRollsBackDeletesAndCanRetry() throws Exception {
        db.update("INSERT INTO preference.swipe_session(session_id,user_id,generation,scope_key,mode,status) VALUES (?,?,0,'ALL','POPULAR','ACTIVE')",user,user);
        db.execute("ALTER TABLE preference.preference_checkpoint ADD CONSTRAINT test_failure CHECK (false) NOT VALID");
        try {
            assertThat(reset(command,"0",503).path("code").asString()).isEqualTo("SAVE_FAILED");
            assertThat(scalar("SELECT preference_epoch FROM preference.user_preference WHERE user_id=?")).isEqualTo("0");
            assertThat(scalar("SELECT count(*) FROM preference.swipe_session WHERE user_id=?")).isEqualTo("1");
            assertThat(scalar("SELECT count(*) FROM preference.command_receipt WHERE user_id=?")).isEqualTo("0");
        } finally {
            db.execute("ALTER TABLE preference.preference_checkpoint DROP CONSTRAINT test_failure");
        }
        reset(command,"0",200);
    }
}
