package com.yorijori.preference.repository;

import java.util.List;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** 사용자 행을 잠근 트랜잭션 안에서만 호출한다. */
@Repository
@RequiredArgsConstructor
public class ResetRepository {
    private final JdbcTemplate db;

    // 소유권이 불명확한 참조나 순번 불일치를 삭제로 덮지 않는다.
    public boolean consistent(String user) {
        return db.queryForObject("""
                SELECT u.reset_fence >= 0 AND u.next_event_ord > u.reset_fence AND u.next_change_ord > 0
                  AND NOT EXISTS (
                      SELECT 1 FROM preference.swipe_action a JOIN preference.swipe_session s USING(session_id)
                      WHERE (a.user_id=u.user_id OR s.user_id=u.user_id)
                        AND (a.user_id<>s.user_id OR a.preference_epoch>u.preference_epoch))
                  AND NOT EXISTS (
                      SELECT 1 FROM preference.recommendation_snapshot n JOIN preference.swipe_session s USING(session_id)
                      WHERE (n.user_id=u.user_id OR s.user_id=u.user_id)
                        AND (n.user_id<>s.user_id OR n.preference_epoch>u.preference_epoch))
                  AND NOT EXISTS (
                      SELECT 1 FROM preference.swipe_slot l JOIN preference.swipe_session s USING(session_id)
                      JOIN preference.recommendation_snapshot n USING(snapshot_id)
                      WHERE s.user_id=u.user_id AND n.session_id<>l.session_id)
                  AND NOT EXISTS (
                      SELECT 1 FROM preference.user_constraint c
                      LEFT JOIN preference.swipe_action a ON a.action_id=c.source_action_id
                      WHERE c.user_id=u.user_id AND (
                        c.source_type NOT IN ('DIRECT','SWIPE')
                        OR (c.target_type IN ('PRODUCT','INGREDIENT') AND c.target_id IS NULL)
                        OR (c.source_type='DIRECT' AND c.source_action_id IS NOT NULL)
                        OR (c.source_type='SWIPE' AND (c.preference_epoch IS NULL OR c.preference_epoch>u.preference_epoch
                            OR a.user_id IS DISTINCT FROM c.user_id OR a.preference_epoch<>c.preference_epoch
                            OR c.target_type NOT IN ('PRODUCT','INGREDIENT')))))
                  AND NOT EXISTS (
                      SELECT 1 FROM preference.wishlist_event e JOIN preference.wishlist w
                        ON w.active_add_event_id=e.event_id WHERE e.user_id=u.user_id AND w.user_id<>u.user_id)
                  AND NOT EXISTS (
                      SELECT 1 FROM preference.wishlist w LEFT JOIN preference.wishlist_event e
                        ON e.event_id=w.active_add_event_id AND e.user_id=w.user_id AND e.product_id=w.product_id
                       AND e.event_type='ADD' AND e.preference_epoch<=u.preference_epoch
                      WHERE w.user_id=u.user_id AND e.event_id IS NULL)
                  AND NOT EXISTS (
                      SELECT 1 FROM preference.preference_change_journal j WHERE j.user_id=u.user_id
                        AND (j.change_ord>=u.next_change_ord OR j.preference_epoch>u.preference_epoch))
                  AND NOT EXISTS (
                      SELECT 1 FROM preference.wishlist_event e WHERE e.user_id=u.user_id
                        AND e.preference_epoch>u.preference_epoch)
                  AND NOT EXISTS (
                      SELECT 1 FROM preference.command_receipt r WHERE r.user_id=u.user_id
                        AND r.preference_epoch>u.preference_epoch)
                  AND (SELECT count(*)=u.next_event_ord-1-u.reset_fence
                              AND coalesce(min(event_ord)>u.reset_fence AND max(event_ord)<u.next_event_ord,true)
                       FROM preference.swipe_action WHERE user_id=u.user_id
                         AND preference_epoch=u.preference_epoch AND status='CONFIRMED')
                FROM preference.user_preference u WHERE user_id=?
                """, Boolean.class, user);
    }

    public void invalidateGuides(String user) {
        db.update("""
                UPDATE preference.user_guide_history SET terminal_action='RESET_SUPPRESSED',terminal_at=now()
                WHERE user_id=? AND source_lifecycle_key=? AND shown_at IS NULL AND terminal_at IS NULL
                  AND guide_code IN ('FIRST_UNLOCK_MODAL','TASTE_TAB_COACHMARK')
                """, user, user);
        db.update("""
                UPDATE preference.user_guide_history SET claim_token=NULL,claimed_at=NULL
                WHERE user_id=? AND source_lifecycle_key=? AND claim_token IS NOT NULL
                """, user, user);
    }

    private static final List<String> EPOCH_TABLES = List.of("swipe_action", "recommendation_snapshot",
            "product_day_contribution", "general_activity_day", "price_activity_day", "modal_activity_day",
            "preference_checkpoint");

    public void clearBehavior(String user, long epoch, Set<String> directIngredients) {
        db.update("""
                DELETE FROM preference.swipe_slot l USING preference.swipe_session s
                 WHERE l.session_id=s.session_id AND s.user_id=?
                """, user);
        db.update("DELETE FROM preference.user_constraint WHERE user_id=? AND source_type='SWIPE'", user);
        for (String table : EPOCH_TABLES) {
            db.update("DELETE FROM preference." + table + " WHERE user_id=? AND preference_epoch<=?", user, epoch);
        }
        db.update("DELETE FROM preference.swipe_session WHERE user_id=?", user);

        // 프로필 변경과 함께 이전 스와이프 제약이 복제된 본문도 남기지 않는다.
        db.update("""
                DELETE FROM preference.outbox_event o
                WHERE o.aggregate_id=? AND o.aggregate_type='USER_PREFERENCE' AND o.event_type='EVT-003'
                  AND (EXISTS (SELECT 1 FROM preference.preference_change_journal j
                               WHERE j.user_id=o.aggregate_id AND j.change_type='FEEDBACK'
                                 AND j.authority_revision=o.aggregate_revision)
                       OR EXISTS (SELECT 1 FROM jsonb_array_elements_text(o.payload->'cannotEatSemanticIds') AS i(id)
                                  WHERE i.id <> ALL(?) AND NOT EXISTS (SELECT 1 FROM preference.user_constraint c
                                      WHERE c.user_id=o.aggregate_id AND c.source_type='DIRECT'
                                        AND c.status='ACTIVE' AND c.target_type='INGREDIENT' AND c.target_id=i.id)))
                """, user, directIngredients.toArray(String[]::new));
        db.update("""
                DELETE FROM preference.wishlist_event e WHERE e.user_id=? AND e.preference_epoch<=?
                  AND NOT EXISTS (SELECT 1 FROM preference.wishlist w
                                  WHERE w.user_id=e.user_id AND w.active_add_event_id=e.event_id)
                """, user, epoch);
        // 활성 찜의 해제 재시도 검증에 필요한 ADD 판과 명령 참조만 남긴다.
        db.update("""
                DELETE FROM preference.preference_change_journal j WHERE j.user_id=?
                  AND NOT (j.change_type='WISH_ADD' AND EXISTS (
                      SELECT 1 FROM preference.wishlist_event e JOIN preference.wishlist w
                        ON w.user_id=e.user_id AND w.active_add_event_id=e.event_id
                      WHERE e.user_id=j.user_id AND e.command_id=j.reference_id))
                """, user);
        db.update("UPDATE preference.preference_change_journal SET payload='{}' WHERE user_id=?", user);

        // 이전 요청의 명령 키는 재실행 방지에 사용하되 카드·세션·표시 토큰은 남기지 않는다.
        db.update("""
                UPDATE preference.command_receipt SET response_payload=jsonb_build_object('operation',response_payload->>'operation')
                WHERE user_id=? AND preference_epoch<=? AND jsonb_exists(response_payload,'body')
                """, user, epoch);
    }

    public boolean cleared(String user) {
        // 새 세대로 유입될 수 있는 잘못된 미래 세대 집계도 성공으로 처리하지 않는다.
        for (String table : EPOCH_TABLES) {
            if (db.queryForObject("SELECT EXISTS (SELECT 1 FROM preference." + table + " WHERE user_id=?)",
                    Boolean.class, user)) return false;
        }
        return true;
    }

    public void advance(String user, boolean safetyChanged) {
        db.update("""
                UPDATE preference.user_preference SET preference_epoch=preference_epoch+1,
                    authority_revision=authority_revision+1,session_generation=session_generation+1,
                    reset_fence=next_event_ord-1,confirmed_like_count=0,personalization_enabled=false,
                    personalization_unlocked=false,constraint_version=constraint_version+?,updated_at=now()
                WHERE user_id=?
                """, safetyChanged ? 1 : 0, user);
    }

    public void complete(String user, String key, String hash) {
        db.update("""
                INSERT INTO preference.preference_checkpoint
                    (user_id,preference_epoch,authority_revision,through_event_ord,through_change_ord,format_version,state)
                SELECT user_id,preference_epoch,authority_revision,reset_fence,next_change_ord-1,1,
                       '{"generalDays":[],"priceDays":[],"modalDays":[]}'::jsonb
                FROM preference.user_preference WHERE user_id=?
                """, user);
        db.update("""
                INSERT INTO preference.command_receipt(command_id,user_id,request_hash,preference_epoch,response_payload)
                SELECT ?,user_id,?,preference_epoch,'{"operation":"PREF-006"}'::jsonb
                FROM preference.user_preference WHERE user_id=?
                """, key, hash, user);
    }
}
