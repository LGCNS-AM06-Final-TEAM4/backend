-- !!! 경고: 재고, 옵션, 카테고리까지 지운다. 서비스가 상품을 쓰기 시작한 뒤에는 실행하지 않는다 !!!
-- 재고 수량과 판매 상태가 사라지고, 다른 서비스가 저장해 둔 상품 ID(장바구니 · 주문 · 커뮤니티 · 취향)는 갈 곳을 잃는다.
-- 재고를 한 번이라도 바꾼 기록이 있으면 스스로 멈추지만, 다른 서비스가 상품을 쓰는지는 여기서 알 수 없다. 사람이 먼저 확인한다.
--
-- 이 배치로 처음 넣은 것만 한 트랜잭션으로 지운다. 실행: ACTION=undo (README "상품 데이터 넣기")
\set ON_ERROR_STOP on
\getenv batch_id BATCH_ID
\getenv attribute_version ATTRIBUTE_DICTIONARY_VERSION
\getenv search_version SEARCH_DICTIONARY_VERSION
\set v 'catalog-' :batch_id
\set homecat `printf %s "$HOME_CATEGORIES_GZ" | base64 -d | gzip -d`
BEGIN;
SELECT pg_advisory_xact_lock(hashtext('catalog.initial-load')) \g /dev/null
SELECT set_config('catalog_load.version', :'v', true), set_config('catalog_load.attribute_version', :'attribute_version', true) \g /dev/null
LOCK TABLE catalog.inventory, catalog.inventory_operation IN SHARE ROW EXCLUSIVE MODE;
DO $$ BEGIN
  IF NOT EXISTS (SELECT 1 FROM catalog.catalog_release WHERE catalog_version = current_setting('catalog_load.version')) THEN
    RAISE EXCEPTION '이 배치로 넣은 기록이 없어요'; END IF;
  IF NOT EXISTS (SELECT 1 FROM catalog.dictionary_release WHERE dictionary_version = current_setting('catalog_load.attribute_version')) THEN
    RAISE EXCEPTION '속성 사전 버전이 넣을 때와 달라요'; END IF;
  IF EXISTS (SELECT 1 FROM catalog.inventory_operation)
     OR EXISTS (SELECT 1 FROM catalog.inventory WHERE inventory_version > 0 OR reserved_quantity > 0) THEN
    RAISE EXCEPTION '재고를 이미 쓰기 시작해서 되돌리지 않아요'; END IF;
END $$;
DELETE FROM catalog.catalog_release_item WHERE catalog_version = :'v';
DELETE FROM catalog.inventory i USING catalog.product_option o, catalog.product p WHERE i.sku_id = o.sku_id AND o.product_id = p.product_id AND p.catalog_version = :'v';
DELETE FROM catalog.product_option o USING catalog.product p WHERE o.product_id = p.product_id AND p.catalog_version = :'v';
DELETE FROM catalog.product_allergen a USING catalog.product p WHERE a.product_id = p.product_id AND p.catalog_version = :'v';
DELETE FROM catalog.product_attribute a USING catalog.product p WHERE a.product_id = p.product_id AND p.catalog_version = :'v';
DELETE FROM catalog.product WHERE catalog_version = :'v';
DELETE FROM catalog.category WHERE category_id IN (SELECT h->>'homeCategoryId' FROM jsonb_array_elements(:'homecat'::jsonb) h);
DELETE FROM catalog.attribute_definition WHERE dictionary_version = :'attribute_version';
DELETE FROM catalog.dictionary_release WHERE dictionary_version IN (:'attribute_version', :'search_version');
DELETE FROM catalog.catalog_release WHERE catalog_version = :'v';
COMMIT;
