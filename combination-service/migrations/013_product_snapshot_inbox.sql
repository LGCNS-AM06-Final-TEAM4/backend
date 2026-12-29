CREATE TABLE IF NOT EXISTS combination.inbox_event (
    consumer_name VARCHAR(100) NOT NULL,
    event_id VARCHAR(64) NOT NULL,
    source_service VARCHAR(30) NOT NULL,
    aggregate_id VARCHAR(64) NOT NULL,
    aggregate_revision BIGINT NOT NULL,
    processed_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT pk_combination_inbox_event PRIMARY KEY (consumer_name, event_id)
);

CREATE INDEX IF NOT EXISTS ix_combination_inbox_event_aggregate
    ON combination.inbox_event (consumer_name, aggregate_id, aggregate_revision DESC);

CREATE TABLE IF NOT EXISTS combination.product_snapshot (
    product_id VARCHAR(64) NOT NULL,
    name TEXT NOT NULL,
    brand VARCHAR(255) NULL,
    department VARCHAR(100) NULL,
    category_id VARCHAR(64) NULL,
    category_leaf VARCHAR(100) NULL,
    image_url TEXT NULL,
    product_url TEXT NULL,
    unit TEXT NULL,
    price_krw NUMERIC(14,2) NULL,
    list_price_krw NUMERIC(14,2) NULL,
    is_sold_out BOOLEAN NULL,
    recommendable BOOLEAN NULL,
    mode_scope VARCHAR(20) NULL,
    semantic_id VARCHAR(30) NULL,
    allergen_labels JSONB NULL,
    attribute_ids JSONB NULL,
    source_review_count BIGINT NULL,
    source_average_rating NUMERIC(4,2) NULL,
    load_batch_id VARCHAR(64) NULL,
    catalog_version VARCHAR(100) NOT NULL,
    source_revision BIGINT NOT NULL,
    source_payload JSONB NULL,
    changed_at TIMESTAMPTZ NOT NULL,
    deleted_at TIMESTAMPTZ NULL,
    received_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT pk_combination_product_snapshot PRIMARY KEY (product_id),
    CONSTRAINT ck_combination_product_snapshot_source_revision CHECK (source_revision >= 0)
);

CREATE INDEX IF NOT EXISTS ix_combination_product_snapshot_active
    ON combination.product_snapshot (semantic_id, is_sold_out)
    WHERE deleted_at IS NULL;

CREATE INDEX IF NOT EXISTS ix_combination_product_snapshot_category
    ON combination.product_snapshot (category_id)
    WHERE deleted_at IS NULL;
