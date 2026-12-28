-- 적재 뒤 건수를 예상과 비교하고, 대조 도구(combination-service/scripts/run_catalog_load_integration.py)에 넣을 JSON을 찍는다. 읽기만 한다.
-- 예상 건수(:e_...)는 catalog_load.sh가 받은 파일에서 따로 세어 넘긴다. 데이터가 바뀌어도 이 파일은 고치지 않는다.
\set ON_ERROR_STOP on
\pset footer off
\getenv batch_id BATCH_ID
\getenv attribute_version ATTRIBUTE_DICTIONARY_VERSION
\getenv search_version SEARCH_DICTIONARY_VERSION
\set v 'catalog-' :batch_id
SELECT * FROM (
  SELECT 1 no, '상품 전체' item, :e_products expected, count(*) actual FROM catalog.product WHERE catalog_version = :'v'
  UNION ALL SELECT 2, '추천 후보', :e_candidate, count(*) FROM catalog.catalog_release_item WHERE catalog_version = :'v' AND payload->'projectCandidateEligible' = 'true'
  UNION ALL SELECT 3, '추천 제외', :e_excluded, count(*) FROM catalog.catalog_release_item WHERE catalog_version = :'v' AND payload->'projectCandidateEligible' = 'false'
  UNION ALL SELECT 4, '제외: 품절', :e_sold_out, count(*) FROM catalog.product WHERE catalog_version = :'v' AND is_sold_out
  UNION ALL SELECT 5, '제외: 원천 추천 false', :e_not_recommendable, count(*) FROM catalog.product WHERE catalog_version = :'v' AND recommendable IS FALSE
  UNION ALL SELECT 6, '판매 상태를 모르는 상품', 0, count(*) FROM catalog.product WHERE catalog_version = :'v' AND is_sold_out IS NULL
  UNION ALL SELECT 7, '가격이 없거나 0원', 0, count(*) FROM catalog.product WHERE catalog_version = :'v' AND coalesce(price_krw, 0) <= 0
  UNION ALL SELECT 8, '속성 사전', :e_attributes, count(*) FROM catalog.attribute_definition WHERE dictionary_version = :'attribute_version'
  UNION ALL SELECT 9, '상품 속성 연결', :e_links, count(*) FROM catalog.product_attribute WHERE dictionary_version = :'attribute_version'
  UNION ALL SELECT 10, '알레르기: 들어 있음', :e_contains, count(*) FROM catalog.product_allergen WHERE relation_type = 'CONTAINS'
  UNION ALL SELECT 11, '알레르기: 들어 있을 수 있음', :e_may_contain, count(*) FROM catalog.product_allergen WHERE relation_type = 'MAY_CONTAIN'
  UNION ALL SELECT 12, '알레르기 표시가 있는 상품', :e_labeled, count(DISTINCT product_id) FROM catalog.product_allergen
  UNION ALL SELECT 13, '알레르기 검증 완료', :e_verified, count(*) FROM catalog.product_allergen WHERE verification_status = 'VERIFIED'
  UNION ALL SELECT 14, '옵션(SKU)', :e_products, count(*) FROM catalog.product_option
  UNION ALL SELECT 15, '재고 행', :e_products, count(*) FROM catalog.inventory
  UNION ALL SELECT 16, '공개된 사전', 2, count(*) FROM catalog.dictionary_release WHERE status = 'PUBLISHED' AND dictionary_version IN (:'attribute_version', :'search_version')
  UNION ALL SELECT 17, '재고 0과 품절이 어긋난 상품', 0, count(*) FROM catalog.product p JOIN catalog.inventory i ON i.sku_id = p.product_id WHERE p.is_sold_out <> (i.available_quantity = 0)
  UNION ALL SELECT 18, '상품과 재료 연결', 0, count(*) FROM catalog.product_ingredient
  UNION ALL SELECT 19, '알레르기가 확인된 상품', :e_verified_products, count(*) FROM (SELECT product_id FROM catalog.product_allergen GROUP BY 1 HAVING bool_and(verification_status = 'VERIFIED')) x
  UNION ALL SELECT 20, '카테고리', :e_categories, count(*) FROM catalog.category
  UNION ALL SELECT 21, 'category_id가 NULL인 상품', 0, count(*) FROM catalog.product WHERE catalog_version = :'v' AND category_id IS NULL
) t CROSS JOIN LATERAL (SELECT CASE WHEN expected = actual THEN '일치' ELSE '다름' END) r(result) ORDER BY no;
\echo '대조용 JSON (다음 한 줄)'
SELECT json_build_object('batchId', manifest->>'batchId', 'sourceSha256', manifest->>'sourceSha256', 'catalogVersion', catalog_version,
  'scope', 'BATCH_PRODUCT_ROWS', 'productRows', (SELECT count(*) FROM catalog.product p WHERE p.catalog_version = r.catalog_version),
  'differenceReasons', '[]'::json) FROM catalog.catalog_release r WHERE catalog_version = :'v' \g (tuples_only=on format=unaligned)
