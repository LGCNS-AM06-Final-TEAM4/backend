-- community-service 테이블 (스키마: community, 계정: community_svc)
-- WBS 2.7.1 · 기준: 12/18 ERD 초안(community-service_함석원_확정) + API 명세서 v1.0 community 탭(2.7.2 확정)
-- ERD 대비 보완: UNIQUE(post.purchase_combination_id, hashtag.normalized_name, 순서 컬럼),
--               post.like_count(인기순 정렬용 집계), 조회·커서 인덱스
-- 삭제 처리(12/19 회의, API 명세서 개요 '삭제 처리'): 게시글·최근 검색어는 행을 지우지 않고 상태로 관리한다.
--   게시글 하위 FK는 CASCADE 없이 두어, 하위 데이터가 있는 게시글을 실수로 DELETE하면 거부된다.
--   상태 값 이름과 보관 기간은 미정이라 post.status에는 허용 값 CHECK를 아직 두지 않는다.
-- 다른 서비스 스키마는 참조하지 않는다. 사용자·상품·구매 조합 ID는 다른 서비스의 값을 문자열로만 보관한다.

-- 게시글: 본인이 결제한 구매 조합 1개당 1개
CREATE TABLE post (
    post_id                  VARCHAR(64)  NOT NULL,
    author_user_id           VARCHAR(64)  NOT NULL,
    author_nickname_snapshot VARCHAR(10)  NOT NULL,
    purchase_combination_id  VARCHAR(64)  NOT NULL,
    purchase_order_id        VARCHAR(64)  NOT NULL,
    purchase_verified_at     TIMESTAMPTZ  NOT NULL,
    title                    VARCHAR(30)  NOT NULL,
    introduction             VARCHAR(100) NULL,
    situation_code           VARCHAR(100) NOT NULL,
    servings                 INT          NULL,
    like_count               INT          NOT NULL DEFAULT 0,
    status                   VARCHAR(20)  NOT NULL DEFAULT 'PUBLISHED', -- 삭제 상태 값 이름은 미정(개요 '삭제 처리')
    published_at             TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at               TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT pk_post PRIMARY KEY (post_id),
    -- 상태와 관계없이 적용: 삭제 상태가 된 게시글의 구매 조합도 다시 게시할 수 없다(의도).
    -- order-service의 공유 상태(API-ORD-I04 shared=true)를 되돌리는 계약이 없어, 재게시를 허용하면 두 서비스가 어긋난다.
    -- 재게시를 허용하기로 하면 WHERE status = 'PUBLISHED' 부분 UNIQUE와 공유 해제 계약을 함께 설계한다.
    CONSTRAINT uq_post__purchase_combination UNIQUE (purchase_combination_id),
    -- 공백 문자(탭·줄바꿈·전각 공백 포함)만 있는 제목 거부. [:space:] 판정은 DB 로케일을 따른다
    CONSTRAINT ck_post__title_not_blank CHECK (title ~ '[^[:space:]]'),
    CONSTRAINT ck_post__servings_positive CHECK (servings IS NULL OR servings > 0),
    CONSTRAINT ck_post__like_count_non_negative CHECK (like_count >= 0)
);

-- 최신순 피드(API-COM-001·007 LATEST) 커서: published_at, post_id
CREATE INDEX ix_post__feed
    ON post (published_at DESC, post_id DESC)
    WHERE status = 'PUBLISHED';

-- 인기순 피드(API-COM-001·007·017 POPULAR) 커서: like_count, published_at, post_id
CREATE INDEX ix_post__popular
    ON post (like_count DESC, published_at DESC, post_id DESC)
    WHERE status = 'PUBLISHED';

-- 내 피드 올린 탭(API-COM-012 POSTED), 올린 피드 수(API-COM-013), 탈퇴 삭제(EVT-001)
CREATE INDEX ix_post__author
    ON post (author_user_id, published_at DESC);

-- 게시 상품: 게시할 때 order-service(API-ORD-I02)에서 받은 결제 구성을 복사
CREATE TABLE post_product (
    post_id               VARCHAR(64)   NOT NULL,
    position              INT           NOT NULL,
    product_id            VARCHAR(64)   NOT NULL,
    sku_id                VARCHAR(64)   NULL,
    quantity              INT           NOT NULL,
    role                  VARCHAR(20)   NULL,
    product_name_snapshot TEXT          NOT NULL,
    paid_unit_price_krw   NUMERIC(14,2) NULL,
    CONSTRAINT pk_post_product PRIMARY KEY (post_id, position),
    CONSTRAINT fk_post_product__post FOREIGN KEY (post_id) REFERENCES post (post_id),
    CONSTRAINT ck_post_product__quantity_positive CHECK (quantity > 0)
);

-- 브랜드 검색·자동완성(API-COM-007·008)에서 상품 → 게시글 역조회
CREATE INDEX ix_post_product__product ON post_product (product_id);

-- 게시 사진: 1~5장, position 순서(첫 장이 대표)
CREATE TABLE post_photo (
    photo_id  VARCHAR(64) NOT NULL,
    post_id   VARCHAR(64) NOT NULL,
    position  INT         NOT NULL,
    image_url TEXT        NOT NULL,
    CONSTRAINT pk_post_photo PRIMARY KEY (photo_id),
    CONSTRAINT uq_post_photo__post_position UNIQUE (post_id, position),
    CONSTRAINT fk_post_photo__post FOREIGN KEY (post_id) REFERENCES post (post_id)
);

-- 해시태그 사전: 정규화한 이름으로 하나만 둔다
CREATE TABLE hashtag (
    hashtag_id      VARCHAR(64)  NOT NULL,
    name            VARCHAR(100) NOT NULL,
    normalized_name VARCHAR(100) NOT NULL,
    CONSTRAINT pk_hashtag PRIMARY KEY (hashtag_id),
    CONSTRAINT uq_hashtag__normalized_name UNIQUE (normalized_name)
);

-- 게시글-해시태그: 1~5개, position 순서. 같은 태그는 한 번만(PK)
CREATE TABLE post_hashtag (
    post_id    VARCHAR(64) NOT NULL,
    hashtag_id VARCHAR(64) NOT NULL,
    position   INT         NOT NULL,
    CONSTRAINT pk_post_hashtag PRIMARY KEY (post_id, hashtag_id),
    CONSTRAINT uq_post_hashtag__post_position UNIQUE (post_id, position),
    CONSTRAINT fk_post_hashtag__post FOREIGN KEY (post_id) REFERENCES post (post_id),
    CONSTRAINT fk_post_hashtag__hashtag FOREIGN KEY (hashtag_id) REFERENCES hashtag (hashtag_id)
);

-- 해시태그 검색(API-COM-007), 인기 해시태그 집계(API-COM-011)
CREATE INDEX ix_post_hashtag__hashtag ON post_hashtag (hashtag_id);

-- 좋아요: 사용자당 피드 1번(PK). post.like_count와 같은 트랜잭션에서 맞춘다
CREATE TABLE post_like (
    user_id    VARCHAR(64) NOT NULL,
    post_id    VARCHAR(64) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT pk_post_like PRIMARY KEY (user_id, post_id),
    CONSTRAINT fk_post_like__post FOREIGN KEY (post_id) REFERENCES post (post_id)
);

CREATE INDEX ix_post_like__post ON post_like (post_id);

-- 북마크(피드 저장): 사용자당 피드 1번(PK)
CREATE TABLE post_bookmark (
    user_id    VARCHAR(64) NOT NULL,
    post_id    VARCHAR(64) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT pk_post_bookmark PRIMARY KEY (user_id, post_id),
    CONSTRAINT fk_post_bookmark__post FOREIGN KEY (post_id) REFERENCES post (post_id)
);

-- 내 피드 저장 탭(API-COM-012 BOOKMARKED) 저장 최신순
CREATE INDEX ix_post_bookmark__user_created ON post_bookmark (user_id, created_at DESC);
CREATE INDEX ix_post_bookmark__post ON post_bookmark (post_id);

-- 최근 검색어: 사용자당 정규화 검색어 1개(PK). 삭제(API-COM-010)와 10개 초과 정리(API-COM-007)는 deleted_at으로 표시한다.
-- 지운 검색어를 다시 검색하면 INSERT ... ON CONFLICT (user_id, normalized_query)
--   DO UPDATE SET deleted_at = NULL, searched_at = now(), query_text = EXCLUDED.query_text 로 되살린다.
CREATE TABLE recent_search (
    user_id          VARCHAR(64)  NOT NULL,
    normalized_query VARCHAR(255) NOT NULL,
    query_text       VARCHAR(255) NOT NULL,
    searched_at      TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    deleted_at       TIMESTAMPTZ  NULL,
    CONSTRAINT pk_recent_search PRIMARY KEY (user_id, normalized_query)
);

-- 최근 검색어 조회(API-COM-009)와 10개 초과분 찾기: 삭제되지 않은 것만
CREATE INDEX ix_recent_search__user_searched
    ON recent_search (user_id, searched_at DESC)
    WHERE deleted_at IS NULL;

-- 상품 복사본: catalog-service 상품 변경 이벤트(EVT-006)로 갱신. price_krw=판매가, list_price_krw=정가
CREATE TABLE product_snapshot (
    product_id            VARCHAR(64)   NOT NULL,
    name                  TEXT          NOT NULL,
    brand                 VARCHAR(255)  NULL,
    department            VARCHAR(100)  NULL,
    category_leaf         VARCHAR(100)  NULL,
    image_url             TEXT          NULL,
    product_url           TEXT          NULL,
    unit                  TEXT          NULL,
    price_krw             NUMERIC(14,2) NULL,
    list_price_krw        NUMERIC(14,2) NULL,
    is_sold_out           BOOLEAN       NULL,
    recommendable         BOOLEAN       NULL,
    mode_scope            VARCHAR(20)   NULL,
    semantic_id           VARCHAR(30)   NULL,
    allergen_labels       JSONB         NULL,
    source_review_count   BIGINT        NULL,
    source_average_rating NUMERIC(4,2)  NULL,
    catalog_version       VARCHAR(100)  NOT NULL,
    source_revision       BIGINT        NOT NULL,
    source_payload        JSONB         NULL,
    deleted_at            TIMESTAMPTZ   NULL,
    received_at           TIMESTAMPTZ   NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT pk_product_snapshot PRIMARY KEY (product_id)
);

-- 수신 이벤트: (consumer_name, event_id)로 중복 처리를 막는다
CREATE TABLE inbox_event (
    consumer_name      VARCHAR(100) NOT NULL,
    event_id           VARCHAR(64)  NOT NULL,
    source_service     VARCHAR(30)  NOT NULL,
    aggregate_id       VARCHAR(64)  NOT NULL,
    aggregate_revision BIGINT       NOT NULL,
    processed_at       TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT pk_inbox_event PRIMARY KEY (consumer_name, event_id)
);

-- 같은 aggregate에서 이미 처리한 revision 이하는 무시(이벤트 공통 규칙)
CREATE INDEX ix_inbox_event__aggregate
    ON inbox_event (consumer_name, aggregate_id, aggregate_revision DESC);

-- 발행 이벤트: 업무 데이터와 같은 트랜잭션으로 저장한 뒤 발행(EVT-007), 내부 API 재시도(API-ORD-I04)
CREATE TABLE outbox_event (
    event_id           VARCHAR(64)  NOT NULL,
    event_type         VARCHAR(100) NOT NULL,
    aggregate_type     VARCHAR(60)  NOT NULL,
    aggregate_id       VARCHAR(64)  NOT NULL,
    aggregate_revision BIGINT       NOT NULL,
    schema_version     VARCHAR(30)  NOT NULL,
    payload            JSONB        NOT NULL,
    occurred_at        TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    published_at       TIMESTAMPTZ  NULL,
    attempt_count      INT          NOT NULL DEFAULT 0,
    CONSTRAINT pk_outbox_event PRIMARY KEY (event_id)
);

-- 아직 발행하지 않은 이벤트를 오래된 순으로 꺼낸다
CREATE INDEX ix_outbox_event__unpublished
    ON outbox_event (occurred_at)
    WHERE published_at IS NULL;
