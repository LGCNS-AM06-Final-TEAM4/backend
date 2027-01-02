package com.yorijori.preference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.networknt.schema.*;
import com.yorijori.preference.repository.CombinationContextRepository;
import com.yorijori.preference.service.CombinationContextService;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.mockito.Mockito;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(properties = {
        "preference.home.approved-dictionary=d1", "INTERNAL_API_KEY=test-only",
        "preference.onboarding.ingredients[0].semantic-id=egg", "preference.onboarding.ingredients[0].name=egg",
        "preference.context.seasonings[0].pantry-item-id=salt",
        "preference.context.seasonings[0].dictionary-version=p1",
        "preference.context.seasonings[0].seasoning-id=0007",
        "spring.cloud.config.enabled=false", "eureka.client.enabled=false",
        "spring.datasource.password=test-only", "spring.data.redis.password=test-only",
        "management.health.redis.enabled=false"
})
@AutoConfigureMockMvc
@Testcontainers(disabledWithoutDocker = true)
@Tag("postgres")
class CombinationContextPostgresTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:18-alpine")
            .withUrlParam("currentSchema", "preference");
    static final String API = "/internal/v1/preferences/users/{user}/combination-context";
    static final JsonSchemaFactory factory = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012);
    static final JsonSchema success = schema("context");
    static final JsonSchema error = schema("error");

    private static JsonSchema schema(String name) {
        return factory.getSchema(CombinationContextPostgresTest.class.getResourceAsStream("/ai/" + name + ".schema.json"));
    }

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate db;
    @Autowired JsonMapper json;
    @Autowired CombinationContextService service;
    @Autowired com.yorijori.preference.service.ActivityService activity;
    @MockitoSpyBean CombinationContextRepository repository;
    final String user = UUID.randomUUID().toString();

    @BeforeEach
    void setup() {
        db.update("INSERT INTO preference.user_preference(user_id,authority_revision) VALUES (?,30)", user);
        db.update("""
                INSERT INTO preference.onboarding(user_id,questionnaire_version,usage_contexts,favorite_food_ids,
                       allergy_selection_status,completed_at,revision,household_size_band)
                VALUES (?,'v1','["SOLO","DIET"]','["DESSERT"]','NONE',now(),7,'THREE_FOUR')
                """, user);
        db.update("""
                INSERT INTO preference.swipe_session(session_id,user_id,generation,scope_key,mode,status)
                VALUES (?,?,0,'ALL','POPULAR','ACTIVE')
                """, user,user);
        db.update("""
                INSERT INTO preference.catalog_replica_state(catalog_version,dictionary_version,manifest_hash,
                    ingredient_release_version) VALUES ('v1','d1','hash','ingredient-'||repeat('1',64))
                ON CONFLICT (singleton) DO UPDATE SET dictionary_version='d1'
                """);
    }

    private MockHttpServletRequestBuilder request(String id) {
        return get(API,id).header("X-Internal-Key","test-only");
    }

    /** 등록할 때 적용판 기준으로 남기는 적용 기록. */
    private void applied() {
        db.update("""
                INSERT INTO preference.user_constraint_ingredient(constraint_id,source_release,source_id,
                       target_release,target_id,evidence)
                SELECT c.constraint_id,r.ingredient_release_version,c.target_id,r.ingredient_release_version,
                       c.target_id,'SAME_RELEASE'
                  FROM preference.user_constraint c, preference.catalog_replica_state r
                 WHERE c.user_id=? AND c.target_type='INGREDIENT'
                """,user);
    }

    private JsonNode read() throws Exception {
        var response = mvc.perform(request(user)).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control","no-store"))
                .andExpect(header().string("Preference-Profile-Version","7")).andReturn().getResponse();
        String body = response.getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        assertThat(success.validate(body, InputFormat.JSON)).isEmpty();
        return json.readTree(body);
    }

    private void failure(MockHttpServletRequestBuilder request, int status, String code) throws Exception {
        var response = mvc.perform(request).andExpect(status().is(status))
                .andExpect(header().string("Cache-Control","no-store"))
                .andExpect(header().doesNotExist("Preference-Profile-Version")).andReturn().getResponse();
        String body = response.getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        assertThat(error.validate(body, InputFormat.JSON)).isEmpty();
        assertThat(json.readTree(body).path("code").asString()).isEqualTo(code);
        assertThat(json.readTree(body).path("retryable").asBoolean()).isEqualTo(status == 503);
    }

    @Test
    void concurrentUpdateCannotMixProfileAndSafetyVersions() throws Exception {
        // 첫 SELECT 후 별도 연결에서 새 프로필과 미확인 안전 상태를 커밋한다.
        Mockito.doAnswer(invocation -> {
            CompletableFuture.runAsync(() -> db.update("""
                    UPDATE preference.onboarding SET revision=8,household_size=6,
                        allergy_selection_status='SELECTED' WHERE user_id=?
                    """,user)).get(5, TimeUnit.SECONDS);
            return invocation.callRealMethod();
        }).doCallRealMethod().when(repository).state(user);
        assertThat(read().at("/onboarding/answers/householdSize").asInt()).isEqualTo(3);
        failure(request(user),503,"CONTEXT_NOT_READY");
    }

    @Test
    void directRestrictionsUseVerifiedDictionariesOnly() throws Exception {
        db.update("UPDATE preference.onboarding SET allergy_selection_status='SELECTED' WHERE user_id=?",user);
        db.update("""
                INSERT INTO preference.user_constraint(constraint_id,user_id,source_type,target_type,target_id,
                    display_name,status,mapping_status,mapping_dictionary_version)
                VALUES (?,?,'DIRECT','ALLERGEN','MILK','milk','ACTIVE','MAPPED','ADR-0001-2026-12-18-FINAL'),
                       (?,?,'DIRECT','INGREDIENT','egg','egg','ACTIVE',null,null)
                """,user,user,UUID.randomUUID().toString(),user);
        applied();
        var body = read();
        assertThat(body.at("/safety/allergens/0/allergenId").asString()).isEqualTo("MILK");
        assertThat(body.at("/safety/confirmedExclusions/0/dictionaryVersion").asString()).isEqualTo("d1");
        db.update("""
                UPDATE preference.user_constraint SET mapping_status='UNMAPPED',target_id=null,
                    mapping_dictionary_version=null,raw_input_text='private' WHERE constraint_id=?
                """,user);
        failure(request(user),503,"CONTEXT_NOT_READY");
    }

    @Test
    void internalAccessAndWithdrawal() throws Exception {
        failure(get(API,user),401,"UNAUTHORIZED");
        failure(request(user).header("X-Internal-Key","duplicate"),401,"UNAUTHORIZED");
        failure(request(user).header("X-User-Id","other"),403,"FORBIDDEN");
        failure(request("a".repeat(65)),400,"VALIDATION_ERROR");
        failure(request("absent"),404,"ACCOUNT_NOT_AVAILABLE");
        db.update("INSERT INTO preference.privacy_operation VALUES (?,?,'life','BLOCKED',now(),null)",user,user);
        failure(request(user),404,"ACCOUNT_NOT_AVAILABLE");
    }

    @Test
    void emptyAndSavedHeadcount() throws Exception {
        var body = read();
        assertThat(body.at("/generalPreference/status").asString()).isEqualTo("EMPTY");
        assertThat(body.at("/onboarding/answers/householdSize").asInt()).isEqualTo(3);
        assertThat(body.at("/onboarding/answers/usageContext").isNull()).isTrue();
        assertThat(body.at("/onboarding/answers/dietHabits").isNull()).isTrue();
        assertThat(body.at("/pantry/items").size()).isZero();
        db.update("UPDATE preference.onboarding SET household_size=4,usage_contexts='[\"SOLO\"]' WHERE user_id=?",user);
        var answers = read().at("/onboarding/answers");
        assertThat(answers.path("householdSize").asInt()).isEqualTo(4);
        assertThat(answers.path("usageContext").asString()).isEqualTo("SOLO");
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void traceMatchesSanitizedServerLog(CapturedOutput output) throws Exception {
        db.update("UPDATE preference.onboarding SET allergy_selection_status='SELECTED' WHERE user_id=?",user);
        var response = mvc.perform(request(user)).andExpect(status().isServiceUnavailable()).andReturn().getResponse();
        String trace = json.readTree(response.getContentAsByteArray()).path("traceId").asString();
        assertThat(trace).isNotBlank();
        assertThat(output.getAll()).contains("CONTEXT_NOT_READY traceId=" + trace + " reason=SAFETY")
                .doesNotContain(user, "SELECTED", "DESSERT");
    }

    @Test
    void missingEvidenceIsNotEmpty() throws Exception {
        db.update("UPDATE preference.onboarding SET completed_at=null WHERE user_id=?",user);
        failure(request(user),503,"CONTEXT_NOT_READY");
        db.update("UPDATE preference.onboarding SET completed_at=now(),allergy_selection_status='SELECTED' WHERE user_id=?",user);
        failure(request(user),503,"CONTEXT_NOT_READY");
        db.update("UPDATE preference.onboarding SET allergy_selection_status='NONE' WHERE user_id=?",user);
        db.update("UPDATE preference.user_preference SET next_event_ord=2 WHERE user_id=?",user);
        failure(request(user),503,"CONTEXT_NOT_READY");
    }

    @Test
    void pantryRequiresReviewedMapping() throws Exception {
        // 운영 표준 목록과 섞이지 않게 이 테스트의 사전만 쓴다.
        db.update("DELETE FROM preference.pantry_item WHERE dictionary_version='pantry-v1'");
        db.update("""
                INSERT INTO preference.pantry_item(pantry_item_id,name,category,dictionary_version,active)
                VALUES ('salt','salt','BASIC','p1',true),('unknown','unknown','etc','p1',true)
                """);
        mvc.perform(pantry(0,"[\"salt\"]","[\"집 소금\"]")).andExpect(status().isOk());
        var body = read();
        assertThat(body.at("/versions/pantryRevision").asString()).isEqualTo("1");
        assertThat(body.toString()).doesNotContain("집 소금");
        assertThat(body.at("/pantry/items/0/seasoningId").asString()).isEqualTo("0007");
        assertThat(body.at("/versions/referencedDictionaryVersions").toString()).isEqualTo("[\"d1\",\"p1\"]");
        db.update("INSERT INTO preference.user_pantry_item(user_id,pantry_item_id) VALUES (?,'unknown')",user);
        // 허용 분류 밖의 보유분은 제외하되, 유효한 표준 항목에 AI 대응표가 없으면 계속 차단한다.
        assertThat(read().at("/pantry/items").size()).isEqualTo(1);
        db.update("UPDATE preference.pantry_item SET category='BASIC' WHERE pantry_item_id='unknown'");
        failure(request(user),503,"CONTEXT_NOT_READY");
        db.update("UPDATE preference.pantry_item SET active=false WHERE pantry_item_id='unknown'");
        assertThat(read().at("/pantry/items/0/seasoningId").asString()).isEqualTo("0007");
        mvc.perform(pantry(1,"[]","[\"집 소금\"]")).andExpect(status().isOk());
        assertThat(read().at("/pantry/items").size()).isZero();
        db.update("""
                UPDATE preference.pantry_input_entry SET mapping_status='MAPPED',pantry_item_id='salt',
                       dictionary_version='p1' WHERE user_id=?
                """,user);
        assertThat(read().at("/pantry/items").size()).isZero();
        db.update("""
                UPDATE preference.pantry_input_entry SET mapping_revision=1,
                       mapping_evidence='{"method":"CANDIDATE_ONLY","mappingPolicyVersion":"test-v1",
                                          "evidenceRef":"test-salt","reasonCode":"TEST"}'
                WHERE user_id=?
                """,user);
        assertThat(read().at("/pantry/items").size()).isZero();
        db.update("""
                UPDATE preference.pantry_input_entry
                SET mapping_evidence=mapping_evidence || '{"method":"REVIEWED_MANUAL"}' WHERE user_id=?
                """,user);
        assertThat(read().at("/pantry/items/0/seasoningId").asString()).isEqualTo("0007");
        mvc.perform(pantry(2,"[\"salt\"]","[\"집 소금\"]")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("DUPLICATE_SEASONING"));
        db.update("UPDATE preference.pantry_item SET category='ETC' WHERE pantry_item_id='salt'");
        assertThat(read().at("/pantry/items").size()).isZero();
        mvc.perform(get("/api/v1/preferences/me/seasonings").header("X-User-Id",user))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.items[0].name").value("집 소금"))
                .andExpect(jsonPath("$.data.items[0].mappingStatus").value("STALE"))
                .andExpect(jsonPath("$.data.items[0].pantryItemId").isEmpty());
        mvc.perform(pantry(2,"[]","[]")).andExpect(status().isOk());
        assertThat(read().at("/pantry/items").size()).isZero();
    }

    private MockHttpServletRequestBuilder pantry(int version, String ids, String names) {
        return put("/api/v1/preferences/me/seasonings")
                .header("X-User-Id",user).header("If-Match","\""+version+"\"").header("Idempotency-Key",UUID.randomUUID())
                .contentType("application/json").content("""
                        {"pantryItemIds":%s,"customNames":%s}
                        """.formatted(ids,names));
    }

    private void journal(String type, int ord, int day) {
        String id = action(type,ord,day);
        db.update("""
                INSERT INTO preference.preference_change_journal
                  (user_id,preference_epoch,change_ord,authority_revision,change_type,payload)
                VALUES (?,0,?,?,'SWIPE',jsonb_build_object('confirmedActionId',?::text))
                """,user,ord,30+ord,id);
        db.update("""
                UPDATE preference.user_preference SET next_change_ord=?,authority_revision=? WHERE user_id=?
                """,ord+1,30+ord,user);
    }

    private String state() {
        return db.queryForObject("SELECT state FROM preference.preference_checkpoint WHERE user_id=?",String.class,user);
    }

    @Test
    void independentWindowsAndCheckpointTailMatchFullReplay() throws Exception {
        for (int i=1; i<=8; i++) journal("LIKE",i,i*2);
        journal("PRICE_DISLIKE",9,0);
        journal("GENERAL_MODAL",10,1);
        activity.rebuild(user,0);
        journal("TASTE_DISLIKE",11,16);
        journal("SKIP",12,20);
        for (String channel : List.of("general","price","modal")) {
            db.update("DELETE FROM preference."+channel+"_activity_day WHERE user_id=?",user);
        }
        activity.rebuild(user,0);
        String recovered = state();
        var days = json.readTree(recovered);
        assertThat(days.path("generalDays").size()).isEqualTo(7);
        assertThat(days.at("/generalDays/0/date").asString()).isEqualTo("2026-12-05");
        assertThat(days.at("/generalDays/6/bucket/tasteDislikeCount").asString()).isEqualTo("1");
        assertThat(days.at("/priceDays/0/date").asString()).isEqualTo("2026-12-01");
        assertThat(days.at("/modalDays/0/date").asString()).isEqualTo("2026-12-02");
        assertThat(days.at("/generalDays/6/bucket")).isEqualTo(read().at("/generalPreference/dailyBuckets/6"));
        db.update("DELETE FROM preference.preference_checkpoint WHERE user_id=?",user);
        activity.rebuild(user,0);
        assertThat(state()).isEqualTo(recovered);
        activity.rebuild(user,0);
        assertThat(state()).isEqualTo(recovered);
    }

    @Test
    void removingWishRestoresEighthDayAndRebuildsProductContributions() {
        for (int i=1; i<=7; i++) journal("LIKE",i,i);
        db.update("""
                INSERT INTO preference.wishlist_event(event_id,user_id,command_id,product_id,event_type,preference_epoch,
                    activity_date,signal,frozen_attribute_ids,dictionary_version,scoring_policy_version)
                VALUES (?,?,?,'001','ADD',0,'2026-12-09',1.5,'["a","b"]','d1','wishlist-taste-e-w04-v1')
                """,user,user,user);
        db.update("INSERT INTO preference.wishlist VALUES ('001',?,?,now(),38)",user,user);
        db.update("""
                INSERT INTO preference.preference_change_journal
                    (user_id,preference_epoch,change_ord,authority_revision,change_type,reference_id,payload)
                VALUES (?,0,8,38,'WISH_ADD',?,jsonb_build_object('eventIds',jsonb_build_array(?::text)))
                """,user,user,user);
        db.update("UPDATE preference.user_preference SET next_change_ord=9,authority_revision=38 WHERE user_id=?",user);
        activity.rebuild(user,0);
        assertThat(json.readTree(state()).at("/generalDays/0/date").asString()).isEqualTo("2026-12-03");
        String remove = UUID.randomUUID().toString();
        db.update("DELETE FROM preference.wishlist WHERE user_id=?",user);
        db.update("""
                INSERT INTO preference.wishlist_event(event_id,user_id,command_id,product_id,event_type,preference_epoch,
                    related_add_event_id,activity_date,signal,frozen_attribute_ids,dictionary_version,scoring_policy_version)
                VALUES (?,?,?,'001','REMOVE',0,?,'2026-12-10',-1.5,'["a","b"]','d1','wishlist-taste-e-w04-v1')
                """,remove,user,remove,user);
        db.update("""
                INSERT INTO preference.preference_change_journal
                    (user_id,preference_epoch,change_ord,authority_revision,change_type,reference_id,payload)
                VALUES (?,0,9,39,'WISH_REMOVE',?,jsonb_build_object('eventIds',jsonb_build_array(?::text)))
                """,user,remove,remove);
        db.update("UPDATE preference.user_preference SET next_change_ord=10,authority_revision=39 WHERE user_id=?",user);
        db.update("DELETE FROM preference.product_day_contribution WHERE user_id=?",user);
        activity.rebuild(user,0);
        assertThat(json.readTree(state()).at("/generalDays/0/date").asString()).isEqualTo("2026-12-02");
        assertThat(db.queryForObject("""
                SELECT sum(effective_positive_signal) FROM preference.product_day_contribution WHERE user_id=?
                """,Integer.class,user)).isEqualTo(7);
    }

    @Test
    void corruptCheckpointDoesNotOverwriteDailyData() {
        journal("LIKE",1,1);
        activity.rebuild(user,0);
        db.update("""
                UPDATE preference.preference_checkpoint SET state=jsonb_set(state,'{generalDays}','[]')
                WHERE user_id=?
                """,user);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> activity.rebuild(user,0))
                .isInstanceOf(IllegalStateException.class);
        assertThat(db.queryForObject("SELECT count(*) FROM preference.general_activity_day WHERE user_id=?",
                Integer.class,user)).isOne();
    }

    @Test
    void brokenTailNeverReplacesLastGoodState() {
        journal("LIKE",1,1);
        activity.rebuild(user,0);
        String saved = state();
        journal("LIKE",2,2);
        for (String column : List.of("next_event_ord","next_change_ord")) {
            db.update("UPDATE preference.user_preference SET "+column+"=4 WHERE user_id=?",user);
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> activity.rebuild(user,0))
                    .isInstanceOf(IllegalStateException.class);
            assertThat(state()).isEqualTo(saved);
            db.update("UPDATE preference.user_preference SET "+column+"=3 WHERE user_id=?",user);
        }
        db.update("""
                UPDATE preference.preference_change_journal SET payload='{"confirmedActionId":"wrong"}'
                WHERE user_id=? AND change_ord=2
                """,user);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> activity.rebuild(user,0))
                .isInstanceOf(IllegalStateException.class);
        assertThat(state()).isEqualTo(saved);
    }

    private String action(String type, Integer ord, int day) {
        String id = UUID.randomUUID().toString();
        db.update("""
                INSERT INTO preference.swipe_action(action_id,user_id,session_id,command_id,product_id,preference_epoch,
                    event_ord,action_type,status,occurred_at,activity_date,committed_at,frozen_attribute_ids,
                    dictionary_version,catalog_version,scoring_policy_version,applied_weight,payload,
                    price_krw,department_id,product_type_id)
                VALUES (?,?,?,?,'001',0,?,?,?,now(),date '2026-12-01'+?,CASE WHEN ? THEN now() END,
                    '["a","b"]','d1','v1','5.11',?,'{}',7900,'food','snack')
                """,id,user,user,id,ord,type,ord == null ? "PENDING" : "CONFIRMED",day,ord != null,
                type.equals("LIKE") ? 1 : type.equals("TASTE_DISLIKE") ? -1 : 0);
        if (ord != null) db.update("""
                UPDATE preference.user_preference SET next_event_ord=next_event_ord+1,
                    confirmed_like_count=confirmed_like_count+? WHERE user_id=?
                """,type.equals("LIKE") ? 1 : 0,user);
        return id;
    }

    @Test
    void activeWishOnlyContributesExtraAndPendingDoesNotLearn() throws Exception {
        action("LIKE",1,0);
        action("LIKE",null,1);
        db.update("""
                INSERT INTO preference.wishlist_event(event_id,user_id,command_id,product_id,event_type,preference_epoch,
                    activity_date,signal,frozen_attribute_ids,dictionary_version,scoring_policy_version)
                VALUES (?,?,?,'001','ADD',0,'2026-12-01',1.5,'["a","b"]','d1','wishlist-taste-e-w04-v1')
                """,user,user,user);
        db.update("INSERT INTO preference.wishlist VALUES ('001',?,?,now(),2)",user,user);
        var body = read();
        assertThat(body.at("/wishlist/items/0/productId").asString()).isEqualTo("001");
        assertThat(body.at("/generalPreference/attributeWeights/0/weight").asString()).isEqualTo("0.42857142857142855");
        assertThat(body.at("/versions/throughEventOrd").asString()).isEqualTo("1");
        db.update("DELETE FROM preference.wishlist WHERE user_id=?",user);
        assertThat(read().at("/generalPreference/attributeWeights/0/weight").asString()).isEqualTo("0.3333333333333333");
    }

    @Test
    void newActivityStartsAboveResetFenceWithoutRelearningExistingWish() throws Exception {
        action("LIKE",1,0);
        db.update("""
                INSERT INTO preference.wishlist_event(event_id,user_id,command_id,product_id,event_type,preference_epoch,
                    activity_date,signal,frozen_attribute_ids,dictionary_version,scoring_policy_version)
                VALUES (?,?,?,'001','ADD',0,'2026-12-01',1.5,'["a","b"]','d1','wishlist-taste-e-w04-v1')
                """,user,user,user);
        db.update("INSERT INTO preference.wishlist VALUES ('001',?,?,now(),2)",user,user);
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/v1/preferences/me/reset")
                .header("X-User-Id",user).contentType("application/json")
                .content(json.createObjectNode().put("commandId",user).put("expectedEpoch","0").toString()))
                .andExpect(status().isOk());
        var empty = read();
        assertThat(empty.at("/wishlist/items/0/productId").asString()).isEqualTo("001");
        assertThat(empty.at("/generalPreference/status").asString()).isEqualTo("EMPTY");
        db.update("""
                INSERT INTO preference.swipe_session(session_id,user_id,generation,scope_key,mode,status)
                VALUES (?,?,1,'ALL','POPULAR','ACTIVE')
                """,user,user);
        String id = action("LIKE",2,0);
        db.update("UPDATE preference.swipe_action SET preference_epoch=1 WHERE action_id=?",id);
        var next = read();
        assertThat(next.at("/versions/throughEventOrd").asString()).isEqualTo("2");
        assertThat(next.at("/generalPreference/attributeWeights/0/weight").asString()).isEqualTo("0.3333333333333333");
        db.update("UPDATE preference.swipe_action SET event_ord=1 WHERE action_id=?",id);
        failure(request(user),503,"CONTEXT_NOT_READY");
    }

    @Test
    void previousEpochKeepsListButDoesNotTrain() throws Exception {
        action("LIKE",1,0);
        db.update("""
                INSERT INTO preference.wishlist_event(event_id,user_id,command_id,product_id,event_type,preference_epoch,
                    activity_date,signal,frozen_attribute_ids,dictionary_version,scoring_policy_version)
                VALUES (?,?,?,'001','ADD',0,'2026-12-01',1.5,'["a","b"]','old','wishlist-taste-e-w04-v1')
                """,user,user,user);
        db.update("INSERT INTO preference.wishlist VALUES ('001',?,?,now(),2)",user,user);
        db.update("""
                UPDATE preference.user_preference SET preference_epoch=1,confirmed_like_count=0,next_event_ord=1
                WHERE user_id=?
                """,user);
        var body = read();
        assertThat(body.at("/wishlist/items/0/productId").asString()).isEqualTo("001");
        assertThat(body.at("/generalPreference/status").asString()).isEqualTo("EMPTY");
        assertThat(body.at("/versions/throughEventOrd").asString()).isEqualTo("0");
    }

    @Test
    void unclassifiedHistoryDoesNotDisplaceValidPriceDaysOrChangeEventOrder() throws Exception {
        for (int i=1; i<=9; i++) action("PRICE_DISLIKE",i,i);
        db.update("UPDATE preference.swipe_action SET department_id=null WHERE user_id=? AND event_ord=8",user);
        db.update("UPDATE preference.swipe_action SET product_type_id='  ' WHERE user_id=? AND event_ord=9",user);
        var body = read();
        assertThat(body.at("/pricePreference/activityDates").size()).isEqualTo(7);
        assertThat(body.at("/pricePreference/activityDates/0").asString()).isEqualTo("2026-12-02");
        assertThat(body.at("/versions/throughEventOrd").asString()).isEqualTo("9");
        db.update("UPDATE preference.swipe_action SET product_type_id=null WHERE user_id=?",user);
        assertThat(read().at("/pricePreference/status").asString()).isEqualTo("EMPTY");
    }

    @Test
    void independentWindowsAndRepeatedPrices() throws Exception {
        for (int i=1; i<=8; i++) action("TASTE_DISLIKE",i,i);
        action("PRICE_DISLIKE",9,0);
        action("PRICE_DISLIKE",10,0);
        String event = action("GENERAL_MODAL",11,1);
        var body = read();
        assertThat(body.at("/generalPreference/activityDates/0").asString()).isEqualTo("2026-12-03");
        assertThat(body.at("/generalPreference/attributeWeights/0/weight").asString()).startsWith("-0.333");
        assertThat(body.at("/pricePreference/groups/0/observations").size()).isEqualTo(2);
        assertThat(body.at("/pricePreference/groups/0/observations/0/priceKrw").asString()).isEqualTo("7900");
        assertThat(body.at("/generalModalPreference/events/0/eventId").asString()).isEqualTo(event);
        db.update("UPDATE preference.swipe_action SET price_krw=null WHERE user_id=? AND event_ord=9",user);
        failure(request(user),503,"CONTEXT_NOT_READY");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @ExtendWith(OutputCaptureExtension.class)
    void dictionarySwitchPreservesUnverifiedExclusionAndBlocksUntilRollback(
            boolean confirmed, CapturedOutput output) throws Exception {
        String id = action("CANNOT_EAT", confirmed ? 1 : null, 0);
        db.update("""
                INSERT INTO preference.user_constraint(constraint_id,user_id,source_type,target_type,target_id,
                       display_name,status,preference_epoch,source_action_id)
                VALUES (?,?,'SWIPE','INGREDIENT','egg','egg','ACTIVE',0,?)
                """,id,user,id);
        applied();
        String path = confirmed ? "/safety/confirmedExclusions/0" : "/safety/pendingExclusions/0";
        var original = read().at(path);
        assertThat(original.path("dictionaryVersion").asString()).isEqualTo("d1");
        assertThat(original.path("targetId").asString()).isEqualTo("egg");
        try {
            // 적용판과 승인 설정이 모두 바뀌어도 기존 제약은 재해석하지 않는다.
            db.update("UPDATE preference.catalog_replica_state SET catalog_version='v2',dictionary_version='d2',"
                    + "ingredient_release_version='ingredient-'||repeat('2',64)");
            ReflectionTestUtils.setField(service, "approvedDictionary", "d2");
            failure(request(user),503,"CONTEXT_NOT_READY");
            failure(request(user),503,"CONTEXT_NOT_READY");
            assertThat(output.getAll()).contains("reason=INGREDIENT_DICTIONARY_MISMATCH");
        } finally {
            ReflectionTestUtils.setField(service, "approvedDictionary", "d1");
            db.update("UPDATE preference.catalog_replica_state SET catalog_version='v1',dictionary_version='d1',"
                    + "ingredient_release_version='ingredient-'||repeat('1',64)");
        }
        assertThat(read().at(path)).isEqualTo(original);
    }

    @Test
    void previousIngredientDictionaryDoesNotBlockProductExclusion() throws Exception {
        String id = action("CANNOT_EAT",1,0);
        db.update("UPDATE preference.swipe_action SET dictionary_version='previous' WHERE action_id=?",id);
        db.update("""
                INSERT INTO preference.user_constraint(constraint_id,user_id,source_type,target_type,target_id,
                       display_name,status,preference_epoch,source_action_id)
                VALUES (?,?,'SWIPE','PRODUCT','001','food','ACTIVE',0,?)
                """,id,user,id);
        var exclusion = read().at("/safety/confirmedExclusions/0");
        assertThat(exclusion.path("targetId").asString()).isEqualTo("001");
        assertThat(exclusion.path("dictionaryVersion").isNull()).isTrue();
    }

    @Test
    void pendingAndConfirmedSafety() throws Exception {
        String id = action("CANNOT_EAT",null,0);
        failure(request(user),503,"CONTEXT_NOT_READY");
        db.update("""
                INSERT INTO preference.user_constraint(constraint_id,user_id,source_type,target_type,target_id,
                       display_name,status,preference_epoch,source_action_id)
                VALUES (?,?,'SWIPE','PRODUCT','001','food','ACTIVE',0,?)
                """,id,user,id);
        assertThat(read().at("/safety/pendingExclusions/0/targetId").asString()).isEqualTo("001");
        db.update("UPDATE preference.swipe_action SET status='STAGED_SAFETY' WHERE action_id=?",id);
        assertThat(read().at("/safety/pendingExclusions/0/dictionaryVersion").isNull()).isTrue();
        db.update("UPDATE preference.swipe_action SET status='CONFIRMED',event_ord=1,committed_at=now() WHERE action_id=?",id);
        db.update("UPDATE preference.user_preference SET next_event_ord=2 WHERE user_id=?",user);
        var body = read();
        assertThat(body.at("/safety/confirmedExclusions/0/targetId").asString()).isEqualTo("001");
        assertThat(body.at("/safety/pendingExclusions").size()).isZero();
    }
}
