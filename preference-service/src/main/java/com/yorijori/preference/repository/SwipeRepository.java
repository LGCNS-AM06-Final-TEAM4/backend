package com.yorijori.preference.repository;

import com.yorijori.preference.dto.SwipeCommand;
import com.yorijori.preference.dto.SwipeCommand.Operation;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

@Repository
@RequiredArgsConstructor
public class SwipeRepository {
    private final JdbcTemplate jdbc;
    private final JsonMapper json;
    private final ContributionRepository contributions;

    public record Result(int status, JsonNode body) {}
    public record Receipt(String hash, long epoch, Result response) {}
    public record Session(String user, String id, long epoch, long generation, long revision, long snapshot,
                          String scope, String mode, ObjectNode nav, long likes, boolean unlocked, boolean guideEligible) {}
    public record Slot(int no, String product, String snapshot, String state, boolean exposed, ObjectNode context,
                       String catalog, String dictionary, JsonNode item, boolean wished, boolean eligible, boolean versionChanged,
                       String ingredientRelease) {
        public JsonNode exposure() {
            return context.path("firstExposure");
        }
    }
    public record Action(String id, String session, String product, String type, JsonNode payload) {}

    public boolean claim(String user, String key) {
        return jdbc.queryForObject("SELECT pg_try_advisory_xact_lock(hashtextextended(?, 0))",
                Boolean.class, user + "/" + key);
    }

    public Optional<Receipt> receipt(String user, String key) {
        return jdbc.query("""
                SELECT request_hash, preference_epoch, response_payload FROM preference.command_receipt
                WHERE user_id=? AND command_id=?
                """, (rs, i) -> new Receipt(rs.getString(1), rs.getLong(2),
                readResult(rs.getString(3))), user, key).stream().findFirst();
    }

    private Result readResult(String payload) {
        var receipt = json.readTree(payload);
        return new Result(receipt.path("status").asInt(0), receipt.get("body"));
    }

    public Optional<Session> session(String user, SwipeCommand c) {
        return active(user).filter(s -> s.id().equals(c.sessionId())
                && s.generation() == Long.parseLong(c.scopeGeneration()));
    }

    public Optional<Session> active(String user) {
        return jdbc.query("""
                SELECT h.session_id,u.preference_epoch, h.generation, u.authority_revision, h.snapshot_revision,
                       h.scope_key, h.mode, h.navigation_state, u.confirmed_like_count, u.personalization_unlocked,
                       NOT EXISTS (SELECT 1 FROM preference.user_guide_history g WHERE g.user_id=u.user_id AND g.source_lifecycle_key=u.user_id
                         AND g.guide_code='FIRST_UNLOCK_MODAL' AND (g.shown_at IS NOT NULL OR g.terminal_at IS NOT NULL))
                  FROM preference.swipe_session h JOIN preference.user_preference u USING (user_id)
                 WHERE h.user_id=? AND h.status='ACTIVE' AND h.generation=u.session_generation
                   AND jsonb_typeof(h.navigation_state)='object'
                 FOR UPDATE OF h
                """, (rs, i) -> new Session(user, rs.getString(1), rs.getLong(2), rs.getLong(3), rs.getLong(4),
                rs.getLong(5), rs.getString(6), rs.getString(7), json.readValue(rs.getString(8), ObjectNode.class),
                rs.getLong(9), rs.getBoolean(10), rs.getBoolean(11)), user).stream().findFirst();
    }

    public Optional<Slot> slot(Session s, int no) {
        return jdbc.query("""
                SELECT l.product_id,l.snapshot_id,l.slot_state,l.exposed_at IS NOT NULL,l.delivery_context,
                       n.catalog_version,r.dictionary_version,p.source_payload->'recommendationV2',
                       EXISTS (SELECT 1 FROM preference.wishlist w WHERE w.user_id=h.user_id
                               AND w.product_id=l.product_id),
                       p.source_payload->'recommendationV2'->>'catalogVersion'=r.catalog_version AND p.deleted_at IS NULL
                       AND p.source_payload->'recommendationV2'->>'productVersion'=p.source_revision::text
                       AND p.is_sold_out IS NOT TRUE AND p.recommendable IS NOT FALSE,
                       p.source_payload->'recommendationV2'->>'catalogVersion' IS DISTINCT FROM n.catalog_version,
                       r.ingredient_release_version
                  FROM preference.swipe_slot l JOIN preference.swipe_session h USING(session_id)
                  JOIN preference.recommendation_snapshot n ON n.snapshot_id=l.snapshot_id
                   AND n.session_id=h.session_id AND n.user_id=h.user_id AND n.session_generation=h.generation
                  LEFT JOIN preference.catalog_replica_state r ON r.catalog_version=n.catalog_version
                  LEFT JOIN preference.product_snapshot p ON p.product_id=l.product_id
                 WHERE l.session_id=? AND l.slot_no=? AND n.preference_epoch=?
                   AND jsonb_typeof(l.delivery_context)='object' FOR UPDATE OF l
                """, (rs, i) -> new Slot(no, rs.getString(1), rs.getString(2), rs.getString(3), rs.getBoolean(4),
                json.readValue(rs.getString(5), ObjectNode.class), rs.getString(6), rs.getString(7),
                rs.getString(8) == null ? json.createObjectNode() : json.readTree(rs.getString(8)),
                rs.getBoolean(9), rs.getBoolean(10), rs.getBoolean(11), rs.getString(12)), s.id(), no, s.epoch()).stream().findFirst();
    }

    // PREF-026 최초 노출용 근거다. 재개·복귀 시 기존 근거를 덮어쓰지 않는다.
    public Optional<JsonNode> exposureEvidence(String product, String catalog) {
        return jdbc.query("""
                SELECT jsonb_build_object(
                    'catalogVersion',r.catalog_version,'dictionaryVersion',r.dictionary_version,
                    'ingredientReleaseVersion',r.ingredient_release_version,
                    'priceKrw',p.price_krw,'departmentId',p.department,'productTypeId',item->>'productTypeId',
                    'ingredientIds',item->'ingredientIds','safetyMetadataVersion',item->>'safetyMetadataVersion',
                    'attributeIds',COALESCE((SELECT jsonb_agg(attribute_id ORDER BY attribute_id)
                       FROM preference.product_attribute_snapshot a WHERE a.product_id=p.product_id
                       AND a.dictionary_version=r.dictionary_version),'[]'::jsonb))
                  FROM preference.product_snapshot p
                  JOIN preference.catalog_replica_state r
                    ON r.catalog_version=p.source_payload->'recommendationV2'->>'catalogVersion'
                  CROSS JOIN LATERAL (SELECT p.source_payload->'recommendationV2' AS item) v
                 WHERE p.product_id=? AND r.catalog_version=? AND p.deleted_at IS NULL
                   AND item->>'productVersion'=p.source_revision::text
                   AND item->>'productId'=p.product_id AND item->>'safetyInfoStatus'='COMPLETE'
                """, (rs, i) -> json.readTree(rs.getString(1)), product, catalog).stream().findFirst();
    }

    public Optional<Action> action(Session s, String status) {
        return jdbc.query("""
                SELECT action_id, session_id, product_id, action_type, payload
                  FROM preference.swipe_action WHERE user_id=? AND preference_epoch=? AND status=? FOR UPDATE
                """, (rs, i) -> new Action(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                json.readTree(rs.getString(5))), s.user(), s.epoch(), status).stream().findFirst();
    }

    public void insert(Session s, Slot slot, SwipeCommand c, String action, String status, ObjectNode payload) {
        var exposure = slot.exposure();
        jdbc.update("""
                INSERT INTO preference.swipe_action
                  (action_id,user_id,session_id,command_id,product_id,preference_epoch,action_type,status,
                   occurred_at,activity_date,frozen_attribute_ids,dictionary_version,catalog_version,
                   price_krw,department_id,product_type_id,scoring_policy_version,applied_weight,payload)
                VALUES (?,?,?,?,?,?,?,?,CURRENT_TIMESTAMP,(CURRENT_TIMESTAMP AT TIME ZONE 'Asia/Seoul')::date,
                        ?::jsonb,?,?,?::numeric,?,?,?,?,?::jsonb)
                """, action, s.user(), s.id(), c.commandId(), slot.product(), s.epoch(), c.type(), status,
                exposure.path("attributeIds").toString(), exposure.path("dictionaryVersion").asString(), slot.catalog(),
                exposure.path("priceKrw").asString(null), exposure.path("departmentId").asString(null),
                exposure.path("productTypeId").asString(null), slot.context().path("policyVersion").asString(),
                switch (c.type()) {
                    case "LIKE" -> 1;
                    case "TASTE_DISLIKE" -> -1;
                    default -> 0;
                }, payload.toString());
    }

    public void exclude(Session s, String action, String kind, String target, String name, String release) {
        jdbc.update("""
                INSERT INTO preference.user_constraint
                   (constraint_id,user_id,source_type,target_type,target_id,display_name,status,preference_epoch,source_action_id,
                    mapping_dictionary_version)
                VALUES (?,?,'SWIPE',?,?,?,'ACTIVE',?,?,?)
                """, UUID.randomUUID().toString(), s.user(), kind, target, name, s.epoch(), action, release);
    }

    public void confirm(Action pending) {
        jdbc.update("""
                UPDATE preference.swipe_action a SET status='CONFIRMED',event_ord=u.next_event_ord,
                       committed_at=CURRENT_TIMESTAMP FROM preference.user_preference u
                 WHERE a.user_id=u.user_id AND a.action_id=? AND a.status='PENDING'
                """, pending.id());
        if ("LIKE".equals(pending.type())) contributions.confirmedLike(pending.id());
    }

    public void cancel(Action pending) {
        jdbc.update("UPDATE preference.swipe_action SET status='CANCELLED' WHERE action_id=?", pending.id());
    }

    public void promote(String id, int next) {
        jdbc.update("""
                UPDATE preference.swipe_action SET status='PENDING',
                       payload=jsonb_set(payload,'{restoreContext,nextSlotNo}',to_jsonb(?::int))
                 WHERE action_id=? AND status='STAGED_SAFETY'
                """, next, id);
    }

    public void move(Session s, Slot from, Slot to, boolean undo) {
        var nav = s.nav();
        nav.put("currentSlotNo", to.no());
        if (undo) {
            nav.put("resumeSlotNo", from.no());
            nav.put("nextSlotNo", from.no());
            to.context().put("cardToken", UUID.randomUUID().toString()).put("presentationKind", "RESTORE");
            from.context().put("presentationKind", "RESUME");
        } else {
            nav.putNull("resumeSlotNo");
            nav.set("nextSlotNo", to.context().get("nextSlotNo"));
        }
        from.context().put("frozenRole", undo ? "NEXT" : "NONE");
        to.context().put("frozenRole", "CURRENT");
        saveSlot(s, from, undo ? "FROZEN" : "CONSUMED");
        saveSlot(s, to, to.exposed() ? "EXPOSED" : "FROZEN");
        jdbc.update("UPDATE preference.swipe_session SET navigation_state=?::jsonb WHERE session_id=?",
                nav.toString(), s.id());
    }

    public void saveSlot(Session s, Slot slot, String state) {
        jdbc.update("""
                UPDATE preference.swipe_slot SET slot_state=?,delivery_context=?::jsonb
                WHERE session_id=? AND slot_no=?
                """, state, slot.context().toString(), s.id(), slot.no());
    }

    public void finish(Session s, SwipeCommand c, Operation op, String hash, Result result, boolean confirmed,
                       boolean safety, long likes, boolean unlocked) {
        jdbc.update("""
                UPDATE preference.user_preference SET authority_revision=authority_revision+1,
                       next_change_ord=next_change_ord+1,next_event_ord=next_event_ord+?,
                       constraint_version=constraint_version+?,confirmed_like_count=?,personalization_unlocked=?,
                       updated_at=CURRENT_TIMESTAMP WHERE user_id=?
                """, confirmed ? 1 : 0, safety ? 1 : 0, likes, unlocked, s.user());
        // 복구용 응답과 표시 토큰은 receipt에만 보존한다.
        var change = json.createObjectNode().put("sessionId", s.id());
        for (String key : List.of("pendingActionId", "confirmedActionId", "safetyActionId")) {
            if (result.body().hasNonNull(key)) change.set(key, result.body().get(key));
        }
        if (op == Operation.UNDO) change.put("cancelledActionId", c.pendingActionId());
        jdbc.update("""
                INSERT INTO preference.preference_change_journal
                   (change_ord,user_id,preference_epoch,authority_revision,change_type,reference_id,payload)
                SELECT next_change_ord-1,user_id,preference_epoch,authority_revision,?,?,?::jsonb
                  FROM preference.user_preference WHERE user_id=?
                """, op.name(), c.commandId(), change.toString(), s.user());
        ObjectNode receipt = json.valueToTree(result);
        receipt.put("operation", op.name()).put("version", 1);
        jdbc.update("""
                INSERT INTO preference.command_receipt(command_id,user_id,request_hash,preference_epoch,response_payload)
                VALUES (?,?,?,?,?::jsonb)
                """, c.commandId(), s.user(), hash, s.epoch(), receipt.toString());
    }
}
