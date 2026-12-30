package com.yorijori.preference.repository;

import com.yorijori.preference.domain.OnboardingConstraint;
import com.yorijori.preference.ingredient.IngredientMapping.Applied;
import com.yorijori.preference.ingredient.IngredientMapping.Ref;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.json.JsonMapper;

@Repository
public class ProfileRepository {
    public record Profile(long version, long epoch, long constraintVersion, String band, String frequency,
                          String selection, String shopping, List<String> foods) {}

    /**
     * 활성 제약 원본과 재료 적용 기록. value.dictionary는 재료일 때 등록 당시 재료판이다.
     *
     * @param action 연결된 못 먹어요 행동의 상태. 직접 등록이거나 연결이 끊겼으면 null
     * @param applied 마지막으로 적용한 재매핑 결과. 없으면 null
     * @param release 지금 적용한 재료판. 확인할 수 없으면 null
     */
    public record Row(String key, String source, OnboardingConstraint value, String action, Applied applied,
                      String blocked, String release) {
        /** 스와이프 제약은 같은 사용자·세대의 못 먹어요 행동이 남아 있어야 근거가 있다. */
        public boolean linked() {
            return "DIRECT".equals(source) || action != null;
        }

        public boolean ingredient() {
            return "INGREDIENT".equals(value.type());
        }

        public boolean appliedTo(String target) {
            return applied != null && applied.target().releaseVersion().equals(target);
        }

        /** 적용 재료판에서 유효한 재료 ID. 미해결이면 null이다. */
        public String effective() {
            return release != null && linked() && blocked == null && appliedTo(release)
                    ? applied.target().semanticId() : null;
        }

        public Row at(String target) {
            return new Row(key, source, value, action, applied, blocked, target);
        }
    }

    private static final String ROWS = """
            SELECT c.constraint_id, c.source_type, c.target_type, c.target_id, c.display_name, c.raw_input_text,
                   c.mapping_status, c.mapping_dictionary_version, a.status, m.source_release, m.source_id,
                   m.target_release, m.target_id, m.evidence, m.blocked_reason, r.ingredient_release_version, c.user_id
              FROM preference.user_constraint c JOIN preference.user_preference u USING (user_id)
              LEFT JOIN preference.catalog_replica_state r ON r.singleton
              LEFT JOIN preference.user_constraint_ingredient m ON m.constraint_id = c.constraint_id
              LEFT JOIN preference.swipe_action a ON c.source_type = 'SWIPE' AND a.action_id = c.source_action_id
               AND a.user_id = c.user_id AND a.preference_epoch = c.preference_epoch AND a.action_type = 'CANNOT_EAT'
               AND a.status IN ('CONFIRMED', 'PENDING', 'STAGED_SAFETY')
             WHERE c.status = 'ACTIVE'
            """;

    private static Row row(ResultSet rs, int n) throws SQLException {
        return new Row(rs.getString(1), rs.getString(2), new OnboardingConstraint(rs.getString(3), rs.getString(4),
                rs.getString(5), rs.getString(6), rs.getString(7), rs.getString(8)), rs.getString(9),
                rs.getString(10) == null ? null : new Applied(new Ref(rs.getString(10), rs.getString(11)),
                        new Ref(rs.getString(12), rs.getString(13)), rs.getString(14)), rs.getString(15), rs.getString(16));
    }

    private final JdbcTemplate jdbc;
    private final JsonMapper json;

    private final String approvedDictionary;
    private final String approvedMetadata;

    public ProfileRepository(JdbcTemplate jdbc, JsonMapper json,
            @Value("${preference.home.approved-dictionary:}") String approvedDictionary,
            @Value("${preference.home.approved-safety-metadata:}") String approvedMetadata) {
        this.approvedDictionary = approvedDictionary;
        this.approvedMetadata = approvedMetadata;
        this.jdbc = jdbc;
        this.json = json;
    }

    public Optional<Profile> find(String user) {
        return jdbc.query("""
                SELECT o.revision, p.preference_epoch, p.constraint_version, o.household_size_band,
                       o.cooking_frequency, o.allergy_selection_status, o.shopping_type, o.favorite_food_ids
                  FROM preference.user_preference p LEFT JOIN preference.onboarding o
                    ON o.user_id = p.user_id AND o.completed_at IS NOT NULL
                 WHERE p.user_id = ? AND NOT EXISTS
                       (SELECT 1 FROM preference.privacy_operation WHERE user_id = p.user_id)
                """, (rs, n) -> new Profile(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getString(4),
                rs.getString(5), rs.getString(6), rs.getString(7), rs.getString(8) == null ? List.of()
                        : List.of(json.readValue(rs.getString(8), String[].class))), user).stream().findFirst();
    }

    public List<Row> constraints(String user, long epoch) {
        return jdbc.query(ROWS + """
                   AND c.user_id = ?
                   AND (c.source_type = 'DIRECT' OR (c.source_type = 'SWIPE' AND c.preference_epoch = ?))
                 ORDER BY c.source_type, c.created_at, c.constraint_id
                """, ProfileRepository::row, user, epoch);
    }

    private static final String WITHDRAWN =
            "EXISTS (SELECT 1 FROM preference.privacy_operation w WHERE w.user_id = u.user_id)";
    private static final String CURRENT_INGREDIENT = """
             c.status = 'ACTIVE' AND c.target_type = 'INGREDIENT'
             AND (c.source_type = 'DIRECT' OR (c.source_type = 'SWIPE' AND c.preference_epoch = u.preference_epoch))
            """;

    /** 재매핑할 사용자를 ID 순서로 잠근다. 탈퇴 처리 중이거나 끝난 사용자는 뺀다. */
    public List<String> lockIngredientUsers() {
        return jdbc.queryForList(ingredientUsers() + " ORDER BY u.user_id FOR UPDATE OF u", String.class);
    }

    public List<String> lockUsers(Collection<String> users) {
        return jdbc.queryForList("SELECT user_id FROM preference.user_preference WHERE user_id = ANY(?)"
                + " ORDER BY user_id FOR UPDATE", String.class, (Object) users.toArray(String[]::new));
    }

    /** 재료 제약을 저장하던 요청이 끝날 때까지 기다린다. */
    public void lockRelease() {
        jdbc.queryForList("SELECT catalog_version FROM preference.catalog_replica_state WHERE singleton FOR UPDATE",
                String.class);
    }

    /** 적용판 행까지 잠근 뒤 늦게 등록한 사용자를 다시 찾는다. 잠글 수 없으면 기다리지 않고 전환을 되돌린다. */
    public List<String> lockLateIngredientUsers(Collection<String> locked) {
        lockRelease();
        return jdbc.queryForList(ingredientUsers() + " AND NOT (u.user_id = ANY(?)) ORDER BY u.user_id FOR UPDATE OF u NOWAIT",
                String.class, (Object) locked.toArray(String[]::new));
    }

    private static String ingredientUsers() {
        return "SELECT u.user_id FROM preference.user_preference u WHERE NOT " + WITHDRAWN
                + " AND EXISTS (SELECT 1 FROM preference.user_constraint c WHERE c.user_id = u.user_id AND "
                + CURRENT_INGREDIENT + ")";
    }

    public int withdrawnIngredientUsers() {
        return jdbc.queryForObject("SELECT count(DISTINCT u.user_id) FROM preference.user_constraint c"
                + " JOIN preference.user_preference u USING (user_id) WHERE " + CURRENT_INGREDIENT + " AND " + WITHDRAWN,
                Integer.class);
    }

    public Map<String, List<Row>> ingredients() {
        var result = new TreeMap<String, List<Row>>();
        jdbc.query(ROWS + " AND " + CURRENT_INGREDIENT + " AND NOT " + WITHDRAWN + " ORDER BY c.user_id, c.constraint_id",
                rs -> { result.computeIfAbsent(rs.getString(17), user -> new ArrayList<>()).add(row(rs, 0)); });
        return result;
    }

    /** 원본 제약은 두고 현재 적용 결과만 바꾼다. */
    public void saveApplied(String key, Applied applied) {
        jdbc.update("""
                INSERT INTO preference.user_constraint_ingredient
                    (constraint_id, source_release, source_id, target_release, target_id, evidence)
                VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT (constraint_id) DO UPDATE SET
                    source_release = excluded.source_release, source_id = excluded.source_id,
                    target_release = excluded.target_release, target_id = excluded.target_id,
                    evidence = excluded.evidence, blocked_reason = NULL, applied_at = CURRENT_TIMESTAMP
                """, key, applied.source().releaseVersion(), applied.source().semanticId(),
                applied.target().releaseVersion(), applied.target().semanticId(), applied.evidence());
    }

    /** 충돌한 근거를 덮어쓰지 않고 사용만 멈춘다. */
    public void blockApplied(String key, String reason) {
        jdbc.update("UPDATE preference.user_constraint_ingredient SET blocked_reason = ? WHERE constraint_id = ?", reason, key);
    }

    /** 안전 판이 바뀐 사용자의 미노출 카드와 예약을 버린다. 노출 이력과 세션은 그대로 둔다. */
    public void discardPrepared(String user) {
        jdbc.update("""
                UPDATE preference.swipe_slot s SET slot_state = 'INVALIDATED' FROM preference.swipe_session h
                 WHERE h.session_id = s.session_id AND h.user_id = ? AND s.exposed_at IS NULL
                   AND s.slot_state NOT IN ('INVALIDATED', 'CANCELLED', 'CONSUMED')
                """, user);
    }

    public void advanceSafety(String user) {
        jdbc.update("""
                UPDATE preference.user_preference SET constraint_version = constraint_version + 1,
                       authority_revision = authority_revision + 1, updated_at = CURRENT_TIMESTAMP WHERE user_id = ?
                """, user);
    }

    /** 화면에 보이는 재료나 유효성이 바뀌었을 때 올린다. 그 전에 연 화면의 저장을 버전 충돌로 거절한다. */
    public void advanceProfile(String user) {
        jdbc.update("UPDATE preference.onboarding SET revision = revision + 1, updated_at = CURRENT_TIMESTAMP WHERE user_id = ?",
                user);
    }

    /** 재확인한 재료를 같은 출처·행동·세대의 새 행으로 남기고 원본은 이력으로 보존한다. */
    public void reconfirm(String user, String key, OnboardingConstraint value) {
        jdbc.update("""
                INSERT INTO preference.user_constraint(constraint_id, user_id, source_type, target_type, target_id,
                       display_name, status, preference_epoch, source_action_id, mapping_dictionary_version)
                SELECT ?, user_id, source_type, target_type, ?, ?, 'ACTIVE', preference_epoch, source_action_id, ?
                  FROM preference.user_constraint WHERE user_id = ? AND constraint_id = ? AND status = 'ACTIVE'
                """, UUID.randomUUID().toString(), value.id(), value.name(), value.dictionary(), user, key);
        jdbc.update("""
                UPDATE preference.user_constraint SET status = 'SUPERSEDED'
                 WHERE user_id = ? AND constraint_id = ? AND status = 'ACTIVE'
                """, user, key);
    }

    public void updateRaw(String user, String key, String raw) {
        jdbc.update("""
                UPDATE preference.user_constraint SET raw_input_text = ?
                 WHERE user_id = ? AND source_type = 'DIRECT' AND constraint_id = ?
                """, raw, user, key);
    }

    public void removeDirect(String user, String key) {
        jdbc.update("""
                DELETE FROM preference.user_constraint
                 WHERE user_id = ? AND source_type = 'DIRECT' AND constraint_id = ?
                """, user, key);
    }

    public void save(String user, UUID key, String hash, Profile profile, boolean changed) {
        jdbc.update("""
                UPDATE preference.onboarding SET household_size_band = ?, cooking_frequency = ?,
                       allergy_selection_status = ?, revision = revision + 1, updated_at = CURRENT_TIMESTAMP
                 WHERE user_id = ?
                """, profile.band(), profile.frequency(), profile.selection(), user);
        jdbc.update("""
                UPDATE preference.user_preference SET constraint_version = constraint_version + ?,
                       authority_revision = authority_revision + 1, updated_at = CURRENT_TIMESTAMP
                 WHERE user_id = ?
                """, changed ? 1 : 0, user);
        jdbc.update("""
                INSERT INTO preference.command_receipt
                    (command_id, user_id, request_hash, preference_epoch, response_payload)
                VALUES (?, ?, ?, ?, '{"operation":"PREF-005"}'::jsonb)
                """, key.toString(), user, hash, profile.epoch());
    }

    public List<String> invalidateSlots(String user, boolean ready, Set<String> codes, Set<String> ingredients,
                                        Set<String> products) {
        // 노출 이력은 보존한다. 적용판에서 안전을 다시 증명할 수 없는 예약 카드도 차단한다.
        var invalidated = jdbc.queryForList("""
                UPDATE preference.swipe_slot s SET slot_state = 'INVALIDATED'
                  FROM preference.swipe_session h
                 WHERE h.session_id = s.session_id AND h.user_id = ? AND s.exposed_at IS NULL
                   AND s.slot_state NOT IN ('INVALIDATED', 'CANCELLED', 'CONSUMED')
                   AND NOT EXISTS (
                       SELECT 1 FROM preference.product_snapshot p
                       JOIN preference.catalog_replica_state r
                         ON r.catalog_version = p.source_payload->'recommendationV2'->>'catalogVersion'
                       JOIN preference.recommendation_snapshot n ON n.catalog_version = r.catalog_version
                       CROSS JOIN LATERAL (SELECT p.source_payload->'recommendationV2' AS item) v
                       WHERE n.snapshot_id = s.snapshot_id AND n.session_id = h.session_id AND n.user_id = h.user_id
                         AND p.product_id = s.product_id AND p.deleted_at IS NULL AND ?
                         AND r.dictionary_version = ?
                         AND v.item->>'productId' = s.product_id
                         AND v.item->>'productVersion' = p.source_revision::text
                         AND p.is_sold_out IS NOT TRUE AND p.recommendable IS NOT FALSE
                         AND (? OR v.item->>'ingredientInfoStatus' = 'COMPLETE')
                         AND v.item->>'recommendable' = 'true' AND v.item->>'saleStatus' = 'ON_SALE'
                         AND (? OR v.item->>'safetyInfoStatus' = 'COMPLETE')
                         AND v.item->>'safetyMetadataVersion' = ?
                         AND jsonb_typeof(v.item->'allergenIds') = 'array'
                         AND jsonb_typeof(v.item->'ingredientIds') = 'array'
                         AND NOT jsonb_exists_any(v.item->'allergenIds', ?)
                         AND NOT jsonb_exists_any(v.item->'ingredientIds', ?)
                         AND NOT (p.product_id = ANY(?))
                   )
                RETURNING s.product_id
                """, String.class, user, ready && !approvedMetadata.isBlank() && !approvedDictionary.isBlank(),
                approvedDictionary, ingredients.isEmpty(), codes.isEmpty(), approvedMetadata,
                codes.toArray(String[]::new), ingredients.toArray(String[]::new),
                products.toArray(String[]::new));
        return invalidated.stream().distinct().sorted().toList();
    }

    public void publishSafety(String user, Set<String> codes, Set<String> ingredients) {
        jdbc.update("""
                INSERT INTO preference.outbox_event
                    (event_id, event_type, aggregate_type, aggregate_id, aggregate_revision, schema_version, payload)
                SELECT ?, 'EVT-003', 'USER_PREFERENCE', user_id, authority_revision, 'v1',
                       jsonb_build_object('userId', user_id, 'epoch', preference_epoch, 'changedAt', CURRENT_TIMESTAMP,
                           'allergenCodes', ?::jsonb, 'cannotEatSemanticIds', ?::jsonb)
                  FROM preference.user_preference WHERE user_id = ?
                """, UUID.randomUUID().toString(), json.writeValueAsString(codes),
                json.writeValueAsString(ingredients), user);
    }
}
