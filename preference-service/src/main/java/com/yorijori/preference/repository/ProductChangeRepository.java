package com.yorijori.preference.repository;

import com.yorijori.preference.dto.ProductChangedEvent;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * EVT-006으로 갱신하는 일반 상품 사본. 추천 입력(source_payload의 recommendationV2·catalogCopy,
 * product_attribute_snapshot, catalog_replica_state)은 추천판 적용({@link CatalogReplicaRepository})만 바꾼다.
 * 상품 판이 추천판의 productVersion과 달라지면 다음 추천판이 확인할 때까지 추천에서 빠진다.
 */
@Repository
@RequiredArgsConstructor
public class ProductChangeRepository {
    private final JdbcTemplate db;
    private final JsonMapper json;

    public record Applied(int changed, int deleted, int supplemented) {}
    public record Recommended(JsonNode item, JsonNode copy) {}

    /**
     * 추천판 적용과 같은 테이블 잠금을 상품 행보다 먼저 잡는다. 두 작업이 여러 상품을 서로 다른 순서로 잠가 생기는
     * 교착을 막고, 추천판 적용 도중의 상품 사본을 이벤트가 바꾸지 않게 한다. 홈 조회의 FOR SHARE는 막지 않는다.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Applied apply(ProductChangedEvent event) {
        db.execute("LOCK TABLE preference.catalog_replica_state IN SHARE ROW EXCLUSIVE MODE");
        String changed = json.writeValueAsString(event.changed());
        return new Applied(upsert(changed, event.catalogVersion()), delete(event), supplement(changed));
    }

    // price는 정가, discountPrice는 판매가다. 모르는 값(null)을 다른 값으로 채우지 않는다.
    private int upsert(String products, String catalogVersion) {
        return db.update("""
                INSERT INTO preference.product_snapshot AS p
                  (product_id,name,brand,department,category_leaf,image_url,product_url,unit,price_krw,list_price_krw,
                   is_sold_out,recommendable,mode_scope,semantic_id,allergen_labels,source_review_count,
                   source_average_rating,catalog_version,source_revision,source_payload)
                SELECT x->>'productId',x->>'name',x->>'brand',x->>'department',x->>'categoryLeaf',x->>'imageUrl',
                  x->>'productUrl',x->>'unit',(x->>'discountPrice')::numeric,(x->>'price')::numeric,
                  (x->>'soldOut')::boolean,(x->>'recommendable')::boolean,x->>'modeScope',x->>'semanticId',
                  nullif(x->'allergenLabels','null'::jsonb),(x->>'reviewCount')::bigint,(x->>'averageRating')::numeric,
                  ?,(x->>'sourceRevision')::bigint,jsonb_build_object('categoryId',x->'categoryId','catalogEvent',x)
                FROM jsonb_array_elements(?::jsonb) x ORDER BY (x->>'productId') COLLATE "C"
                ON CONFLICT(product_id) DO UPDATE SET
                  name=excluded.name,brand=excluded.brand,department=excluded.department,
                  category_leaf=excluded.category_leaf,image_url=excluded.image_url,product_url=excluded.product_url,
                  unit=excluded.unit,price_krw=excluded.price_krw,list_price_krw=excluded.list_price_krw,
                  is_sold_out=excluded.is_sold_out,recommendable=excluded.recommendable,mode_scope=excluded.mode_scope,
                  semantic_id=excluded.semantic_id,allergen_labels=excluded.allergen_labels,
                  source_review_count=excluded.source_review_count,source_average_rating=excluded.source_average_rating,
                  catalog_version=excluded.catalog_version,source_revision=excluded.source_revision,deleted_at=NULL,
                  source_payload=coalesce(p.source_payload,'{}'::jsonb)||excluded.source_payload,received_at=now()
                WHERE p.source_revision<excluded.source_revision
                """, catalogVersion, products);
    }

    /**
     * 추천판이 먼저 저장한 판과 같은 판의 이벤트다. 상품 판과 판매·추천·안전 판정에 쓰는 값은 바꾸지 않고,
     * 추천판이 주지 않는 열만 채워 도착 순서와 관계없이 같은 사본이 되게 한다. 같은 판을 이미 이벤트로 받았으면 무시한다.
     */
    private int supplement(String products) {
        return db.update("""
                UPDATE preference.product_snapshot p SET category_leaf=x->>'categoryLeaf',product_url=x->>'productUrl',
                  unit=x->>'unit',allergen_labels=nullif(x->'allergenLabels','null'::jsonb),
                  source_payload=p.source_payload||jsonb_build_object('categoryId',x->'categoryId','catalogEvent',x)
                FROM jsonb_array_elements(?::jsonb) x
                WHERE p.product_id=x->>'productId' AND p.source_revision=(x->>'sourceRevision')::bigint
                  AND p.deleted_at IS NULL
                  AND p.source_payload->'recommendationV2'->>'productVersion'=x->>'sourceRevision'
                  AND p.source_payload->'catalogEvent'->>'sourceRevision' IS DISTINCT FROM x->>'sourceRevision'
                """, products);
    }

    // 사본이 없는 상품도 표식을 남긴다. 늦게 온 이전 판의 이벤트가 상품을 되살리지 못하게 한다.
    private int delete(ProductChangedEvent event) {
        return db.update("""
                INSERT INTO preference.product_snapshot AS p
                  (product_id,name,catalog_version,source_revision,source_payload,deleted_at)
                SELECT x->>'productId','(삭제된 상품)',?,(x->>'sourceRevision')::bigint,
                  jsonb_build_object('catalogEvent',x),?
                FROM jsonb_array_elements(?::jsonb) x ORDER BY (x->>'productId') COLLATE "C"
                ON CONFLICT(product_id) DO UPDATE SET catalog_version=excluded.catalog_version,
                  source_revision=excluded.source_revision,deleted_at=excluded.deleted_at,
                  source_payload=coalesce(p.source_payload,'{}'::jsonb)||excluded.source_payload,received_at=now()
                WHERE p.source_revision<excluded.source_revision
                """, event.catalogVersion(), event.changedAt(), json.writeValueAsString(event.deleted()));
    }

    /** 적용판에 속한 상품의 추천 입력 원문. 상품 ID 바이트 순서라 추천판 해시를 다시 계산할 수 있다. */
    public List<Recommended> recommended(String version) {
        return db.query("""
                SELECT (source_payload->'recommendationV2')-'catalogVersion',source_payload->'catalogCopy'
                  FROM preference.product_snapshot
                 WHERE source_payload->'recommendationV2'->>'catalogVersion'=? AND source_payload->'catalogCopy' IS NOT NULL
                 ORDER BY product_id COLLATE "C"
                """, (r, i) -> new Recommended(json.readTree(r.getString(1)), json.readTree(r.getString(2))), version);
    }
}
