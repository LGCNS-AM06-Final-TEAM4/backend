-- The service role and catalog schema are provisioned before Flyway runs.

CREATE TABLE catalog.inventory_operation (
    operation_id VARCHAR(64) NOT NULL,
    command_id VARCHAR(64) NOT NULL UNIQUE,
    sku_id VARCHAR(64) NOT NULL,
    order_id VARCHAR(64) NOT NULL,
    operation_type VARCHAR(20) NOT NULL,
    quantity INT NOT NULL CHECK (quantity > 0),
    status VARCHAR(20) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    -- 최초 응답을 재사용한다. 결과가 없는 경우 두 값은 함께 비어 있어야 한다.
    result_available_quantity INT,
    result_inventory_version BIGINT,
    CONSTRAINT ck_inventory_operation_result CHECK (
        (result_available_quantity IS NULL AND result_inventory_version IS NULL)
        OR (result_available_quantity IS NOT NULL AND result_available_quantity >= 0
            AND result_inventory_version IS NOT NULL AND result_inventory_version >= 0)
    )
);

CREATE TABLE catalog.product_image (
    image_id VARCHAR(64) NOT NULL,
    product_id VARCHAR(64) NOT NULL,
    image_url TEXT NOT NULL,
    image_kind VARCHAR(20) NOT NULL,
    sort_order INT NOT NULL
);

CREATE TABLE catalog.product_option (
    sku_id VARCHAR(64) NOT NULL,
    product_id VARCHAR(64) NOT NULL,
    option_name VARCHAR(255) NOT NULL,
    price_krw NUMERIC(14,2),
    sale_status VARCHAR(30) NOT NULL
);

CREATE TABLE catalog.product_allergen (
    allergen_code VARCHAR(64) NOT NULL,
    relation_type VARCHAR(20) NOT NULL,
    product_id VARCHAR(64) NOT NULL,
    verification_status VARCHAR(30) NOT NULL DEFAULT 'UNVERIFIED',
    evidence TEXT
);

CREATE TABLE catalog.dictionary_release (
    dictionary_version VARCHAR(100) NOT NULL,
    content_sha256 CHAR(64) NOT NULL,
    status VARCHAR(20) NOT NULL DEFAULT 'DRAFT',
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE catalog.product (
    product_id VARCHAR(64) NOT NULL,
    name TEXT NOT NULL,
    brand VARCHAR(255),
    department VARCHAR(100),
    category_id VARCHAR(64),
    category_path JSONB,
    description_text TEXT,
    image_url TEXT,
    product_url TEXT,
    unit TEXT,
    ingredients_text TEXT,
    allergens_text TEXT,
    storage_text TEXT,
    price_krw NUMERIC(14,2),
    list_price_krw NUMERIC(14,2),
    discount_rate NUMERIC(6,2),
    is_sold_out BOOLEAN,
    recommendable BOOLEAN,
    mode_scope VARCHAR(20) NOT NULL DEFAULT 'UNMAPPED',
    semantic_id VARCHAR(30),
    source_review_count BIGINT,
    source_average_rating NUMERIC(4,2),
    popularity_score DOUBLE PRECISION,
    home_chip VARCHAR(100),
    home_chip_note TEXT,
    catalog_version VARCHAR(100) NOT NULL,
    source_revision BIGINT NOT NULL DEFAULT 0,
    source_crawled_at TIMESTAMPTZ,
    deleted_at TIMESTAMPTZ,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE catalog.ingredient (
    semantic_id VARCHAR(30) NOT NULL,
    canonical_name VARCHAR(255) NOT NULL,
    normalized_name VARCHAR(255) NOT NULL,
    dictionary_version VARCHAR(100) NOT NULL,
    active BOOLEAN NOT NULL DEFAULT TRUE
);

CREATE TABLE catalog.inventory (
    sku_id VARCHAR(64) NOT NULL,
    available_quantity INT CHECK (available_quantity >= 0),
    reserved_quantity INT NOT NULL DEFAULT 0 CHECK (reserved_quantity >= 0),
    inventory_version BIGINT NOT NULL DEFAULT 0 CHECK (inventory_version >= 0),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE catalog.outbox_event (
    event_id VARCHAR(64) NOT NULL,
    event_type VARCHAR(100) NOT NULL,
    aggregate_type VARCHAR(60) NOT NULL,
    aggregate_id VARCHAR(64) NOT NULL,
    aggregate_revision BIGINT NOT NULL,
    schema_version VARCHAR(30) NOT NULL,
    payload JSONB NOT NULL,
    occurred_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    published_at TIMESTAMPTZ,
    attempt_count INT NOT NULL DEFAULT 0
);

CREATE TABLE catalog.inbox_event (
    consumer_name VARCHAR(100) NOT NULL,
    event_id VARCHAR(64) NOT NULL,
    source_service VARCHAR(30) NOT NULL,
    aggregate_id VARCHAR(64) NOT NULL,
    aggregate_revision BIGINT NOT NULL,
    processed_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE catalog.ingredient_alias (
    alias_id VARCHAR(64) NOT NULL,
    semantic_id VARCHAR(30) NOT NULL,
    alias_name VARCHAR(255) NOT NULL,
    normalized_alias VARCHAR(255) NOT NULL
);

CREATE TABLE catalog.product_attribute (
    product_id VARCHAR(64) NOT NULL,
    dictionary_version VARCHAR(100) NOT NULL,
    attribute_id VARCHAR(64) NOT NULL,
    evidence JSONB
);

CREATE TABLE catalog.recent_search (
    user_id VARCHAR(64) NOT NULL,
    normalized_query VARCHAR(255) NOT NULL,
    query_text VARCHAR(255) NOT NULL,
    searched_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE catalog.attribute_definition (
    attribute_id VARCHAR(64) NOT NULL,
    dictionary_version VARCHAR(100) NOT NULL,
    scope VARCHAR(100) NOT NULL,
    kind VARCHAR(50) NOT NULL,
    value TEXT NOT NULL,
    normalized_value VARCHAR(500) NOT NULL,
    match_eligible BOOLEAN NOT NULL DEFAULT FALSE,
    role VARCHAR(40) NOT NULL
);

CREATE TABLE catalog.search_product_metric (
    bucket_start TIMESTAMPTZ NOT NULL,
    product_id VARCHAR(64) NOT NULL,
    search_count BIGINT NOT NULL DEFAULT 0
);

CREATE TABLE catalog.product_review (
    review_id VARCHAR(64) NOT NULL,
    product_id VARCHAR(64) NOT NULL,
    body TEXT,
    rating NUMERIC(4,2),
    author_display VARCHAR(255),
    source_review_date VARCHAR(64),
    source_name VARCHAR(100) NOT NULL,
    source_payload JSONB
);

CREATE TABLE catalog.category (
    category_id VARCHAR(64) NOT NULL,
    parent_category_id VARCHAR(64),
    name VARCHAR(100) NOT NULL,
    department_code VARCHAR(10),
    sort_order INT NOT NULL DEFAULT 0,
    active BOOLEAN NOT NULL DEFAULT TRUE
);

ALTER TABLE catalog.inventory_operation ADD PRIMARY KEY (operation_id);
ALTER TABLE catalog.product_image ADD PRIMARY KEY (image_id);
ALTER TABLE catalog.product_option ADD PRIMARY KEY (sku_id);
ALTER TABLE catalog.product_allergen ADD PRIMARY KEY (allergen_code, relation_type, product_id);
ALTER TABLE catalog.dictionary_release ADD PRIMARY KEY (dictionary_version);
ALTER TABLE catalog.product ADD PRIMARY KEY (product_id);
ALTER TABLE catalog.ingredient ADD PRIMARY KEY (semantic_id);
ALTER TABLE catalog.inventory ADD PRIMARY KEY (sku_id);
ALTER TABLE catalog.outbox_event ADD PRIMARY KEY (event_id);
ALTER TABLE catalog.inbox_event ADD PRIMARY KEY (consumer_name, event_id);
ALTER TABLE catalog.ingredient_alias ADD PRIMARY KEY (alias_id);
ALTER TABLE catalog.product_attribute ADD PRIMARY KEY (product_id, dictionary_version, attribute_id);
ALTER TABLE catalog.recent_search ADD PRIMARY KEY (user_id, normalized_query);
ALTER TABLE catalog.attribute_definition ADD PRIMARY KEY (attribute_id, dictionary_version);
ALTER TABLE catalog.search_product_metric ADD PRIMARY KEY (bucket_start, product_id);
ALTER TABLE catalog.product_review ADD PRIMARY KEY (review_id);
ALTER TABLE catalog.category ADD PRIMARY KEY (category_id);
ALTER TABLE catalog.inventory_operation ADD FOREIGN KEY (sku_id) REFERENCES catalog.inventory (sku_id);
ALTER TABLE catalog.product_image ADD FOREIGN KEY (product_id) REFERENCES catalog.product (product_id);
ALTER TABLE catalog.product_option ADD FOREIGN KEY (product_id) REFERENCES catalog.product (product_id);
ALTER TABLE catalog.product_allergen ADD FOREIGN KEY (product_id) REFERENCES catalog.product (product_id);
ALTER TABLE catalog.product ADD FOREIGN KEY (category_id) REFERENCES catalog.category (category_id);
ALTER TABLE catalog.product ADD FOREIGN KEY (semantic_id) REFERENCES catalog.ingredient (semantic_id);
ALTER TABLE catalog.inventory ADD FOREIGN KEY (sku_id) REFERENCES catalog.product_option (sku_id);
ALTER TABLE catalog.ingredient_alias ADD FOREIGN KEY (semantic_id) REFERENCES catalog.ingredient (semantic_id);
ALTER TABLE catalog.product_attribute ADD FOREIGN KEY (product_id) REFERENCES catalog.product (product_id);
ALTER TABLE catalog.attribute_definition ADD FOREIGN KEY (dictionary_version) REFERENCES catalog.dictionary_release (dictionary_version);
ALTER TABLE catalog.search_product_metric ADD FOREIGN KEY (product_id) REFERENCES catalog.product (product_id);
ALTER TABLE catalog.product_review ADD FOREIGN KEY (product_id) REFERENCES catalog.product (product_id);
ALTER TABLE catalog.category ADD FOREIGN KEY (parent_category_id) REFERENCES catalog.category (category_id);
ALTER TABLE catalog.product_attribute ADD FOREIGN KEY (dictionary_version, attribute_id) REFERENCES catalog.attribute_definition (dictionary_version, attribute_id);

CREATE TABLE catalog.product_ingredient (
    product_id varchar(64) NOT NULL REFERENCES catalog.product(product_id),
    semantic_id varchar(30) NOT NULL REFERENCES catalog.ingredient(semantic_id),
    evidence jsonb NOT NULL CHECK (jsonb_typeof(evidence) = 'object'),
    PRIMARY KEY (product_id, semantic_id)
);
CREATE INDEX ix_ingredient_products ON catalog.product_ingredient (semantic_id, product_id);
CREATE INDEX ix_product_images ON catalog.product_image (product_id, image_kind, sort_order, image_id);
CREATE INDEX ix_recent_search_order ON catalog.recent_search (user_id, searched_at DESC, normalized_query);
CREATE INDEX ix_review_product ON catalog.product_review (product_id, review_id);

CREATE TABLE catalog.catalog_release (
    catalog_version varchar(100) PRIMARY KEY,
    manifest jsonb NOT NULL CHECK (jsonb_typeof(manifest) = 'object'),
    status varchar(20) NOT NULL CHECK (status IN ('STAGING','VALIDATED','PUBLISHED','FAILED','REVOKED')),
    published_at timestamptz,
    CHECK (status <> 'PUBLISHED' OR published_at IS NOT NULL)
);
CREATE TABLE catalog.catalog_release_item (
    catalog_version varchar(100) NOT NULL REFERENCES catalog.catalog_release(catalog_version),
    product_id varchar(64) NOT NULL,
    payload jsonb NOT NULL CHECK (jsonb_typeof(payload) = 'object'),
    PRIMARY KEY (catalog_version, product_id)
);
CREATE TABLE catalog.recommendation_publication (
    singleton boolean PRIMARY KEY DEFAULT true CHECK (singleton),
    catalog_version varchar(100) NOT NULL REFERENCES catalog.catalog_release(catalog_version)
);
CREATE TABLE catalog.recent_search_state (
    user_id varchar(64) PRIMARY KEY,
    lifecycle_key varchar(255) NOT NULL,
    revision bigint NOT NULL DEFAULT 0 CHECK (revision >= 0),
    withdrawn_at timestamptz
);
CREATE TABLE catalog.popular_search_publication (
    window_end timestamptz PRIMARY KEY,
    items jsonb NOT NULL CHECK (jsonb_typeof(items) = 'array' AND jsonb_array_length(items) <= 5)
);

-- C01 · 최초 검색 실행과 재시도 식별
CREATE TABLE catalog.search_query_execution (
    query_id uuid PRIMARY KEY,
    user_id varchar(64) NOT NULL,
    lifecycle_key varchar(255) NOT NULL,
    source varchar(20) NOT NULL,
    client_request_id uuid NOT NULL,
    request_fingerprint char(64) NOT NULL,
    issued_at timestamptz NOT NULL,
    expires_at timestamptz NOT NULL,
    CONSTRAINT uq_search_execution_request UNIQUE (user_id, lifecycle_key, source, client_request_id),
    CONSTRAINT ck_search_execution_source CHECK (source IN ('RESULTS', 'AUTOCOMPLETE')),
    CONSTRAINT ck_search_execution_expiry CHECK (expires_at > issued_at)
);
CREATE INDEX ix_search_execution_expiry ON catalog.search_query_execution (expires_at, query_id);

-- C02 · 한 실행에서 같은 상품은 한 번만 집계
CREATE TABLE catalog.search_product_selection (
    query_id uuid NOT NULL REFERENCES catalog.search_query_execution(query_id) ON DELETE CASCADE,
    product_id varchar(64) NOT NULL REFERENCES catalog.product(product_id),
    selected_at timestamptz NOT NULL,
    PRIMARY KEY (query_id, product_id)
);

-- C03 · 계정 수명별 검색 이력 삭제 및 기록 수락 결과
CREATE TABLE catalog.command_receipt (
    user_id varchar(64) NOT NULL,
    lifecycle_key varchar(255) NOT NULL,
    command_id uuid NOT NULL,
    command_type varchar(32) NOT NULL,
    request_hash char(64) NOT NULL,
    result_code varchar(40) NOT NULL,
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (user_id, lifecycle_key, command_id),
    CONSTRAINT ck_catalog_receipt_type CHECK (command_type IN ('RECENT_DELETE', 'RECENT_RECORD'))
);

-- 원본에서 다시 만들 수 있는 카드 표시값만 보관한다.
CREATE TABLE catalog.product_read_model (
    product_id VARCHAR(64) PRIMARY KEY REFERENCES catalog.product(product_id) ON DELETE CASCADE,
    name TEXT NOT NULL CHECK (name ~ '[^[:space:]]'),
    brand VARCHAR(255),
    unit TEXT,
    image_url TEXT,
    source_revision BIGINT NOT NULL CHECK (source_revision >= 0),
    image_version VARCHAR(100) NOT NULL CHECK (image_version ~ '[^[:space:]]')
);
