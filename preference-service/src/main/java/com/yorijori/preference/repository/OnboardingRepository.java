package com.yorijori.preference.repository;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.preference.domain.OnboardingConstraint;
import com.yorijori.preference.dto.OnboardingRequest;
import com.yorijori.preference.exception.OnboardingErrorCode;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.json.JsonMapper;

@Repository
public class OnboardingRepository {

    private final JdbcTemplate jdbc;
    private final JsonMapper json;

    public OnboardingRepository(JdbcTemplate jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    public long lockUser(String user) {
        jdbc.execute("SET LOCAL lock_timeout = '2s'");
        jdbc.update("""
                INSERT INTO preference.user_preference (user_id) VALUES (?)
                ON CONFLICT (user_id) DO NOTHING
                """, user);
        return jdbc.queryForObject("""
                SELECT preference_epoch FROM preference.user_preference WHERE user_id = ? FOR UPDATE
                """, Long.class, user);
    }

    public boolean withdrawn(String user) {
        return jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM preference.privacy_operation WHERE user_id = ?)
                """, Boolean.class, user);
    }

    public Optional<String> receipt(String user, UUID key) {
        return jdbc.queryForList("""
                SELECT request_hash FROM preference.command_receipt WHERE user_id = ? AND command_id = ?
                """, String.class, user, key.toString()).stream().findFirst();
    }

    public Optional<Instant> completedAt(String user) {
        return jdbc.queryForList("""
                SELECT completed_at FROM preference.onboarding WHERE user_id = ? AND completed_at IS NOT NULL
                """, Timestamp.class, user).stream().findFirst().map(Timestamp::toInstant);
    }

    public void addDirect(String user, List<OnboardingConstraint> constraints) {
        for (var c : constraints) {
            jdbc.update("""
                    INSERT INTO preference.user_constraint
                        (constraint_id, user_id, source_type, target_type, target_id, display_name, status,
                         raw_input_text, mapping_status, mapping_dictionary_version)
                    VALUES (?, ?, 'DIRECT', ?, ?, ?, 'ACTIVE', ?, ?, ?)
                    """, UUID.randomUUID().toString(), user, c.type(), c.id(), c.name(), c.raw(), c.mapping(), c.dictionary());
        }
    }

    public void save(String user, UUID key, String hash, long epoch, String questionnaireVersion,
                     OnboardingRequest request, List<OnboardingConstraint> constraints) {
        // household_size는 별도로 지정한 조합 기본 인원이다. 온보딩에서는 범주만 저장한다.
        int inserted = jdbc.update("""
                INSERT INTO preference.onboarding AS o
                    (user_id, questionnaire_version, shopping_type, usage_contexts, household_size_band,
                     cooking_frequency, favorite_food_ids, allergy_selection_status, current_step, completed_at, revision)
                VALUES (?, ?, ?, ?::jsonb, ?, ?, ?::jsonb, ?, 5, CURRENT_TIMESTAMP, 1)
                ON CONFLICT (user_id) DO UPDATE SET
                    questionnaire_version = EXCLUDED.questionnaire_version, shopping_type = EXCLUDED.shopping_type,
                    usage_contexts = EXCLUDED.usage_contexts, household_size_band = EXCLUDED.household_size_band,
                    cooking_frequency = EXCLUDED.cooking_frequency, favorite_food_ids = EXCLUDED.favorite_food_ids,
                    allergy_selection_status = EXCLUDED.allergy_selection_status, current_step = 5,
                    completed_at = CURRENT_TIMESTAMP, updated_at = CURRENT_TIMESTAMP, revision = o.revision + 1
                WHERE o.completed_at IS NULL
                """, user, questionnaireVersion, request.shoppingType(),
                json.writeValueAsString(request.shoppingSituations()), request.householdSize(),
                request.cookingFrequency(), json.writeValueAsString(request.favoriteFoodIds()),
                request.allergy().none() ? "NONE" : "SELECTED");
        if (inserted == 0) {
            throw new BusinessException(OnboardingErrorCode.ALREADY_ONBOARDED);
        }
        addDirect(user, constraints);
        // 미응답에서 명시적 없음으로 전환할 때도 안전 판정의 준비 상태가 바뀐다.
        jdbc.update("""
                UPDATE preference.user_preference
                   SET constraint_version = constraint_version + 1, authority_revision = authority_revision + 1,
                       updated_at = CURRENT_TIMESTAMP
                 WHERE user_id = ?
                """, user);
        jdbc.update("""
                INSERT INTO preference.command_receipt
                    (command_id, user_id, request_hash, preference_epoch, response_payload)
                VALUES (?, ?, ?, ?, '{"onboardingCompleted":true}'::jsonb)
                """, key.toString(), user, hash, epoch);
        jdbc.update("""
                INSERT INTO preference.outbox_event
                    (event_id, event_type, aggregate_type, aggregate_id, aggregate_revision, schema_version, payload)
                SELECT ?, 'EVT-003', 'USER_PREFERENCE', user_id, authority_revision, 'v1',
                       jsonb_build_object('userId', user_id, 'epoch', preference_epoch,
                           'allergenCodes', ?::jsonb, 'cannotEatSemanticIds', ?::jsonb, 'changedAt', CURRENT_TIMESTAMP)
                  FROM preference.user_preference WHERE user_id = ?
                """, UUID.randomUUID().toString(),
                json.writeValueAsString(request.allergy().allergenCodes().stream().distinct().toList()),
                json.writeValueAsString(request.ingredients().stream().distinct().toList()), user);
    }
}
