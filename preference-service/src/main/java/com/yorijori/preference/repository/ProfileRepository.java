package com.yorijori.preference.repository;

import com.yorijori.preference.domain.OnboardingConstraint;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.json.JsonMapper;

@Repository
public class ProfileRepository {
    public record Profile(long version, long epoch, long constraintVersion, String band, String frequency,
                          String selection, String shopping, List<String> foods) {}
    public record Row(String key, String source, OnboardingConstraint value) {}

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
        return jdbc.query("""
                SELECT constraint_id, source_type, target_type, target_id, display_name, raw_input_text,
                       mapping_status, mapping_dictionary_version
                  FROM preference.user_constraint
                 WHERE user_id = ? AND status = 'ACTIVE'
                   AND (source_type = 'DIRECT' OR (source_type = 'SWIPE' AND preference_epoch = ?))
                 ORDER BY source_type, created_at, constraint_id
                """, (rs, n) -> new Row(rs.getString(1), rs.getString(2), new OnboardingConstraint(
                rs.getString(3), rs.getString(4), rs.getString(5), rs.getString(6), rs.getString(7),
                rs.getString(8))), user, epoch);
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

    public void invalidate(String user, boolean ready, Set<String> codes, Set<String> ingredients,
                           Set<String> products) {
        invalidateSlots(user, ready, codes, ingredients, products);
        publishSafety(user, codes, ingredients);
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
