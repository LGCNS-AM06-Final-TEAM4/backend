-- NULL은 활성 상태다. 삭제 후 재검색해도 기존 (user_id, normalized_query) 키를 사용한다.
ALTER TABLE catalog.recent_search ADD COLUMN deleted_at TIMESTAMPTZ;

DROP INDEX catalog.ix_recent_search_order;
CREATE INDEX ix_recent_search_order
    ON catalog.recent_search (user_id, searched_at DESC, normalized_query)
    WHERE deleted_at IS NULL;

CREATE INDEX ix_product_option_product_id ON catalog.product_option (product_id);
