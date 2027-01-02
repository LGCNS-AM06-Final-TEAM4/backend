package com.yorijori.preference.repository;

import com.yorijori.preference.repository.SwipeRepository.Session;
import com.yorijori.preference.repository.SwipeRepository.Slot;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

@Repository
@RequiredArgsConstructor
public class HomeRepository {
    private final JdbcTemplate db;
    private final JsonMapper json;

    public record State(String user, long epoch, long revision, long generation, long constraints, long likes,
                        boolean unlocked, boolean modalPending) {}
    public record Category(String categoryId, String name, int order) {}
    public record Guide(String token, boolean shown, String terminal) {}

    public State state(String user) {
        return db.queryForObject("""
                SELECT preference_epoch,authority_revision,session_generation,constraint_version,
                    confirmed_like_count,personalization_unlocked,NOT EXISTS (
                      SELECT 1 FROM preference.user_guide_history WHERE user_id=? AND source_lifecycle_key=?
                       AND guide_code='FIRST_UNLOCK_MODAL' AND (shown_at IS NOT NULL OR terminal_at IS NOT NULL))
                  FROM preference.user_preference WHERE user_id=?
                """, (r,i) -> new State(user,r.getLong(1),r.getLong(2),r.getLong(3),r.getLong(4),
                r.getLong(5),r.getBoolean(6),r.getBoolean(7)),user,user,user);
    }

    public List<Category> categories() {
        return db.query("""
                WITH categories AS (
                    SELECT p.source_payload->'recommendationV2'->>'categoryId' AS id,
                           p.source_payload->'recommendationV2'->>'categoryName' AS name
                      FROM preference.product_snapshot p JOIN preference.catalog_replica_state r
                        ON r.catalog_version=p.source_payload->'recommendationV2'->>'catalogVersion'
                     WHERE p.deleted_at IS NULL
                )
                SELECT id,min(name) FROM categories
                 WHERE length(trim(id)) BETWEEN 1 AND 64 AND id<>'ALL' AND length(trim(name))>0
                 GROUP BY id HAVING count(DISTINCT name)=1 ORDER BY 2,1
                """, (r,i) -> new Category(r.getString(1),r.getString(2),i+1));
    }

    public void receipt(State u, String command, String hash, String operation, JsonNode body) {
        var result = json.createObjectNode().put("status",200).put("operation",operation).put("version",1);
        result.set("body",body);
        db.update("""
                INSERT INTO preference.command_receipt(command_id,user_id,request_hash,preference_epoch,response_payload)
                VALUES (?,?,?,?,?::jsonb)
                """,command,u.user(),hash,u.epoch(),result.toString());
    }

    public void unlockGuides(String user) {
        ensureGuide(user,"FIRST_UNLOCK_MODAL");
        ensureGuide(user,"TASTE_TAB_COACHMARK");
    }

    // Identity의 계정 UUID를 사용한다. 취향 초기화로 바뀌는 epoch는 수명 키가 아니다.
    public void ensureGuide(String user, String code) {
        db.update("""
                INSERT INTO preference.user_guide_history(user_id,source_lifecycle_key,guide_code)
                VALUES (?,?,?) ON CONFLICT DO NOTHING
                """,user,user,code);
    }

    public Optional<Guide> guide(String user, String code) {
        return db.query("""
                SELECT claim_token,shown_at IS NOT NULL,terminal_action FROM preference.user_guide_history
                 WHERE user_id=? AND source_lifecycle_key=? AND guide_code=? FOR UPDATE
                """,(r,i) -> new Guide(r.getString(1),r.getBoolean(2),r.getString(3)),user,user,code).stream().findFirst();
    }

    public void claim(String user, String code, String token) {
        db.update("""
                UPDATE preference.user_guide_history SET claim_token=?,claimed_at=now()
                 WHERE user_id=? AND source_lifecycle_key=? AND guide_code=? AND claim_token IS NULL
                """,token,user,user,code);
    }

    public void recordGuide(String user, String token, String action) {
        if ("SHOWN".equals(action)) {
            db.update("""
                    UPDATE preference.user_guide_history SET shown_at=COALESCE(shown_at,now())
                     WHERE user_id=? AND claim_token=?
                    """,user,token);
        } else {
            db.update("""
                    UPDATE preference.user_guide_history SET terminal_action=?,terminal_at=now()
                     WHERE user_id=? AND claim_token=? AND terminal_at IS NULL
                    """,action,user,token);
        }
    }

    public void updateSnapshot(Session s, long version) {
        db.update("UPDATE preference.swipe_session SET snapshot_revision=?,navigation_state=?::jsonb WHERE session_id=?",
                version,s.nav().toString(),s.id());
    }

    public void cancelReady(String session) {
        db.update("""
                UPDATE preference.swipe_slot SET slot_state='CANCELLED'
                WHERE session_id=? AND slot_state='READY' AND exposed_at IS NULL
                """,session);
    }

    public boolean invalidateTail(String user, boolean personalOnly) {
        return db.update("""
                UPDATE preference.swipe_session
                SET navigation_state=navigation_state || '{"refreshTail": true}'::jsonb
                WHERE user_id=? AND status='ACTIVE' AND navigation_state IS NOT NULL
                  AND (NOT ? OR mode='PERSONAL')
                """,user,personalOnly)>0;
    }

    public void navigate(String session, ObjectNode nav) {
        db.update("UPDATE preference.swipe_session SET navigation_state=?::jsonb WHERE session_id=?",
                nav.toString(),session);
    }

    public record Seen(String product, String home, String subcategory) {}

    // 모드를 전환해도 같은 세션의 실제 노출과 당시 분류를 유지한다.
    public List<Seen> seen(String user, long epoch, String session) {
        return db.query("""
                SELECT l.product_id,
                       l.delivery_context #>> '{firstExposure,selection,homeCategoryId}',
                       l.delivery_context #>> '{firstExposure,selection,subcategoryId}'
                  FROM preference.swipe_slot l
                  JOIN preference.recommendation_snapshot n USING(snapshot_id,session_id)
                 WHERE n.user_id=? AND n.preference_epoch=? AND l.session_id=? AND l.exposed_at IS NOT NULL
                 ORDER BY l.slot_no
                """, (rs,i) -> new Seen(rs.getString(1), rs.getString(2), rs.getString(3)), user,epoch,session);
    }

    public void expose(Session s, Slot slot) {
        db.update("""
                UPDATE preference.swipe_slot SET exposed_at=now(),slot_state='EXPOSED',delivery_context=?::jsonb
                WHERE session_id=? AND slot_no=? AND exposed_at IS NULL
                """,slot.context().toString(),s.id(),slot.no());
        navigate(s.id(),s.nav());
    }

    public long viewed(State u, Instant start, Instant end) {
        return db.queryForObject("""
                SELECT count(DISTINCT l.product_id) FROM preference.swipe_slot l
                  JOIN preference.recommendation_snapshot n USING(snapshot_id,session_id)
                 WHERE n.user_id=? AND n.preference_epoch=? AND l.exposed_at>=? AND l.exposed_at<?
                """,Long.class,u.user(),u.epoch(),Timestamp.from(start),Timestamp.from(end));
    }

    public void open(Session s, boolean create) {
        if (create) {
            db.update("UPDATE preference.swipe_session SET status='CLOSED' WHERE user_id=? AND status='ACTIVE'",s.user());
            db.update("""
                    INSERT INTO preference.swipe_session(session_id,user_id,generation,scope_key,mode,status,snapshot_revision)
                    VALUES (?,?,?,?,?,'ACTIVE',?)
                    """,s.id(),s.user(),s.generation(),s.scope(),s.mode(),s.snapshot());
        } else {
            db.update("""
                    UPDATE preference.swipe_session SET generation=?,scope_key=?,mode=?,snapshot_revision=?
                     WHERE session_id=? AND user_id=?
                    """,s.generation(),s.scope(),s.mode(),s.snapshot(),s.id(),s.user());
        }
    }

    public void publish(Session s, long constraints, String snapshot, String catalog, ObjectNode payload) {
        db.update("""
                INSERT INTO preference.recommendation_snapshot(snapshot_id,user_id,session_id,preference_epoch,
                    authority_revision,constraint_version,session_generation,catalog_version,payload)
                VALUES (?,?,?,?,?,?,?,?,?::jsonb)
                """,snapshot,s.user(),s.id(),s.epoch(),s.revision(),constraints,s.generation(),catalog,payload.toString());
    }

    public int firstFree(String id) {
        return db.queryForObject("SELECT COALESCE(max(slot_no),0)+1 FROM preference.swipe_slot WHERE session_id=?",
                Integer.class,id);
    }

    public void assign(String session, int no, String product, String snapshot, ObjectNode ctx) {
        db.update("""
                INSERT INTO preference.swipe_slot(session_id,slot_no,product_id,snapshot_id,slot_state,delivery_context)
                VALUES (?,?,?,?,?,?::jsonb)
                """,session,no,product,snapshot,"MUTABLE".equals(ctx.path("frozenRole").asString()) ? "READY" : "FROZEN",
                ctx.toString());
    }

    public void finish(Session s, String command, boolean confirmed) {
        navigate(s.id(),s.nav());
        db.update("""
                UPDATE preference.user_preference SET session_generation=?,authority_revision=?,
                    confirmed_like_count=?,personalization_unlocked=?,personalization_enabled=?,
                    next_change_ord=next_change_ord+1,next_event_ord=next_event_ord+?,updated_at=now()
                 WHERE user_id=?
                """,s.generation(),s.revision(),s.likes(),s.unlocked(),"PERSONAL".equals(s.mode()),
                confirmed ? 1 : 0,s.user());
        db.update("""
                INSERT INTO preference.preference_change_journal
                  (change_ord,user_id,preference_epoch,authority_revision,change_type,reference_id,payload)
                SELECT next_change_ord-1,user_id,preference_epoch,authority_revision,'SCOPE',?,
                       jsonb_build_object('sessionId',?::text,'generation',?::bigint,'confirmedActionId',?::text)
                  FROM preference.user_preference WHERE user_id=?
                """,command,s.id(),s.generation(),confirmed ? s.nav().required("confirmedActionId").asString() : null,s.user());
    }

    public record Product(String id, String dictionary, JsonNode item) {}

    public List<Product> products(List<String> ids, String catalog) {
        return db.query("""
                SELECT p.product_id,r.dictionary_version,p.source_payload->'recommendationV2'
                FROM preference.product_snapshot p JOIN preference.catalog_replica_state r
                  ON r.catalog_version=p.source_payload->'recommendationV2'->>'catalogVersion'
                WHERE r.catalog_version=? AND p.product_id IN (SELECT jsonb_array_elements_text(?::jsonb))
                  AND p.source_revision::text=p.source_payload->'recommendationV2'->>'productVersion'
                  AND p.deleted_at IS NULL AND p.is_sold_out IS NOT TRUE AND p.recommendable IS NOT FALSE
                  AND p.source_payload->'recommendationV2' IS NOT NULL
                """,(r,i) -> new Product(r.getString(1),r.getString(2),json.readTree(r.getString(3))),
                catalog,json.writeValueAsString(ids));
    }

    /**
     * 추천판을 적용한 뒤 상품 사본이 바뀌어 추천에 쓸 수 없는 상품. 값이 true면 다음 추천판의 재확인을 기다리는 상품이고,
     * false면 삭제·품절·추천 불가로 확정된 상품이다. 전체 상품을 훑으므로 큰 source_payload는 읽지 않고,
     * 추천판의 상품 판은 호출자가 가진 색인으로 비교한다.
     */
    public Map<String,Boolean> blocked(Map<String,JsonNode> items) {
        Map<String,Boolean> result = new HashMap<>();
        db.query("""
                SELECT product_id,source_revision::text,
                       deleted_at IS NULL AND is_sold_out IS NOT TRUE AND recommendable IS NOT FALSE
                  FROM preference.product_snapshot
                """,(RowCallbackHandler) r -> {
            var item = items.get(r.getString(1));
            if (item==null) return;
            boolean sellable = r.getBoolean(3);
            if (!sellable || !r.getString(2).equals(item.path("productVersion").asString(""))) {
                result.put(r.getString(1),sellable);
            }
        });
        return result;
    }

    public boolean validExhaustion(Session s, long constraints) {
        return db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM preference.recommendation_snapshot n
                  JOIN preference.catalog_replica_state r USING(catalog_version)
                 WHERE n.snapshot_id=? AND n.session_id=? AND n.user_id=? AND n.preference_epoch=?
                   AND n.session_generation=? AND n.constraint_version=? AND n.payload->>'exhausted'='true'
                   AND n.payload->>'snapshotVersion'=?)
                """,Boolean.class,s.nav().path("snapshotId").asString(null),s.id(),s.user(),s.epoch(),
                s.generation(),constraints,Long.toString(s.snapshot()));
    }

    public boolean hasStaged(State u) {
        return db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM preference.swipe_action WHERE user_id=? AND preference_epoch=?
                    AND status='STAGED_SAFETY')
                """,Boolean.class,u.user(),u.epoch());
    }
}
