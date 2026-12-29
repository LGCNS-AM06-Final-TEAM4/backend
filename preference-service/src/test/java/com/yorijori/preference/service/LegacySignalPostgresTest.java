package com.yorijori.preference.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.yorijori.preference.repository.CatalogReplicaRepository.Applied;
import com.yorijori.preference.repository.CombinationContextRepository;
import com.yorijori.preference.repository.HomeRepository;
import com.yorijori.preference.repository.ProfileRepository;
import java.time.LocalDate;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** 사전 전환 뒤 이전 판 행동이 섞인 원장의 계산. 기본 적용 사전은 d2, 구 사전은 d1이다. */
@SpringBootTest(properties = {
        "preference.home.approved-dictionary=d2", "preference.home.approved-safety-metadata=v1",
        "INTERNAL_API_KEY=test-only", "spring.cloud.config.enabled=false", "eureka.client.enabled=false",
        "spring.datasource.password=test-only", "spring.data.redis.password=test-only",
        "management.health.redis.enabled=false"
})
@Testcontainers(disabledWithoutDocker = true)
@Tag("postgres")
class LegacySignalPostgresTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:18-alpine")
            .withUrlParam("currentSchema", "preference");

    @Autowired JdbcTemplate db;
    @Autowired JsonMapper json;
    @Autowired PersonalPlanner planner;
    @Autowired SwipeService swipe;
    @Autowired CombinationContextService context;
    @Autowired ActivityService activity;
    @Autowired CombinationContextRepository signals;
    @Autowired HomeRepository home;
    @Autowired ProfileRepository profiles;
    @Autowired ProfileService safety;
    final String user = UUID.randomUUID().toString();
    private int ord;
    private int change;

    @BeforeEach
    void setup() {
        db.update("INSERT INTO preference.user_preference(user_id,personalization_unlocked) VALUES (?,true)", user);
        db.update("""
                INSERT INTO preference.onboarding(user_id,questionnaire_version,usage_contexts,favorite_food_ids,
                       allergy_selection_status,completed_at) VALUES (?,'v1','[]','[]','NONE',now())
                """, user);
        db.update("""
                INSERT INTO preference.swipe_session(session_id,user_id,generation,scope_key,mode,status)
                VALUES (?,?,0,'ALL','POPULAR','ACTIVE')
                """, user, user);
        dictionary("d2");
    }

    private void dictionary(String version) {
        db.update("""
                INSERT INTO preference.catalog_replica_state(catalog_version,dictionary_version,manifest_hash)
                VALUES ('rec-'||?,?,'hash') ON CONFLICT (singleton) DO UPDATE
                SET catalog_version=excluded.catalog_version,dictionary_version=excluded.dictionary_version
                """, version, version);
        ReflectionTestUtils.setField(swipe, "dictionary", version);
        ReflectionTestUtils.setField(context, "approvedDictionary", version);
    }

    /** 원장과 저널을 실제 쓰기와 같은 순번으로 남긴다. day는 2026-12-01부터의 일수다. */
    private String act(String type, String dictionary, int day) {
        String id = UUID.randomUUID().toString();
        if ("WISH".equals(type)) {
            db.update("""
                    INSERT INTO preference.wishlist_event(event_id,user_id,command_id,product_id,event_type,
                        preference_epoch,activity_date,signal,frozen_attribute_ids,dictionary_version,scoring_policy_version)
                    VALUES (?,?,?,'seen','ADD',0,date '2026-12-01'+?,1.5,'["a","b"]',?,'wishlist-taste-e-w04-v1')
                    """, id, user, id, day, dictionary);
            db.update("INSERT INTO preference.wishlist VALUES ('seen',?,?,now(),?)", user, id, change + 1);
            journal("WISH_ADD", id, "{\"eventIds\":[\"" + id + "\"]}");
            return id;
        }
        db.update("""
                INSERT INTO preference.swipe_action(action_id,user_id,session_id,command_id,product_id,preference_epoch,
                    event_ord,action_type,status,occurred_at,activity_date,committed_at,frozen_attribute_ids,
                    dictionary_version,catalog_version,scoring_policy_version,applied_weight,payload,
                    price_krw,department_id,product_type_id)
                VALUES (?,?,?,?,'seen',0,?,?,'CONFIRMED',now(),date '2026-12-01'+?,now(),'["a","b"]',?,?,'5.11',?,'{}',
                    ?,'food','snack')
                """, id, user, user, id, ++ord, type, day, dictionary, "rec-" + dictionary,
                "LIKE".equals(type) ? 1 : "TASTE_DISLIKE".equals(type) ? -1 : 0, "d1".equals(dictionary) ? 7900 : 8900);
        db.update("""
                UPDATE preference.user_preference SET next_event_ord=next_event_ord+1,
                    confirmed_like_count=confirmed_like_count+? WHERE user_id=?
                """, "LIKE".equals(type) ? 1 : 0, user);
        journal("SWIPE", id, "{\"confirmedActionId\":\"" + id + "\"}");
        return id;
    }

    private void journal(String type, String reference, String payload) {
        change++;
        db.update("""
                INSERT INTO preference.preference_change_journal
                  (user_id,preference_epoch,change_ord,authority_revision,change_type,reference_id,payload)
                VALUES (?,0,?,?,?,?,?::jsonb)
                """, user, change, change, type, reference, payload);
        db.update("UPDATE preference.user_preference SET next_change_ord=?,authority_revision=? WHERE user_id=?",
                change + 1, change, user);
    }

    private ObjectNode product(String id, String attribute) {
        var item = (ObjectNode) json.readTree("""
                {"recommendable":true,"saleStatus":"ON_SALE","homeCategoryId":"h","departmentId":"food",
                 "productTypeId":"snack","price":{"amount":9000},"popularityScore":1,"safetyMetadataVersion":"v1",
                 "safetyInfoStatus":"COMPLETE","ingredientInfoStatus":"COMPLETE","ingredientIds":[],"allergenIds":[]}
                """);
        item.put("productId", id).put("subcategoryId", "sub-" + id).putArray("attributeIds").add(attribute);
        return item;
    }

    private Optional<Map<String,ObjectNode>> plan(String dictionary) {
        var items = new TreeMap<String,JsonNode>();
        items.put("p1", product("p1", "a"));
        items.put("p2", product("p2", "z"));
        var view = new CatalogIndex.View(new Applied("rec-" + dictionary, "hash", dictionary), Map.of(), items,
                List.copyOf(items.values()), Map.of());
        var state = home.state(user);
        var query = new HomeSupply.Query(user, "s", state.epoch(), 0, state.revision(), state.constraints(),
                "PERSONAL", null, null, null, null, 2, 0, List.of(), false);
        var profile = profiles.find(user).orElseThrow();
        return planner.plan(query, view, safety.safety(profile, profiles.constraints(user, 0)), List.of());
    }

    @ParameterizedTest
    @ValueSource(strings = {"LIKE", "TASTE_DISLIKE", "PRICE_DISLIKE", "GENERAL_MODAL", "WISH"})
    void oneLegacySignalNeitherStopsSupplyNorChangesScores(String type) {
        for (int i = 0; i < 10; i++) act("LIKE", "d2", i);
        var expected = plan("d2").orElseThrow();
        assertThat(expected.get("p1").get("behavior").asDouble()).isPositive();

        act(type, "d1", 20);

        var actual = plan("d2");
        assertThat(actual).as("구 사전 %s 1건", type).isPresent();
        for (var id : expected.keySet()) {
            for (var field : List.of("score", "behavior", "pricePenalty", "modalSimilarity")) {
                assertThat(actual.get().get(id).get(field)).as(field).isEqualTo(expected.get(id).get(field));
            }
        }
        assertThat(signals.signals(user, 0, "d2").excluded()).containsExactly(Map.entry(type, 1L));
        var body = body();
        assertThat(body.at("/generalPreference/attributeWeights/0/weight").asDouble())
                .isEqualTo(expected.get("p1").get("behavior").asDouble());
        assertThat(body.at("/generalPreference/activityDates").toString()).doesNotContain("2026-12-21");
        assertThat(body.at("/pricePreference/status").asString()).isEqualTo("EMPTY");
        assertThat(body.at("/generalModalPreference/status").asString()).isEqualTo("EMPTY");
        assertThat(body.at("/versions/referencedDictionaryVersions").toString()).isEqualTo("[\"d2\"]");
    }

    private JsonNode body() {
        return json.valueToTree(context.read(user).orElseThrow().body());
    }

    private JsonNode checkpoint() {
        return json.readTree(db.queryForObject(
                "SELECT state FROM preference.preference_checkpoint WHERE user_id=?", String.class, user));
    }

    private List<String> days(String channel) {
        return db.queryForList("SELECT activity_date||' '||bucket_payload FROM preference." + channel
                + "_activity_day WHERE user_id=? ORDER BY activity_date", String.class, user);
    }

    private List<List<String>> days() {
        return List.of(days("general"), days("price"), days("modal"));
    }

    private void forgetDerived() {
        for (var table : List.of("general_activity_day", "price_activity_day", "modal_activity_day",
                "product_day_contribution", "preference_checkpoint")) {
            db.update("DELETE FROM preference." + table + " WHERE user_id=?", user);
        }
    }

    private String ledger() {
        return db.queryForObject("""
                SELECT jsonb_build_array(
                  (SELECT jsonb_agg(to_jsonb(s) ORDER BY event_ord) FROM preference.swipe_action s WHERE user_id=u.user_id),
                  (SELECT jsonb_agg(to_jsonb(e) ORDER BY event_id) FROM preference.wishlist_event e WHERE user_id=u.user_id),
                  (SELECT jsonb_agg(to_jsonb(w) ORDER BY product_id) FROM preference.wishlist w WHERE user_id=u.user_id),
                  (SELECT jsonb_agg(to_jsonb(j) ORDER BY change_ord) FROM preference.preference_change_journal j
                    WHERE user_id=u.user_id),
                  to_jsonb(u))::text FROM preference.user_preference u WHERE user_id=?
                """, String.class, user);
    }

    @Test
    void eachChannelPicksSevenDaysAfterDroppingLegacySignals() {
        for (var type : List.of("LIKE", "PRICE_DISLIKE", "GENERAL_MODAL")) {
            for (int i = 1; i <= 8; i++) {
                act(type, "d2", i * 2);
                act(type, "d1", i * 2 + 1);
            }
            // 같은 날에 두 판이 섞여도 현재 판의 관측만 남는다.
            act(type, "d1", 16);
        }
        var expected = java.util.stream.IntStream.rangeClosed(2, 8)
                .mapToObj(i -> LocalDate.of(2026, 12, 1).plusDays(i * 2).toString()).toList();
        var body = body();
        for (var path : List.of("/generalPreference/activityDates", "/pricePreference/activityDates",
                "/generalModalPreference/activityDates")) {
            assertThat(body.at(path).valueStream().map(JsonNode::asString).toList()).as(path).isEqualTo(expected);
        }
        assertThat(body.at("/generalPreference/dailyBuckets/6/likeCount").asString()).isEqualTo("1");
        assertThat(signals.signals(user, 0, "d2").excluded())
                .isEqualTo(Map.of("LIKE", 9L, "PRICE_DISLIKE", 9L, "GENERAL_MODAL", 9L));
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void excludingEverythingKeepsUnlockLikesAndLedger(CapturedOutput output) {
        for (int i = 0; i < 10; i++) act("LIKE", "d1", i);
        for (var type : List.of("TASTE_DISLIKE", "PRICE_DISLIKE", "GENERAL_MODAL", "WISH")) act(type, "d1", 3);
        String before = ledger();

        activity.rebuild(user, 0);

        assertThat(plan("d2").orElseThrow()).hasSize(2).allSatisfy((id, card) ->
                assertThat(card.get("score").asDouble()).isZero());
        var body = body();
        assertThat(body.at("/generalPreference/status").asString()).isEqualTo("EMPTY");
        assertThat(body.at("/personalization/personalizationUnlocked").asBoolean()).isTrue();
        assertThat(body.at("/personalization/confirmedLikeCount").asString()).isEqualTo("10");
        assertThat(body.at("/versions/throughEventOrd").asString()).isEqualTo("13");
        assertThat(body.at("/wishlist/items/0/productId").asString()).isEqualTo("seen");
        assertThat(days()).allSatisfy(rows -> assertThat(rows).isEmpty());
        assertThat(ledger()).isEqualTo(before);
        assertThat(output.getAll()).contains("source=CHECKPOINT dictionary=d2 excluded="
                + "{GENERAL_MODAL=1, LIKE=10, PRICE_DISLIKE=1, TASTE_DISLIKE=1, WISH=1}").doesNotContain(user);
    }

    @Test
    void switchingDictionaryAndBackNeverReusesTheOtherBuckets() {
        // 모든 날짜가 겹치고 전환 사이에 새 행동이 없어, 판을 구별하지 않으면 이전 집계를 그대로 재사용한다.
        dictionary("d1");
        for (int i = 0; i < 3; i++) {
            for (var type : List.of("LIKE", "PRICE_DISLIKE", "GENERAL_MODAL")) {
                act(type, "d1", i);
                act(type, "d2", i);
            }
            act("TASTE_DISLIKE", "d2", i);
        }
        act("WISH", "d1", 1);
        String before = ledger();
        activity.rebuild(user, 0);
        var original = checkpoint();
        var originalDays = days();
        assertThat(original.get("dictionaryVersion").asString()).isEqualTo("d1");

        dictionary("d2");
        activity.rebuild(user, 0);
        var switched = checkpoint();
        assertThat(switched.get("dictionaryVersion").asString()).isEqualTo("d2");
        assertThat(switched.at("/generalDays/0/bucket/tasteDislikeCount").asString()).isEqualTo("1");
        assertThat(days()).doesNotContainAnyElementsOf(originalDays);
        forgetDerived();
        activity.rebuild(user, 0);
        assertThat(checkpoint()).isEqualTo(switched);

        dictionary("d1");
        activity.rebuild(user, 0);
        assertThat(checkpoint()).isEqualTo(original);
        assertThat(days()).isEqualTo(originalDays);
        assertThat(ledger()).isEqualTo(before);
    }

    @Test
    void checkpointWithoutDictionaryIsOnlyASequenceBase() {
        act("LIKE", "d1", 0);
        act("LIKE", "d2", 0);
        activity.rebuild(user, 0);
        var expected = checkpoint();
        // 배포 전 체크포인트: 사전 기록이 없고 두 판을 합친 집계를 담고 있다.
        db.update("""
                UPDATE preference.preference_checkpoint SET state=payload || jsonb_build_object('checksum',
                    encode(sha256(convert_to(payload::text,'UTF8')),'hex'))
                FROM (SELECT jsonb_set(state-'checksum'-'dictionaryVersion','{generalDays,0,bucket,likeCount}','"2"')
                      AS payload FROM preference.preference_checkpoint WHERE user_id=?) legacy WHERE user_id=?
                """, user, user);
        activity.rebuild(user, 0);
        assertThat(checkpoint()).isEqualTo(expected);
    }

    @Test
    void switchingDictionaryStillRejectsBrokenSequence() {
        dictionary("d1");
        act("LIKE", "d1", 0);
        activity.rebuild(user, 0);
        var saved = checkpoint();
        dictionary("d2");
        for (var column : List.of("next_event_ord", "next_change_ord")) {
            db.update("UPDATE preference.user_preference SET " + column + "=3 WHERE user_id=?", user);
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> activity.rebuild(user, 0))
                    .isInstanceOf(IllegalStateException.class);
            assertThat(checkpoint()).isEqualTo(saved);
            db.update("UPDATE preference.user_preference SET " + column + "=2 WHERE user_id=?", user);
        }
    }

    @Test
    void incrementalRefreshMatchesContextAndFullRebuildAcrossSwitches() {
        var types = List.of("LIKE", "TASTE_DISLIKE", "PRICE_DISLIKE", "GENERAL_MODAL", "LIKE");
        for (int i = 0; i < 100; i++) {
            // 체크포인트 갱신 주기(32)와 어긋난 시점에 d2→d1→d2로 바꾼다.
            if (i == 40) dictionary("d1");
            if (i == 75) dictionary("d2");
            if (i == 50) act("WISH", "d1", 9);
            act(types.get(i % 5), i % 3 == 0 ? "d1" : "d2", i / 8);
            activity.refresh(user);
            var body = body();
            var general = db.queryForList("SELECT bucket_payload FROM preference.general_activity_day "
                    + "WHERE user_id=? ORDER BY activity_date", String.class, user).stream().map(json::readTree).toList();
            assertThat(general).as("%d번째", i).isEqualTo(
                    body.at("/generalPreference/dailyBuckets").valueStream().toList());
        }
        assertThat(checkpoint().get("dictionaryVersion").asString()).isEqualTo("d2");
        var incremental = days();
        assertThat(incremental).allSatisfy(rows -> assertThat(rows).isNotEmpty());
        assertThat(plan("d2").orElseThrow().get("p1").get("behavior").asDouble())
                .isEqualTo(body().at("/generalPreference/attributeWeights/0/weight").asDouble());
        activity.rebuild(user, 0);
        assertThat(days()).isEqualTo(incremental);
        forgetDerived();
        activity.rebuild(user, 0);
        assertThat(days()).isEqualTo(incremental);
    }

    @ParameterizedTest
    @CsvSource({
            "d2,d2,0.75", // LIKE 1 + 찜 초과분 0.5
            "d1,d2,0.75", // 제외된 LIKE는 중복이 아니므로 찜 1.5 전체
            "d2,d1,0.5",  // 제외된 찜은 더하지 않음
    })
    void wishOverlapCountsCompatibleLikesOnly(String like, String wish, String positive) {
        act("LIKE", like, 0);
        act("WISH", wish, 0);
        assertThat(body().at("/generalPreference/dailyBuckets/0/attributeStats/0/positive").asString()).isEqualTo(positive);
    }

    @Test
    void legacySafetyExclusionStillBlocksProduct() {
        for (int i = 0; i < 10; i++) act("LIKE", "d2", i);
        String id = act("CANNOT_EAT", "d1", 0);
        db.update("""
                INSERT INTO preference.user_constraint(constraint_id,user_id,source_type,target_type,target_id,
                       display_name,status,preference_epoch,source_action_id)
                VALUES (?,?,'SWIPE','PRODUCT','p1','food','ACTIVE',0,?)
                """, id, user, id);
        assertThat(plan("d2").orElseThrow()).containsOnlyKeys("p2");
        assertThat(body().at("/safety/confirmedExclusions/0/targetId").asString()).isEqualTo("p1");
        assertThat(signals.signals(user, 0, "d2").excluded()).isEmpty();
    }

    @Test
    void withoutAppliedDictionaryNothingIsCompatibleUntilItReturns() {
        act("LIKE", "d2", 0);
        activity.rebuild(user, 0);
        var saved = checkpoint();
        db.update("DELETE FROM preference.catalog_replica_state");
        activity.rebuild(user, 0);
        assertThat(checkpoint().has("dictionaryVersion")).isFalse();
        assertThat(days("general")).isEmpty();
        dictionary("d2");
        activity.rebuild(user, 0);
        assertThat(checkpoint()).isEqualTo(saved);
    }
}
