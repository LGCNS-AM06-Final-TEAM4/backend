-- 상품 변경 이벤트(EVT-006)로 마지막에 알린 상품 내용. 지금 상품과 비교해 바뀐 상품만 다시 알린다.
-- 적재를 되돌려 상품 행이 사라져도 삭제를 알려야 하므로 product를 외래 키로 참조하지 않는다.
CREATE TABLE catalog.product_change_state (
    product_id VARCHAR(64) PRIMARY KEY,
    source_revision BIGINT NOT NULL,
    content_sha256 CHAR(64), -- NULL이면 삭제를 알린 상품
    catalog_version VARCHAR(100) NOT NULL
);

-- 이벤트 봉투의 aggregateRevision
CREATE SEQUENCE catalog.product_change_revision;

CREATE INDEX ix_outbox_pending ON catalog.outbox_event (occurred_at) WHERE published_at IS NULL;
