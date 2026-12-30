package com.yorijori.preference.repository;

import static com.yorijori.preference.domain.CatalogRelease.check;
import com.yorijori.preference.domain.CatalogRelease;
import java.util.*;
import java.util.function.Supplier;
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

    /** ingredientRelease가 null이면 유효한 재료판을 확인하지 못한 상태다. */
    public record Applied(String version,String hash,String dictionary,String ingredientRelease) {
        public Applied(String version,String hash,String dictionary) { this(version,hash,dictionary,null); }
    }

    /**
     * 재료 제약을 저장하는 트랜잭션이 끝날 때까지 적용판 교체를 막는다. 사용자 행을 잠근 뒤에 호출한다.
     * 교체 쪽도 사용자 행, 적용판 행 순서로 잠가 교착을 피한다.
     */
    public void holdCurrent() {
        db.queryForList("SELECT catalog_version FROM preference.catalog_replica_state WHERE singleton FOR SHARE",
                String.class);
    }

    public boolean lockCurrent(String version) {
        return !db.queryForList("SELECT catalog_version FROM preference.catalog_replica_state "
                +"WHERE singleton AND catalog_version=? FOR SHARE",String.class,version).isEmpty();
    }

    public Optional<Applied> current() {
        return db.query("SELECT catalog_version,manifest_hash,dictionary_version,ingredient_release_version "
                +"FROM preference.catalog_replica_state WHERE singleton",
                (r,i)->new Applied(r.getString(1),r.getString(2).trim(),r.getString(3),r.getString(4))).stream().findFirst();
    }

    // 늦게 수신한 철회 응답으로 다른 프로세스가 적용한 새 판을 해제하지 않는다.
    // 일반 상품 사본과 과거 노출·학습 근거는 유지한다.
    public void revoke(String version) {
        db.update("DELETE FROM preference.catalog_replica_state WHERE singleton AND catalog_version=?",version);
    }

    // 외부 호출을 마친 후 적용자끼리 직렬화한다. 늦게 도착한 요청은 다음 동기화에서 재검증한다.
    // remap은 적용판을 바꾸기 직전에 같은 트랜잭션에서 실행한다. 실패하면 상품 사본까지 함께 되돌린다.
    @Transactional
    public <T> T apply(Optional<Applied> expected, CatalogRelease release, Collection<JsonNode> copies, Supplier<T> remap) {
        db.execute("LOCK TABLE preference.catalog_replica_state IN SHARE ROW EXCLUSIVE MODE");
        check(current().equals(expected),"concurrent publication");
        // 추천판 이름은 manifest 해시라 같은 판의 재료판은 바뀌지 않는다. 컬럼 추가 전에 적용한 판만 NULL에서 채운다.
        expected.filter(now->now.version().equals(release.version()) && now.ingredientRelease()!=null)
                .ifPresent(now->check(now.ingredientRelease().equals(release.ingredientRelease()),"ingredient release changed"));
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
        T result=remap.get();
        db.update("""
                INSERT INTO preference.catalog_replica_state(singleton,catalog_version,dictionary_version,manifest_hash,
                  ingredient_release_version)
                VALUES(true,?,?,?,?) ON CONFLICT(singleton) DO UPDATE SET catalog_version=excluded.catalog_version,
                  dictionary_version=excluded.dictionary_version, manifest_hash=excluded.manifest_hash,
                  ingredient_release_version=excluded.ingredient_release_version, applied_at=now()
                """,release.version(),release.dictionary(),release.hash(),release.ingredientRelease());
        return result;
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
