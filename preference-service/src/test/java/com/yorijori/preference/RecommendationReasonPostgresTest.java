package com.yorijori.preference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.yorijori.preference.service.HomeSupply;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** PREF-020 응답 계약과 원노출 토큰의 수명. 문구는 테스트 예시이며 승인된 운영 문구가 아니다. */
@SpringBootTest(properties = {
        "preference.home.approved-dictionary=d1", "preference.home.approved-safety-metadata=v1",
        "INTERNAL_API_KEY=test-only", "spring.cloud.config.enabled=false", "eureka.client.enabled=false",
        "spring.datasource.password=test-only", "spring.data.redis.password=test-only",
        "management.health.redis.enabled=false"
})
@AutoConfigureMockMvc
@Testcontainers(disabledWithoutDocker = true)
@Tag("postgres")
class RecommendationReasonPostgresTest {
    @Container
    @ServiceConnection
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:18-alpine")
            .withUrlParam("currentSchema", "preference");

    private static final String LINE = "테스트용 문구예요.";
    private static final String ORIGIN = "100";

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate db;
    @Autowired JsonMapper json;
    @MockitoBean HomeSupply supply;
    private final String user = UUID.randomUUID().toString();

    @BeforeEach
    void prepare() {
        db.update("""
                INSERT INTO preference.catalog_replica_state(catalog_version,dictionary_version,manifest_hash)
                VALUES ('v1','d1','hash') ON CONFLICT(singleton) DO UPDATE SET catalog_version='v1',dictionary_version='d1'
                """);
        db.update("INSERT INTO preference.attribute_definition_snapshot VALUES ('d1','11','food','taste','sweet',true) ON CONFLICT DO NOTHING");
        member(user);
        db.update("""
                INSERT INTO preference.swipe_session(session_id,user_id,generation,scope_key,mode,status,snapshot_revision,navigation_state)
                VALUES (?,?,0,'ALL','PERSONAL','ACTIVE',100,'{"writerId":"w","currentSlotNo":1,"nextSlotNo":2}')
                """, user, user);
        db.update("""
                INSERT INTO preference.recommendation_snapshot(snapshot_id,user_id,session_id,preference_epoch,
                   authority_revision,constraint_version,session_generation,catalog_version,payload)
                VALUES (?,?,?,0,0,0,0,'v1','{}')
                """, user, user, user);
        for (int i=1; i<=3; i++) slot(i);
    }

    private void member(String id) {
        db.update("INSERT INTO preference.user_preference(user_id,confirmed_like_count,personalization_unlocked) VALUES (?,10,true)", id);
        db.update("""
                INSERT INTO preference.onboarding(user_id,questionnaire_version,usage_contexts,favorite_food_ids,
                       allergy_selection_status,completed_at) VALUES (?,'v1','[]','[]','NONE',now())
                """, id);
    }

    private String product(int i) {
        return user.substring(0,8) + "-" + i;
    }

    private void slot(int i) {
        String product = product(i);
        db.update("""
                INSERT INTO preference.product_snapshot(product_id,name,catalog_version,source_revision,price_krw,source_payload)
                VALUES (?,'food','raw',1,1200,?::jsonb)
                """, product, """
                {"recommendationV2":{"catalogVersion":"v1","productVersion":"1","ingredientInfoStatus":"COMPLETE",
                "productId":"%s","recommendable":true,"saleStatus":"ON_SALE","homeCategoryId":"h","subcategoryId":"s%d",
                "safetyInfoStatus":"COMPLETE","safetyMetadataVersion":"v1","allergenIds":["MILK"],"ingredientIds":["egg"]}}
                """.formatted(product,i));
        db.update("INSERT INTO preference.product_attribute_snapshot(product_id,dictionary_version,attribute_id) VALUES (?,'d1','11')", product);
        db.update("""
                INSERT INTO preference.swipe_slot(slot_no,session_id,product_id,snapshot_id,slot_state,delivery_context)
                VALUES (?,?,?,?,'FROZEN',?::jsonb)
                """, i, user, product, user, """
                {"writerId":"w","assignmentGeneration":0,"policyVersion":"5.11","actualType":"PERSONAL","snapshotVersion":"100",
                 "frozenRole":"%s","gateEvidence":"READY","cardToken":"%s","nextSlotNo":%d,"after":"after%d",
                 "card":{"name":"food","price":1200,"soldOut":false,"imageUrls":["food.jpg"],"rating":4,"reviewCount":3,
                   "requestedSlotType":"PERSONAL","relaxationLevel":0,"slotType":"PERSONAL","reasonAvailable":true,
                   "ingredients":[{"semanticId":"egg","name":"달걀"}]},
                 "selection":{"productId":"%s","ordinal":%d,"catalogVersion":"v1","dictionaryVersion":"d1","policyVersion":"5.11",
                   "requestedType":"PERSONAL","actualType":"PERSONAL","selectionReason":"PERSONAL_RANK","relaxationLevel":0,
                   "homeCategoryId":"h","subcategoryId":"s%d","attributeId":"11","contribution":0.15,
                   "reasonType":"ATTRIBUTE","message":"%s","templateVersion":"t1"}}
                """.formatted(i==1 ? "CURRENT" : i==2 ? "NEXT" : "MUTABLE",token(i),i+1,i,product,i,i,LINE));
        if (i == 3) db.update("UPDATE preference.swipe_slot SET slot_state='READY',delivery_context=delivery_context-'nextSlotNo' WHERE session_id=? AND slot_no=3", user);
    }

    private String token(int i) { return "t" + i + "-" + user.substring(0,8); }

    /** 노출 전 카드의 배정 정보를 바꾼다. */
    private void assign(int slot, String path, String value) {
        db.update("UPDATE preference.swipe_slot SET delivery_context=jsonb_set(delivery_context,?::text[],?::jsonb) WHERE session_id=? AND slot_no=?",
                path, value, user, slot);
    }

    private ObjectNode command(int revision) {
        return json.createObjectNode().put("commandId",UUID.randomUUID().toString()).put("sessionId",user)
                .put("scopeGeneration","0").put("epoch","0").put("expectedAuthorityRevision",Integer.toString(revision));
    }

    private JsonNode send(MockHttpServletRequestBuilder request, ObjectNode body, int code) throws Exception {
        var response = mvc.perform(request.header("X-User-Id",user).contentType(MediaType.APPLICATION_JSON)
                .content(body.toString())).andExpect(status().is(code)).andReturn().getResponse();
        return json.readTree(response.getContentAsByteArray()).path(code>=400 ? "error" : "data");
    }

    private void show(String token) throws Exception {
        var body = command(0).put("cardToken",token).put("clientVisibleAt","2026-12-30T00:00:00Z");
        body.remove("expectedAuthorityRevision");
        send(post("/api/v1/home/impressions"),body,200);
    }

    private JsonNode swipe(int revision, int slot, String token) throws Exception {
        return send(post("/api/v1/home/swipes"),command(revision).put("cardToken",token).put("productId",product(slot))
                .put("direction","RIGHT"),200);
    }

    private MockHttpServletRequestBuilder reason(String product) {
        return get("/api/v1/home/recommendation-reasons/{id}",product);
    }

    private MockHttpServletResponse ask(String member, String product, String session, String version, String token) throws Exception {
        var request = reason(product).header("X-User-Id",member).param("sessionId",session).param("snapshotVersion",version);
        if (token != null) request.header("Origin-Token",token);
        var response = mvc.perform(request).andReturn().getResponse();
        assertThat(response.getHeaders("Cache-Control")).containsExactly("no-store");
        return response;
    }

    private MockHttpServletResponse ask(int slot, String token) throws Exception {
        return ask(user,product(slot),user,ORIGIN,token);
    }

    private void expect(MockHttpServletResponse response, String type, String message) {
        assertThat(response.getStatus()).isEqualTo(200);
        var expected = json.createObjectNode().put("reasonType",type).put("message",message);
        assertThat(json.readTree(response.getContentAsByteArray()).get("data")).isEqualTo(expected);
    }

    private void refuse(MockHttpServletResponse response, int status, String code) {
        assertThat(response.getStatus()).isEqualTo(status);
        assertThat(json.readTree(response.getContentAsByteArray()).at("/error/code").asString()).isEqualTo(code);
    }

    private void missing(MockHttpServletResponse response) { refuse(response,404,"REASON_NOT_FOUND"); }

    private String state() {
        return db.queryForObject("""
                SELECT jsonb_build_object('user',(SELECT to_jsonb(u) FROM preference.user_preference u WHERE user_id=x.id),
                  'session',(SELECT jsonb_agg(to_jsonb(h)) FROM preference.swipe_session h WHERE user_id=x.id),
                  'slots',(SELECT jsonb_agg(to_jsonb(l) ORDER BY slot_no) FROM preference.swipe_slot l WHERE session_id=x.id),
                  'actions',(SELECT count(*) FROM preference.swipe_action WHERE user_id=x.id),
                  'receipts',(SELECT count(*) FROM preference.command_receipt WHERE user_id=x.id),
                  'journal',(SELECT count(*) FROM preference.preference_change_journal WHERE user_id=x.id),
                  'days',(SELECT count(*) FROM preference.general_activity_day WHERE user_id=x.id))::text
                  FROM (SELECT ?::text AS id) x
                """,String.class,user);
    }

    @Test
    void returnsFrozenLineWithoutChangingAnything() throws Exception {
        missing(ask(1,token(1)));
        show(token(1));
        String before = state();
        for (int i=0; i<3; i++) expect(ask(1,token(1)),"ATTRIBUTE",LINE);
        missing(ask(1,"other"));
        assertThat(state()).isEqualTo(before);
        // 노출 뒤에 배정 정보가 달라져도 노출 때 동결한 근거만 쓴다.
        assign(1,"{selection,message}","\"바뀐 문구\"");
        expect(ask(1,token(1)),"ATTRIBUTE",LINE);
    }

    @Test
    void rejectsOtherUserProductSessionVersionAndToken() throws Exception {
        show(token(1));
        String other = UUID.randomUUID().toString();
        member(other);
        missing(ask(other,product(1),user,ORIGIN,token(1)));
        missing(ask(user,product(2),user,ORIGIN,token(1)));
        missing(ask(user,product(1),other,ORIGIN,token(1)));
        missing(ask(user,product(1),user,"101",token(1)));
        for (String token : new String[]{null,""," ",token(2),token(1)+" x"}) missing(ask(1,token));
        // 아직 표시하지 않은 다음 카드와 선취 카드
        missing(ask(2,token(2)));
        missing(ask(3,token(3)));
        var twice = mvc.perform(reason(product(1)).header("X-User-Id",user).param("sessionId",user)
                .param("snapshotVersion",ORIGIN).header("Origin-Token",token(1),token(1))).andReturn().getResponse();
        missing(twice);
        expect(ask(1,token(1)),"ATTRIBUTE",LINE);
    }

    @Test
    void separatesAuthenticationAndInputErrors() throws Exception {
        show(token(1));
        var anonymous = mvc.perform(reason(product(1))).andReturn().getResponse();
        refuse(anonymous,401,"UNAUTHORIZED");
        assertThat(anonymous.getHeader("Cache-Control")).isEqualTo("no-store");
        for (String version : List.of("","-1","01","1.0","abc")) refuse(ask(user,product(1),user,version,token(1)),400,"VALIDATION_ERROR");
        refuse(ask(user,product(1)," ",ORIGIN,token(1)),400,"VALIDATION_ERROR");
        refuse(ask(user,"p".repeat(65),user,ORIGIN,token(1)),400,"VALIDATION_ERROR");
        for (var request : List.of(reason(product(1)), reason(product(1)).param("sessionId",user),
                reason(product(1)).param("snapshotVersion",ORIGIN),
                reason(product(1)).param("sessionId",user,user).param("snapshotVersion",ORIGIN),
                // 토큰은 URL로 받지 않는다.
                reason(product(1)).param("sessionId",user).param("snapshotVersion",ORIGIN).param("originToken",token(1)))) {
            refuse(mvc.perform(request.header("X-User-Id",user).header("Origin-Token",token(1))).andReturn().getResponse(),
                    400,"VALIDATION_ERROR");
        }
        db.update("INSERT INTO preference.privacy_operation(withdrawal_request_id,user_id,source_lifecycle_key,state) VALUES (?,?,?,'BLOCKED')",
                user,user,user);
        refuse(ask(1,token(1)),401,"UNAUTHORIZED");
    }

    @ParameterizedTest
    @CsvSource({"EXPLORE,EXPLORE,POPULAR_RANK","EXPLORE,PERSONAL,PERSONALIZED_FALLBACK","PERSONAL,PERSONAL,PERSONAL_RANK"})
    void explorationFallbackAndUnreviewedAttributeHaveNoLine(String requested, String actual, String reason) throws Exception {
        if ("EXPLORE".equals(requested)) {
            db.update("UPDATE preference.swipe_session SET navigation_state=navigation_state||'{\"personalPosition\":3}' WHERE session_id=?",user);
            assign(1,"{selection,ordinal}","4");
        }
        assign(1,"{actualType}","\""+actual+"\"");
        assign(1,"{card,requestedSlotType}","\""+requested+"\"");
        assign(1,"{card,reasonAvailable}","false");
        assign(1,"{selection,requestedType}","\""+requested+"\"");
        assign(1,"{selection,actualType}","\""+actual+"\"");
        assign(1,"{selection,selectionReason}","\""+reason+"\"");
        assign(1,"{selection,reasonType}","\"NONE\"");
        assign(1,"{selection,message}","null");
        show(token(1));
        expect(ask(1,token(1)),"NONE",null);
        missing(ask(user,product(1),user,"101",token(1)));
    }

    @Test
    void popularCardHasNoLine() throws Exception {
        db.update("UPDATE preference.swipe_session SET mode='POPULAR' WHERE session_id=?",user);
        db.update("UPDATE preference.swipe_slot SET delivery_context=(delivery_context-'selection')||'{\"actualType\":\"POPULAR\"}' WHERE session_id=?",user);
        show(token(1));
        expect(ask(1,token(1)),"NONE",null);
        missing(ask(user,product(1),user,"101",token(1)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{firstExposure,selection,message}","{firstExposure,selection,contribution}",
            "{firstExposure,selection,attributeId}","{firstExposure,selection,productId}","{firstExposure,selection,catalogVersion}",
            "{firstExposure,selection,dictionaryVersion}","{firstExposure,selection,actualType}","{firstExposure,selection,templateVersion}",
            "{firstExposure,snapshotVersion}","{firstExposure,catalogVersion}","{countedExposureId}","{writerId}","{firstExposure,selection}"})
    void damagedEvidenceIsNotReportedAsNoReason(String path) throws Exception {
        show(token(1));
        db.update("UPDATE preference.swipe_slot SET delivery_context=delivery_context #- ?::text[] WHERE session_id=? AND slot_no=1",path,user);
        missing(ask(1,token(1)));
    }

    @Test
    void swipeKeepsProofAndUndoMovesItToTheRestoredToken() throws Exception {
        show(token(1));
        String pending = swipe(0,1,token(1)).get("pendingActionId").asString();
        expect(ask(1,token(1)),"ATTRIBUTE",LINE);
        show(token(2));
        var undo = command(1).put("cardToken",token(2)).put("pendingActionId",pending);
        String restored = send(post("/api/v1/home/swipes/undo"),undo,200).at("/restoredCard/cardToken").asString();
        missing(ask(1,token(1)));
        String before = state();
        expect(ask(1,restored),"ATTRIBUTE",LINE);
        // 되돌리기 전에 이미 본 다음 카드는 원래 토큰을 유지한다.
        expect(ask(2,token(2)),"ATTRIBUTE",LINE);
        assertThat(state()).isEqualTo(before);
    }

    @Test
    void takeoverRevokesTokensOfThePreviousWriter() throws Exception {
        show(token(1));
        swipe(0,1,token(1));
        show(token(2));
        var resumed = send(put("/api/v1/home/sessions/current/scope"),command(1).put("mode","PERSONAL"),200);
        assertThat(resumed.at("/cards/0/cardToken").asString()).isEqualTo(token(2));
        expect(ask(2,token(2)),"ATTRIBUTE",LINE);
        var taken = send(put("/api/v1/home/sessions/current/scope"),command(2).put("mode","PERSONAL").put("takeover",true),200);
        String token = taken.at("/cards/0/cardToken").asString();
        expect(ask(2,token),"ATTRIBUTE",LINE);
        missing(ask(2,token(2)));
        missing(ask(1,token(1)));
    }

    @Test
    void resetInvalidatesEveryToken() throws Exception {
        show(token(1));
        send(post("/api/v1/preferences/me/reset"),json.createObjectNode().put("commandId",UUID.randomUUID().toString())
                .put("expectedEpoch","0"),200);
        missing(ask(1,token(1)));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "UPDATE preference.swipe_session SET status='CLOSED' WHERE user_id=?",
            "UPDATE preference.user_preference SET session_generation=1 WHERE user_id=?",
            "UPDATE preference.user_preference SET preference_epoch=1 WHERE user_id=?",
            "UPDATE preference.swipe_slot SET slot_state='INVALIDATED' WHERE session_id=?",
            "UPDATE preference.swipe_slot SET slot_state='CANCELLED' WHERE session_id=?"})
    void endedSessionOrInvalidatedCardIsRefused(String change) throws Exception {
        show(token(1));
        db.update(change,user);
        missing(ask(1,token(1)));
    }

    @ParameterizedTest
    @CsvSource({"ALLERGEN,MILK,false","ALLERGEN,EGG,true","INGREDIENT,egg,false","PRODUCT,1,false","PRODUCT,2,true"})
    void currentSafetyOverridesTheFrozenLine(String type, String target, boolean allowed) throws Exception {
        show(token(1));
        String id = type.equals("PRODUCT") ? product(Integer.parseInt(target)) : target;
        db.update("""
                INSERT INTO preference.user_constraint(constraint_id,user_id,source_type,target_type,target_id,display_name,status,
                    mapping_status,mapping_dictionary_version)
                VALUES (?,?,'DIRECT',?,?,'제외','ACTIVE',?,?)
                """,user,user,type,id,type.equals("ALLERGEN") ? "MAPPED" : null,type.equals("ALLERGEN") ? "ADR-0001-2026-12-18-FINAL" : null);
        if (type.equals("ALLERGEN")) db.update("UPDATE preference.onboarding SET allergy_selection_status='SELECTED' WHERE user_id=?",user);
        if (allowed) expect(ask(1,token(1)),"ATTRIBUTE",LINE);
        else missing(ask(1,token(1)));
    }

    @Test
    void cannotEatFeedbackHidesTheLineAtOnce() throws Exception {
        show(token(1));
        send(post("/api/v1/home/dislike-feedbacks"),command(0).put("cardToken",token(1)).put("productId",product(1))
                .put("reason","CANNOT_EAT"),202);
        missing(ask(1,token(1)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"is_sold_out=true","recommendable=false","deleted_at=now()","source_revision=2",
            "source_payload=source_payload-'recommendationV2'"})
    void unavailableProductIsRefused(String change) throws Exception {
        show(token(1));
        db.update("UPDATE preference.product_snapshot SET "+change+" WHERE product_id=?",product(1));
        missing(ask(1,token(1)));
    }

    /** 카드 응답에는 카드별 판이 없다. 세션 판이 바뀌면 화면이 원노출 판을 따로 기억해야 한다. */
    @Test
    void sessionVersionChangeKeepsOriginVersionAndRefusesTheNewOne() throws Exception {
        show(token(1));
        db.update("UPDATE preference.swipe_slot SET slot_state='CANCELLED' WHERE session_id=? AND slot_no=3",user);
        db.update("UPDATE preference.swipe_slot SET delivery_context=delivery_context-'nextSlotNo' WHERE session_id=? AND slot_no=2",user);
        slotProduct(4);
        var card = json.createObjectNode().put("productId",product(4)).put("name","food").put("price",1200).put("soldOut",false)
                .put("rating",4).put("reviewCount",3).put("requestedSlotType","PERSONAL").put("slotType","PERSONAL")
                .put("relaxationLevel",0).put("reasonAvailable",false);
        card.putArray("imageUrls").add("food.jpg");
        card.putArray("ingredients");
        when(supply.load(any())).thenReturn(Optional.of(new HomeSupply.Batch(200,"v1","5.11",List.of(card),null,false)));
        var page = mvc.perform(get("/api/v1/home/cards").header("X-User-Id",user).param("sessionId",user)
                .param("scopeGeneration","0").param("cursor","after2")).andExpect(status().isOk()).andReturn().getResponse();
        assertThat(json.readTree(page.getContentAsByteArray()).at("/data/snapshotVersion").asString()).isEqualTo("200");
        // 다시 접속하면 같은 카드가 새 세션 판 아래에 내려온다.
        var resumed = send(put("/api/v1/home/sessions/current/scope"),command(0).put("mode","PERSONAL"),200);
        assertThat(resumed.at("/cards/0/cardToken").asString()).isEqualTo(token(1));
        assertThat(resumed.get("snapshotVersion").asString()).isEqualTo("200");
        assertThat(resumed.at("/cards/0").has("snapshotVersion")).isFalse();

        expect(ask(user,product(1),user,ORIGIN,token(1)),"ATTRIBUTE",LINE);
        missing(ask(user,product(1),user,"200",token(1)));
        // 판이 바뀐 뒤에 처음 표시한 이전 판 카드도 배정된 판을 따른다.
        swipe(1,1,token(1));
        show(token(2));
        expect(ask(user,product(2),user,ORIGIN,token(2)),"ATTRIBUTE",LINE);
        missing(ask(user,product(2),user,"200",token(2)));
    }

    private void slotProduct(int i) {
        db.update("""
                INSERT INTO preference.product_snapshot(product_id,name,catalog_version,source_revision,price_krw,source_payload)
                SELECT ?,name,catalog_version,source_revision,price_krw,
                       jsonb_set(source_payload,'{recommendationV2,productId}',to_jsonb(?::text))
                  FROM preference.product_snapshot WHERE product_id=?
                """,product(i),product(i),product(1));
    }

    @Test
    void storageFailureIsNotReportedAsMissing() throws Exception {
        show(token(1));
        db.execute("ALTER TABLE preference.swipe_slot RENAME TO swipe_slot_away");
        try {
            refuse(ask(1,token(1)),503,"REASON_UNAVAILABLE");
        } finally {
            db.execute("ALTER TABLE preference.swipe_slot_away RENAME TO swipe_slot");
        }
        expect(ask(1,token(1)),"ATTRIBUTE",LINE);
    }
}
