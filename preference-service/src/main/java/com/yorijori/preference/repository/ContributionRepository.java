package com.yorijori.preference.repository;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** 사용자 행 잠금 안에서 원본을 다시 읽는다. 표시 상품이나 현재 시각으로 과거 기여를 바꾸지 않는다. */
@Repository
@RequiredArgsConstructor
public class ContributionRepository {
    private final JdbcTemplate db;

    public void confirmedLike(String actionId) {
        db.update("""
                WITH affected AS (
                    SELECT user_id,preference_epoch,activity_date,product_id FROM preference.swipe_action
                    WHERE action_id=? AND status='CONFIRMED' AND action_type='LIKE'
                )
                """ + REBUILD, actionId);
    }

    public void wishes(String user, String command, long epoch) {
        // REMOVE는 해제일이 아니라 연결된 ADD의 활동일에 반영한다. 초기화 전 ADD는 재학습하지 않는다.
        db.update("""
                WITH affected AS (
                    SELECT a.user_id,a.preference_epoch,a.activity_date,a.product_id
                    FROM preference.wishlist_event e JOIN preference.wishlist_event a
                      ON a.event_id=coalesce(e.related_add_event_id,e.event_id) AND a.user_id=e.user_id
                    WHERE e.user_id=? AND e.command_id=? AND a.preference_epoch=? AND a.event_type='ADD'
                )
                """ + REBUILD, user,command,epoch);
    }

    public void rebuild(String user, long epoch) {
        db.update("DELETE FROM preference.product_day_contribution WHERE user_id=? AND preference_epoch=?",user,epoch);
        db.update("""
                WITH affected AS (
                    SELECT user_id,preference_epoch,activity_date,product_id FROM preference.swipe_action
                    WHERE user_id=? AND preference_epoch=? AND status='CONFIRMED' AND action_type='LIKE'
                    UNION
                    SELECT user_id,preference_epoch,activity_date,product_id FROM preference.wishlist_event
                    WHERE user_id=? AND preference_epoch=? AND event_type='ADD'
                )
                """ + REBUILD, user,epoch,user,epoch);
    }

    private static final String REBUILD = """
            , likes AS (
                SELECT user_id,preference_epoch,activity_date,product_id,sum(applied_weight) AS weight,
                       jsonb_agg(jsonb_build_object('actionId',action_id,'attributeIds',frozen_attribute_ids,
                           'dictionaryVersion',dictionary_version,'signal',applied_weight) ORDER BY event_ord) AS evidence
                FROM affected JOIN preference.swipe_action USING(user_id,preference_epoch,activity_date,product_id)
                WHERE status='CONFIRMED' AND action_type='LIKE'
                GROUP BY user_id,preference_epoch,activity_date,product_id
            ), active AS (
                SELECT e.* FROM preference.wishlist_event e JOIN preference.wishlist w
                  ON w.active_add_event_id=e.event_id AND w.user_id=e.user_id AND w.product_id=e.product_id
                WHERE e.event_type='ADD'
            )
            INSERT INTO preference.product_day_contribution
                (user_id,preference_epoch,activity_date,product_id,like_signal,wishlist_signal,
                 effective_positive_signal,allocation_evidence,policy_version)
            SELECT k.user_id,k.preference_epoch,k.activity_date,k.product_id,coalesce(l.weight,0),coalesce(a.signal,0),
                   greatest(coalesce(l.weight,0),coalesce(a.signal,0)),
                   jsonb_build_object('likes',coalesce(l.evidence,'[]'::jsonb),'activeAddEventId',a.event_id,
                     'attributeIds',a.frozen_attribute_ids,'dictionaryVersion',a.dictionary_version,
                     'wishExtra',greatest(0,a.signal-coalesce(l.weight,0))), 'wishlist-taste-e-w04-v1'
            FROM affected k LEFT JOIN likes l USING(user_id,preference_epoch,activity_date,product_id)
              LEFT JOIN active a USING(user_id,preference_epoch,activity_date,product_id)
            ON CONFLICT (preference_epoch,activity_date,product_id,user_id) DO UPDATE SET
              like_signal=excluded.like_signal,wishlist_signal=excluded.wishlist_signal,
              effective_positive_signal=excluded.effective_positive_signal,
              allocation_evidence=excluded.allocation_evidence,policy_version=excluded.policy_version
            """;
}
