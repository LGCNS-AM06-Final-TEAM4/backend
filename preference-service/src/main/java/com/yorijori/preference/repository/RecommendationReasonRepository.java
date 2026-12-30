package com.yorijori.preference.repository;

import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 추천 이유 조회 전용. 노출, 순번, 취향을 바꾸지 않도록 잠금과 쓰기를 두지 않는다. */
@Repository
@RequiredArgsConstructor
public class RecommendationReasonRepository {
    private final JdbcTemplate db;
    private final JsonMapper json;

    /**
     * 최초 노출이 수락된 카드.
     *
     * @param catalog 카드를 만든 추천판
     * @param dictionary 지금 적용한 추천판의 속성 사전
     * @param item 지금 적용한 추천판의 상품. 추천판에서 빠졌거나 판매할 수 없으면 null
     */
    public record Origin(String writer, long generation, JsonNode context, String catalog, String dictionary,
                         JsonNode item) {}

    /**
     * 세션의 지금 추천판(snapshot_revision)은 보지 않는다. 뒤 카드를 새로 발행하면 바뀌지만 이미 본 카드의 근거는 그대로다.
     * 안전은 카드를 만든 판이 아니라 지금 적용한 판의 상품으로 확인한다.
     */
    public Optional<Origin> origin(String user, String session, String product, String token) {
        return db.query("""
                SELECT h.navigation_state->>'writerId',h.generation,l.delivery_context,n.catalog_version,
                       r.dictionary_version,p.source_payload->'recommendationV2'
                  FROM preference.swipe_session h JOIN preference.user_preference u USING(user_id)
                  JOIN preference.swipe_slot l ON l.session_id=h.session_id
                  JOIN preference.recommendation_snapshot n ON n.snapshot_id=l.snapshot_id
                   AND n.session_id=h.session_id AND n.user_id=h.user_id
                   AND n.session_generation=h.generation AND n.preference_epoch=u.preference_epoch
                  LEFT JOIN preference.catalog_replica_state r ON r.singleton
                  LEFT JOIN preference.product_snapshot p ON p.product_id=l.product_id AND p.deleted_at IS NULL
                   AND p.source_payload->'recommendationV2'->>'catalogVersion'=r.catalog_version
                   AND p.source_payload->'recommendationV2'->>'productVersion'=p.source_revision::text
                   AND p.is_sold_out IS NOT TRUE AND p.recommendable IS NOT FALSE
                 WHERE h.user_id=? AND h.session_id=? AND h.status='ACTIVE' AND h.generation=u.session_generation
                   AND l.product_id=? AND l.exposed_at IS NOT NULL
                   AND l.slot_state IN ('EXPOSED','CONSUMED','FROZEN')
                   AND l.delivery_context->>'cardToken'=?
                """, (rs,i) -> new Origin(rs.getString(1),rs.getLong(2),json.readTree(rs.getString(3)),rs.getString(4),
                rs.getString(5),rs.getString(6) == null ? null : json.readTree(rs.getString(6))),
                user,session,product,token).stream().findFirst();
    }
}
