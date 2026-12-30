package com.yorijori.preference.repository;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.json.JsonMapper;

@Repository
@RequiredArgsConstructor
public class CombinationContextRepository {
    private final JdbcTemplate db;
    private final JsonMapper json;

    public record State(long authority, long through, long pantry, long likes, boolean unlocked, String catalog,
            String dictionary, String questionnaire, Instant completed, String contexts, Integer size,
            long firstOrd, long lastOrd, long count, long actualLikes, boolean invalid, long resetFence) {}

    public State state(String user) {
        return db.queryForObject("""
                SELECT u.authority_revision,u.next_event_ord-1,u.pantry_revision,u.confirmed_like_count,
                       u.personalization_unlocked,r.catalog_version,r.dictionary_version,o.questionnaire_version,
                       o.completed_at,o.usage_contexts,o.household_size,a.*,u.reset_fence
                FROM preference.user_preference u
                LEFT JOIN preference.onboarding o USING(user_id)
                LEFT JOIN preference.catalog_replica_state r ON r.singleton
                CROSS JOIN LATERAL (
                    SELECT min(event_ord),max(event_ord),count(event_ord),
                           count(*) FILTER (WHERE action_type='LIKE' AND status='CONFIRMED'),
                           bool_or(action_type NOT IN ('LIKE','TASTE_DISLIKE','SKIP','PRICE_DISLIKE',
                                   'GENERAL_MODAL','CANNOT_EAT') OR
                                   (action_type='CANNOT_EAT' AND NOT EXISTS (
                                       SELECT 1 FROM preference.user_constraint c
                                       WHERE c.source_action_id=s.action_id AND c.user_id=s.user_id
                                         AND c.preference_epoch=s.preference_epoch
                                         AND c.source_type='SWIPE' AND c.status='ACTIVE')))
                    FROM preference.swipe_action s
                    WHERE s.user_id=u.user_id AND s.preference_epoch=u.preference_epoch AND s.status<>'CANCELLED'
                ) a WHERE u.user_id=?
                """, (r,n) -> new State(r.getLong(1),r.getLong(2),r.getLong(3),r.getLong(4),r.getBoolean(5),
                r.getString(6),r.getString(7),r.getString(8),
                r.getTimestamp(9) == null ? null : r.getTimestamp(9).toInstant(),r.getString(10),
                r.getObject(11,Integer.class),r.getLong(12),r.getLong(13),r.getLong(14),r.getLong(15),
                r.getBoolean(16),r.getLong(17)), user);
    }

    public record Restriction(String kind, String target, String source, String status, String dictionary) {}

    public List<Restriction> exclusions(String user, long epoch) {
        return db.query("""
                SELECT c.target_type,c.target_id,c.source_type,s.status,s.dictionary_version
                FROM preference.user_constraint c LEFT JOIN preference.swipe_action s
                  ON s.action_id=c.source_action_id AND s.user_id=c.user_id
                 AND s.preference_epoch=c.preference_epoch AND s.action_type='CANNOT_EAT'
                WHERE c.user_id=? AND c.status='ACTIVE' AND
                    ((c.source_type='DIRECT' AND c.target_type<>'ALLERGEN')
                     OR (c.source_type='SWIPE' AND (c.preference_epoch=? OR c.preference_epoch IS NULL))
                     OR c.source_type NOT IN ('DIRECT','SWIPE'))
                ORDER BY c.target_type,c.target_id,s.dictionary_version
                """, (r,n) -> new Restriction(r.getString(1),r.getString(2),r.getString(3),
                r.getString(4),r.getString(5)), user,epoch);
    }

    public record Owned(String id, String dictionary) {}

    public List<Owned> owned(String user) {
        return db.query("""
                SELECT p.pantry_item_id,p.dictionary_version FROM preference.user_pantry_item h
                JOIN preference.pantry_item p USING(pantry_item_id)
                WHERE h.user_id=? AND h.owned AND %s
                UNION
                SELECT p.pantry_item_id,p.dictionary_version FROM preference.pantry_input_entry e
                JOIN preference.pantry_item p USING(pantry_item_id)
                WHERE e.user_id=? AND e.owned AND %s
                ORDER BY pantry_item_id
                """.formatted(SeasoningRepository.SELECTABLE, SeasoningRepository.REVIEWED),
                (r,n) -> new Owned(r.getString(1),r.getString(2)),user,user);
    }

    public record ActiveWish(String product, long revision, Long epoch) {}

    public List<ActiveWish> wishes(String user) {
        return db.query("""
                SELECT w.product_id,w.revision,a.preference_epoch
                FROM preference.wishlist w LEFT JOIN preference.wishlist_event a
                  ON a.event_id=w.active_add_event_id AND a.user_id=w.user_id AND a.product_id=w.product_id
                 AND a.event_type='ADD'
                WHERE w.user_id=? ORDER BY w.product_id COLLATE "C"
                """, (r,n) -> new ActiveWish(r.getString(1),r.getLong(2),r.getObject(3,Long.class)),user);
    }

    public record Signal(LocalDate date, String product, String type, String id, String attributes,
            String dictionary, String catalog, BigDecimal weight, BigDecimal price, String department, String productType) {}

    /** excluded는 사전 불일치로 계산에서 뺀 현재 세대 신호의 행동별 건수다. 0건인 행동은 담지 않는다. */
    public record Signals(List<Signal> items, Map<String,Long> excluded) {}

    // 찜 해제, 이전 epoch, 적용 사전과 다른 판의 신호를 먼저 제외한 뒤 활동일을 고른다.
    // 같은 날짜의 여러 관측을 잘라내지 않는다. 적용 사전이 없으면(null) 호환되는 신호도 없다.
    public Signals signals(String user, long epoch, String dictionary) {
        var items = new ArrayList<Signal>();
        var excluded = new TreeMap<String,Long>();
        db.query("""
                WITH evidence AS (
                    SELECT activity_date,product_id,action_type,action_id,frozen_attribute_ids,dictionary_version,
                           catalog_version,applied_weight,price_krw,department_id,product_type_id,event_ord
                    FROM preference.swipe_action
                    WHERE user_id=? AND preference_epoch=? AND status='CONFIRMED'
                      AND action_type IN ('LIKE','TASTE_DISLIKE','PRICE_DISLIKE','GENERAL_MODAL')
                      -- 과거 분류 누락은 가격 활동일 선정 전에만 제외한다. 확정 순번 검증에는 포함한다.
                      AND (action_type <> 'PRICE_DISLIKE' OR
                           (department_id ~ '[^[:space:]]' AND product_type_id ~ '[^[:space:]]'))
                    UNION ALL
                    SELECT a.activity_date,a.product_id,'WISH',a.event_id,a.frozen_attribute_ids,a.dictionary_version,
                           NULL,a.signal,NULL,NULL,NULL,NULL
                    FROM preference.wishlist w JOIN preference.wishlist_event a
                      ON a.event_id=w.active_add_event_id AND a.user_id=w.user_id AND a.product_id=w.product_id
                    WHERE w.user_id=? AND a.preference_epoch=? AND a.event_type='ADD'
                ), ranked AS (
                    SELECT *,dense_rank() OVER (
                        PARTITION BY CASE WHEN action_type IN ('PRICE_DISLIKE','GENERAL_MODAL') THEN action_type
                                          ELSE 'GENERAL' END ORDER BY activity_date DESC) AS day_rank
                    FROM evidence WHERE dictionary_version=?
                ), mismatched AS (
                    SELECT coalesce(jsonb_object_agg(action_type,signals),'{}'::jsonb) AS excluded FROM (
                        SELECT action_type,count(*) AS signals FROM evidence
                        WHERE dictionary_version IS DISTINCT FROM ? GROUP BY action_type) counts
                )
                -- 남은 신호가 없어도 제외 건수 한 행은 돌려준다.
                SELECT ranked.*,mismatched.excluded FROM mismatched LEFT JOIN ranked ON day_rank<=7
                ORDER BY activity_date,event_ord NULLS LAST,product_id COLLATE "C"
                """, r -> {
            if (r.isFirst()) {
                json.readTree(r.getString("excluded")).properties()
                        .forEach(e -> excluded.put(e.getKey(),e.getValue().asLong()));
            }
            if (r.getString(4) == null) return;
            items.add(new Signal(r.getObject(1,LocalDate.class),r.getString(2),r.getString(3),r.getString(4),
                    r.getString(5),r.getString(6),r.getString(7),r.getBigDecimal(8),r.getBigDecimal(9),
                    r.getString(10),r.getString(11)));
        },user,epoch,user,epoch,dictionary,dictionary);
        return new Signals(items,excluded);
    }
}
