-- WBS 3.6.3: 커뮤니티 검색(API-COM-007)의 부분 일치 색인. 한 글자와 두 글자 검색도 색인을 쓴다.
-- 확장은 관리자가 community 스키마에 먼저 설치한다(로컬 01-schemas.sh, AWS db_init.sh). 설치돼 있으면 이 줄은 넘어가고,
-- 없으면 서비스 계정에 권한이 없어 여기서 실패한다.
CREATE EXTENSION IF NOT EXISTS pg_bigm;

-- 색인 식은 PostRepository의 검색 식과 똑같아야 쓰인다. LIKE만 색인을 쓰고 ILIKE는 쓰지 못한다.
CREATE INDEX ix_post__title_bigm
    ON post USING gin (lower(normalize(title, NFKC)) gin_bigm_ops);
CREATE INDEX ix_post__introduction_bigm
    ON post USING gin (lower(normalize(introduction, NFKC)) gin_bigm_ops);
CREATE INDEX ix_post_product__name_bigm
    ON post_product USING gin (lower(normalize(product_name_snapshot, NFKC)) gin_bigm_ops);
CREATE INDEX ix_product_snapshot__brand_bigm
    ON product_snapshot USING gin (lower(normalize(brand, NFKC)) gin_bigm_ops);
-- normalized_name은 저장할 때 이미 정규화한 값이다
CREATE INDEX ix_hashtag__normalized_name_bigm
    ON hashtag USING gin (normalized_name gin_bigm_ops);
