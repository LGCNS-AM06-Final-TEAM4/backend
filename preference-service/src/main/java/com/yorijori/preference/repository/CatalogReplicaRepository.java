package com.yorijori.preference.repository;

import static com.yorijori.preference.domain.CatalogRelease.check;
import com.yorijori.preference.domain.CatalogRelease;
import java.util.*;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Repository
@RequiredArgsConstructor
public class CatalogReplicaRepository {
    private final JdbcTemplate db;
    private final JsonMapper json;

    public record Applied(String version,String hash,String dictionary) {}

    public boolean lockCurrent(String version) {
        return !db.queryForList("SELECT catalog_version FROM preference.catalog_replica_state "
                +"WHERE singleton AND catalog_version=? FOR SHARE",String.class,version).isEmpty();
    }

    public Optional<Applied> current() {
        return db.query("SELECT catalog_version,manifest_hash,dictionary_version FROM preference.catalog_replica_state WHERE singleton",
                (r,i)->new Applied(r.getString(1),r.getString(2).trim(),r.getString(3))).stream().findFirst();
    }

    // 늦게 수신한 철회 응답으로 다른 프로세스가 적용한 새 판을 해제하지 않는다.
    // 일반 상품 사본과 과거 노출·학습 근거는 유지한다.
    public void revoke(String version) {
        db.update("DELETE FROM preference.catalog_replica_state WHERE singleton AND catalog_version=?",version);
    }

    // 외부 호출을 마친 후 적용자끼리 직렬화한다. 늦게 도착한 요청은 다음 동기화에서 재검증한다.
    @Transactional
    public void apply(Optional<Applied> expected, CatalogRelease release, Collection<JsonNode> copies) {
        db.execute("LOCK TABLE preference.catalog_replica_state IN SHARE ROW EXCLUSIVE MODE");
        check(current().equals(expected),"concurrent publication");
        if (expected.isEmpty() || !expected.get().dictionary().equals(release.dictionary())) {
            guardIngredients(release.dictionary());
        }
        applyDefinitions(release);
        String items=json.writeValueAsString(release.items());
        db.update("""
                DELETE FROM preference.product_attribute_snapshot a
                 WHERE a.dictionary_version=? AND (a.product_id IN (
                    SELECT x->>'productId' FROM jsonb_array_elements(?::jsonb) x) OR EXISTS (
                    SELECT 1 FROM preference.product_snapshot p WHERE p.product_id=a.product_id
                      AND p.source_payload->'recommendationV2' IS NOT NULL))
                """,release.dictionary(),items);
        applyProducts(items, json.writeValueAsString(copies),release);
        db.update("""
                INSERT INTO preference.product_attribute_snapshot(product_id,dictionary_version,attribute_id)
                SELECT item->>'productId',?,jsonb_array_elements_text(item->'attributeIds')
                FROM jsonb_array_elements(?::jsonb) item
                """,release.dictionary(),items);
        db.update("""
                INSERT INTO preference.catalog_replica_state(singleton,catalog_version,dictionary_version,manifest_hash)
                VALUES(true,?,?,?) ON CONFLICT(singleton) DO UPDATE SET catalog_version=excluded.catalog_version,
                  dictionary_version=excluded.dictionary_version, manifest_hash=excluded.manifest_hash, applied_at=now()
                """,release.version(),release.dictionary(),release.hash());
    }

    // 검수된 대응표 없이 과거 스와이프와 직접 입력의 의미를 새 사전으로 옮기지 않는다.
    private void guardIngredients(String target) {
        db.execute("LOCK TABLE preference.user_constraint IN SHARE MODE");
        boolean affected=Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM preference.user_constraint c
                  JOIN preference.user_preference u USING(user_id)
                  LEFT JOIN preference.swipe_action a ON a.action_id=c.source_action_id AND a.user_id=c.user_id
                    AND a.preference_epoch=c.preference_epoch AND a.action_type='CANNOT_EAT'
                 WHERE c.status='ACTIVE' AND c.target_type='INGREDIENT'
                   AND (c.source_type='DIRECT' OR (c.preference_epoch=u.preference_epoch
                        AND a.dictionary_version IS DISTINCT FROM ?)))
                """,Boolean.class,target));
        check(!affected,"ingredient mapping required");
    }

    private void applyDefinitions(CatalogRelease release) {
        String definitions=json.writeValueAsString(release.definitions());
        db.update("""
                INSERT INTO preference.attribute_definition_snapshot(dictionary_version,attribute_id,scope,kind,value,match_eligible)
                SELECT ?,k,v->>'scope',v->>'kind',v->>'value',(v->>'eligible')::boolean
                FROM jsonb_each(?::jsonb) d(k,v) ON CONFLICT DO NOTHING
                """,release.dictionary(),definitions);
        int matches=db.queryForObject("""
                SELECT count(*) FROM jsonb_each(?::jsonb) d(k,v)
                JOIN preference.attribute_definition_snapshot a ON a.dictionary_version=? AND a.attribute_id=k
                  AND (a.scope,a.kind,a.value,a.match_eligible)=(v->>'scope',v->>'kind',v->>'value',(v->>'eligible')::boolean)
                """,Integer.class,definitions,release.dictionary());
        check(matches==release.definitions().size(),"dictionary conflict");
    }

    private void applyProducts(String items,String copies,CatalogRelease release) {
        // 판에서 빠져도 일반 사본, 삭제 표식, 찜과 과거 노출은 남긴다.
        db.update("""
                UPDATE preference.product_snapshot SET source_payload=source_payload-'recommendationV2'
                WHERE source_payload->'recommendationV2' IS NOT NULL
                  AND product_id NOT IN (SELECT x->>'productId' FROM jsonb_array_elements(?::jsonb) x)
                """,items);
        int applied=db.update("""
                INSERT INTO preference.product_snapshot AS p
                  (product_id,name,brand,department,image_url,price_krw,list_price_krw,is_sold_out,recommendable,
                   mode_scope,semantic_id,source_review_count,source_average_rating,catalog_version,source_revision,source_payload)
                SELECT c->>'productId',c->>'name',c->>'brand',i->>'departmentId',c->'imageUrls'->>0,
                  coalesce(c->>'discountPrice',c->>'price')::numeric,(c->>'price')::numeric,(c->>'soldOut')::boolean,
                  (i->>'recommendable')::boolean,c->>'modeScope',c->>'semanticId',(c->>'reviewCount')::bigint,
                  (c->>'rating')::numeric,c->>'catalogVersion',(c->>'sourceRevision')::bigint,
                  jsonb_build_object('catalogCopy',c,'recommendationV2',i || jsonb_build_object('catalogVersion',?::text))
                FROM jsonb_array_elements(?::jsonb) i JOIN jsonb_array_elements(?::jsonb) c
                  ON i->>'productId'=c->>'productId' AND i->>'productVersion'=c->>'sourceRevision'
                WHERE c->>'deletedAt' IS NULL AND c->>'saleStatus'=i->>'saleStatus'
                ON CONFLICT(product_id) DO UPDATE SET
                  name=excluded.name,brand=excluded.brand,department=excluded.department,image_url=excluded.image_url,
                  price_krw=excluded.price_krw,list_price_krw=excluded.list_price_krw,is_sold_out=excluded.is_sold_out,
                  recommendable=excluded.recommendable,mode_scope=excluded.mode_scope,semantic_id=excluded.semantic_id,
                  source_review_count=excluded.source_review_count,source_average_rating=excluded.source_average_rating,
                  catalog_version=excluded.catalog_version,source_revision=excluded.source_revision,deleted_at=NULL,
                  source_payload=coalesce(p.source_payload,'{}'::jsonb)||excluded.source_payload,received_at=now()
                WHERE p.source_revision<excluded.source_revision OR
                  (p.source_revision=excluded.source_revision AND p.deleted_at IS NULL
                   AND (p.is_sold_out IS NULL OR p.is_sold_out=excluded.is_sold_out)
                   AND (p.recommendable IS NOT FALSE OR excluded.recommendable IS FALSE))
                """,release.version(),items,copies);
        check(applied==release.items().size(),"missing or stale product copy");
    }
}
