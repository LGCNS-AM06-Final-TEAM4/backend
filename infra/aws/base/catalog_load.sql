-- 상품 배치를 비어 있는 catalog DB에 처음 넣는다. catalog_load.sh가 해시를 확인한 뒤 catalog_svc 계정으로 실행한다.
-- 전부 한 트랜잭션이라 중간에 실패하면 아무것도 남지 않는다. 상품이 이미 있으면 멈춘다.
-- 받은 파일이 있는 폴더에서 psql로 실행한다 (\copy와 `cat`이 그 폴더를 읽는다).
--
-- TODO(team): 아래 네 칸은 원본에 값이 없거나 맞지 않아서 가정으로 채웠다. 1)~3)은 catalog 담당 한 명이 괜찮다고 했고 다른 한 명의 확인이 남았다
--   1) product_option.sku_id = product_id, option_name = '기본' (원본에 SKU가 없음)
--   2) attribute_definition.normalized_value는 500자에서 자름 (칸 길이가 500인데 193개가 더 길다. 원래 값은 value에 그대로 있음)
--   3) attribute_definition.role = kind와 같은 값 (필수 칸인데 원본에 없음)
--   4) product.mode_scope는 테이블 기본값 UNMAPPED (원본에 없음. 조합 담당 확인 전)
\set ON_ERROR_STOP on
\getenv search_version SEARCH_DICTIONARY_VERSION
\getenv attribute_version ATTRIBUTE_DICTIONARY_VERSION
\set manifest `cat manifest.json`
\set attrs `cat raw/attribute-dictionary.json`
\set allergens `cat raw/allergen-code-dictionary.json`
\set homecat `printf %s "$HOME_CATEGORIES_GZ" | base64 -d | gzip -d`
SET client_min_messages = warning;
BEGIN;
SELECT pg_advisory_xact_lock(hashtext('catalog.initial-load')) \g /dev/null
-- catalog_release에는 추천용 발행판(rec-)도 있어서 아래 대조와 상태 변경은 이 배치의 버전만 본다
SELECT set_config('catalog_load.version', :'manifest'::jsonb->>'catalogVersion', true) \g /dev/null
DO $$ BEGIN IF EXISTS (SELECT 1 FROM catalog.product) THEN RAISE EXCEPTION '이미 상품이 있어요. 첫 적재에서만 써요'; END IF;
  IF EXISTS (SELECT 1 FROM catalog.category) THEN RAISE EXCEPTION '카테고리가 이미 있어요. 누가 넣었는지 먼저 확인해요'; END IF; END $$;

-- 검색이 찾는 사전 버전(SEARCH_DICTIONARY_VERSION)과 이 배치의 알레르기 사전 버전이 같아야 한다
SELECT set_config('catalog_load.dictionary_ok', (count(*) > 0 AND bool_and(a->>'policy' IS NOT DISTINCT FROM :'search_version'))::text, true)
  FROM jsonb_array_elements(:'allergens'::jsonb) a \g /dev/null
DO $$ BEGIN IF NOT current_setting('catalog_load.dictionary_ok')::boolean THEN
  RAISE EXCEPTION '알레르기 사전 버전이 SEARCH_DICTIONARY_VERSION과 달라요'; END IF; END $$;

-- catalog_svc에는 TEMP 권한이 없어서 자기 스키마에 임시로 만들고 같은 트랜잭션에서 지운다
CREATE TABLE catalog.load_product  (doc jsonb NOT NULL);
CREATE TABLE catalog.load_evidence (doc jsonb NOT NULL);
\copy catalog.load_product  FROM 'curated/products.jsonl'      WITH (FORMAT csv, QUOTE E'\x01', DELIMITER E'\x02')
\copy catalog.load_evidence FROM 'raw/allergen-evidence.jsonl' WITH (FORMAT csv, QUOTE E'\x01', DELIMITER E'\x02')
ANALYZE catalog.load_product;

INSERT INTO catalog.catalog_release (catalog_version, manifest, status)
SELECT m->>'catalogVersion', m - 'bucket', 'STAGING' FROM (SELECT :'manifest'::jsonb m) x;

-- 상품 검색은 알레르기 사전 행이 PUBLISHED로 있어야 된다
INSERT INTO catalog.dictionary_release (dictionary_version, content_sha256, status)
SELECT v.ver, f->>'sha256', 'PUBLISHED'
  FROM (VALUES ('allergen_dictionary', :'search_version'), ('attribute_dictionary', :'attribute_version')) v(role, ver)
  JOIN jsonb_array_elements(:'manifest'::jsonb->'files') f ON f->>'role' = v.role;

-- TODO(team) 2), 3): normalized_value 500자 자르기, role = kind
INSERT INTO catalog.attribute_definition (attribute_id, dictionary_version, scope, kind, value, normalized_value, match_eligible, role)
SELECT a->>'id', :'attribute_version', a->>'scope', a->>'kind', a->>'value',
       left(lower(normalize(a->>'value', NFKC)), 500), (a->>'match_eligible')::boolean, a->>'kind'
  FROM jsonb_array_elements(:'attrs'::jsonb) a;

-- 홈 카테고리 12개. ID와 이름은 catalog-service의 HomeCategoryMapper LABELS와 같아야 한다
INSERT INTO catalog.category (category_id, name) VALUES
  ('meat_egg', '고기·달걀'), ('seafood', '해산물'), ('vegetable', '채소'), ('rice_noodle_tofu', '쌀·면·두부'),
  ('dairy', '유제품'), ('side_deli', '반찬·델리'), ('convenience_meal', '간편식·밀키트'), ('snack_dessert', '간식·디저트'),
  ('fruit_nut', '과일·견과'), ('beverage_coffee', '음료·커피'), ('health_food', '건강식품'), ('seasoning_oil', '양념·오일');

-- category_id는 catalog-service의 home-categories.json에서 department와 전체 경로가 같은 줄로 정한다
-- TODO(team) 4): mode_scope는 넣지 않는다
INSERT INTO catalog.product (product_id, name, brand, department, category_id, category_path, image_url, product_url, unit,
       ingredients_text, allergens_text, storage_text, price_krw, list_price_krw, discount_rate, is_sold_out, recommendable,
       source_review_count, source_average_rating, popularity_score, home_chip, catalog_version)
SELECT d->>'product_id', d->>'name', d->>'brand', d->>'department', h->>'homeCategoryId', d->'category_path', d->>'image_url', d->>'product_url', d->>'unit',
       d->>'ingredients_text', d->>'allergens_text', d->>'storage', (d->>'price_krw')::numeric, (d->>'list_price_krw')::numeric,
       (d->>'discount_rate')::numeric, (d->>'is_sold_out')::boolean, (d->>'recommendable')::boolean,
       (d->>'review_count')::bigint, (d->>'average_rating')::numeric, (d->>'popularity_score')::float8, d->>'home_chip',
       :'manifest'::jsonb->>'catalogVersion'
  FROM (SELECT doc d FROM catalog.load_product) x
  LEFT JOIN jsonb_array_elements(:'homecat'::jsonb) h ON h->>'department' = d->>'department' AND h->'path' = d->'category_path';

-- 상품 종류(product_type_id)도 속성이다. 한 상품에 같은 번호가 여러 번 있으면 한 번만 넣고, 사전에 없는 번호가 있으면 외래 키 오류로 전부 취소된다
INSERT INTO catalog.product_attribute (product_id, dictionary_version, attribute_id)
SELECT doc->>'product_id', :'attribute_version', i.id
  FROM catalog.load_product, jsonb_each(doc->'attribute_ids') k, jsonb_array_elements_text(k.value) i(id)
UNION
SELECT doc->>'product_id', :'attribute_version', doc->>'product_type_id'
  FROM catalog.load_product WHERE doc->>'product_type_id' IS NOT NULL;

-- 확인 상태는 데이터를 따른다. VERIFIED만 VERIFIED이고 나머지(원문 없음, 보류 등)는 모두 UNVERIFIED다
INSERT INTO catalog.product_allergen (allergen_code, relation_type, product_id, verification_status, evidence)
WITH ev AS (
  SELECT doc->>'product_id' pid, doc->>'role' src, c.code, string_agg(DISTINCT doc->>'text', E'\n') txt
    FROM catalog.load_evidence, jsonb_array_elements_text(doc->'codes') c(code) GROUP BY 1, 2, 3)
SELECT c.code, r.rel, p.doc->>'product_id',
       CASE WHEN p.doc->>'allergen_verification_status' = 'VERIFIED' THEN 'VERIFIED' ELSE 'UNVERIFIED' END, ev.txt
  FROM catalog.load_product p
 CROSS JOIN (VALUES ('CONTAINED','CONTAINS','allergen_codes_contained'),('MAY_CONTAIN','MAY_CONTAIN','allergen_codes_may_contain')) r(src, rel, field)
 CROSS JOIN LATERAL jsonb_array_elements_text(p.doc->r.field) c(code)
  LEFT JOIN ev ON ev.pid = p.doc->>'product_id' AND ev.src = r.src AND ev.code = c.code;

-- TODO(team) 1): 상품마다 기본 옵션 하나
INSERT INTO catalog.product_option (sku_id, product_id, option_name, price_krw, sale_status)
SELECT product_id, product_id, '기본', price_krw, CASE WHEN is_sold_out THEN 'SOLD_OUT' ELSE 'ON_SALE' END FROM catalog.product;
INSERT INTO catalog.inventory (sku_id, available_quantity)
SELECT doc->>'product_id', (doc->>'stock_quantity')::int FROM catalog.load_product;

-- 추천 후보 여부는 product에 칸이 없어서 배치 기록에 남긴다
INSERT INTO catalog.catalog_release_item (catalog_version, product_id, payload)
SELECT :'manifest'::jsonb->>'catalogVersion', doc->>'product_id',
       jsonb_build_object('projectCandidateEligible', doc->'project_candidate_eligible', 'recommendable', doc->'recommendable',
                          'initialStock', doc->'stock_quantity', 'preferenceMatchCandidateIds', doc->'preference_match_candidate_ids')
  FROM catalog.load_product;

-- 원본과 DB를 상품 하나씩 비교한다. 하나라도 다르면 전부 취소
DO $$ DECLARE src int; db int; diff int; nocat int; BEGIN
  SELECT count(*) INTO src FROM catalog.load_product; SELECT count(*) INTO db FROM catalog.product;
  SELECT count(*) INTO diff FROM catalog.load_product l FULL JOIN catalog.product p ON p.product_id = l.doc->>'product_id'
   WHERE p.product_id IS NULL OR l.doc IS NULL OR p.name IS DISTINCT FROM l.doc->>'name'
      OR p.price_krw IS DISTINCT FROM (l.doc->>'price_krw')::numeric OR p.is_sold_out IS DISTINCT FROM (l.doc->>'is_sold_out')::boolean
      OR p.recommendable IS DISTINCT FROM (l.doc->>'recommendable')::boolean;
  IF src <> db OR diff <> 0 OR src IS DISTINCT FROM (SELECT (manifest->>'loadableRows')::int FROM catalog.catalog_release
       WHERE catalog_version = current_setting('catalog_load.version')) THEN
    RAISE EXCEPTION '대조 실패: 원본 % / DB % / 다른 상품 %', src, db, diff; END IF;
  SELECT count(*) INTO nocat FROM catalog.product WHERE category_id IS NULL;
  IF nocat > 0 THEN RAISE EXCEPTION 'home-categories.json에 없는 분류의 상품이 %개 있어요', nocat; END IF;
END $$;
UPDATE catalog.catalog_release SET status = 'VALIDATED' WHERE catalog_version = current_setting('catalog_load.version');
DROP TABLE catalog.load_product, catalog.load_evidence;
-- 몇 분 걸릴 수 있다. 여기서 실패해도 전부 취소되게 COMMIT 앞에서 한다
ANALYZE catalog.category, catalog.product, catalog.product_attribute, catalog.product_allergen, catalog.product_option, catalog.inventory;
COMMIT;
