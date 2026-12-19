-- order-service 테이블 (스키마: orders). 팀 ERD DDL 그대로이며 PostgreSQL 실행을 위해 백틱만 지웠다.

CREATE TABLE orders__order_group (
    order_group_id    VARCHAR(64)    NOT NULL,
    order_id    VARCHAR(64)    NOT NULL,
    group_kind    VARCHAR(30)    NOT NULL,
    source_combination_id    VARCHAR(64)    NULL,
    source_post_id    VARCHAR(64)    NULL,
    title_snapshot    VARCHAR(255)    NULL,
    servings_snapshot    INT    NULL,
    situation_key_snapshot    VARCHAR(100)    NULL
);

CREATE TABLE orders__outbox_event (
    event_id    VARCHAR(64)    NOT NULL,
    event_type    VARCHAR(100)    NOT NULL,
    aggregate_type    VARCHAR(60)    NOT NULL,
    aggregate_id    VARCHAR(64)    NOT NULL,
    aggregate_revision    BIGINT    NOT NULL,
    schema_version    VARCHAR(30)    NOT NULL,
    payload    JSONB    NOT NULL,
    occurred_at    TIMESTAMPTZ    NOT NULL    DEFAULT CURRENT_TIMESTAMP,
    published_at    TIMESTAMPTZ    NULL,
    attempt_count    INT    NOT NULL    DEFAULT 0
);

CREATE TABLE orders__saved_combination (
    saved_combination_id    VARCHAR(64)    NOT NULL,
    user_id    VARCHAR(64)    NOT NULL,
    source_combination_id    VARCHAR(64)    NOT NULL,
    situation_key    VARCHAR(100)    NOT NULL,
    title    VARCHAR(255)    NOT NULL,
    mode    VARCHAR(20)    NOT NULL,
    servings    INT    NOT NULL,
    image_url    TEXT    NULL,
    source_version    BIGINT    NOT NULL,
    is_saved    BOOLEAN    NOT NULL    DEFAULT TRUE,
    saved_at    TIMESTAMPTZ    NOT NULL    DEFAULT CURRENT_TIMESTAMP,
    updated_at    TIMESTAMPTZ    NOT NULL    DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE orders__command_receipt (
    user_id    VARCHAR(64)    NOT NULL,
    command_id    VARCHAR(64)    NOT NULL,
    command_type    VARCHAR(60)    NOT NULL,
    request_hash    CHAR(64)    NOT NULL,
    response_payload    JSONB    NOT NULL,
    created_at    TIMESTAMPTZ    NOT NULL    DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE orders__checkout_exclusion (
    exclusion_id    VARCHAR(64)    NOT NULL,
    order_id    VARCHAR(64)    NOT NULL,
    product_id    VARCHAR(64)    NOT NULL,
    quantity    INT    NOT NULL,
    reason_code    VARCHAR(40)    NOT NULL
);

CREATE TABLE orders__order_line (
    order_line_id    VARCHAR(64)    NOT NULL,
    order_group_id    VARCHAR(64)    NOT NULL,
    product_id    VARCHAR(64)    NOT NULL,
    sku_id    VARCHAR(64)    NOT NULL,
    product_name_snapshot    TEXT    NOT NULL,
    option_name_snapshot    VARCHAR(255)    NULL,
    image_url_snapshot    TEXT    NULL,
    role    VARCHAR(20)    NULL,
    quantity    INT    NOT NULL,
    unit_price_krw    NUMERIC(14,2)    NOT NULL,
    paid_line_total_krw    NUMERIC(14,2)    NOT NULL,
    catalog_version    VARCHAR(100)    NOT NULL
);

CREATE TABLE orders__cart (
    cart_id    VARCHAR(64)    NOT NULL,
    user_id    VARCHAR(64)    NOT NULL,
    version    BIGINT    NOT NULL    DEFAULT 0,
    updated_at    TIMESTAMPTZ    NOT NULL    DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE orders__checkout_stock_result (
    sku_id    VARCHAR(64)    NOT NULL,
    order_id    VARCHAR(64)    NOT NULL,
    command_id    VARCHAR(64)    NOT NULL,
    quantity    INT    NOT NULL,
    status    VARCHAR(30)    NOT NULL,
    source_inventory_version    BIGINT    NULL,
    updated_at    TIMESTAMPTZ    NOT NULL    DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE orders__cart_entry (
    entry_id    VARCHAR(64)    NOT NULL,
    cart_id    VARCHAR(64)    NOT NULL,
    entry_kind    VARCHAR(30)    NOT NULL,
    source_combination_id    VARCHAR(64)    NULL,
    source_post_id    VARCHAR(64)    NULL,
    title    VARCHAR(255)    NULL,
    selected    BOOLEAN    NOT NULL    DEFAULT TRUE,
    created_at    TIMESTAMPTZ    NOT NULL    DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE orders__cart_item (
    cart_item_id    VARCHAR(64)    NOT NULL,
    entry_id    VARCHAR(64)    NOT NULL,
    product_id    VARCHAR(64)    NOT NULL,
    sku_id    VARCHAR(64)    NULL,
    quantity    INT    NOT NULL,
    role    VARCHAR(20)    NULL,
    product_payload    JSONB    NULL
);

CREATE TABLE orders__purchase_order (
    order_id    VARCHAR(64)    NOT NULL,
    user_id    VARCHAR(64)    NOT NULL,
    command_id    VARCHAR(64)    NOT NULL,
    request_hash    CHAR(64)    NOT NULL,
    checkout_source    VARCHAR(30)    NOT NULL,
    status    VARCHAR(30)    NOT NULL,
    paid_total_krw    NUMERIC(14,2)    NULL,
    created_at    TIMESTAMPTZ    NOT NULL    DEFAULT CURRENT_TIMESTAMP,
    paid_at    TIMESTAMPTZ    NULL
);

CREATE TABLE orders__product_snapshot (
    product_id    VARCHAR(64)    NOT NULL,
    name    TEXT    NOT NULL,
    brand    VARCHAR(255)    NULL,
    department    VARCHAR(100)    NULL,
    category_leaf    VARCHAR(100)    NULL,
    image_url    TEXT    NULL,
    product_url    TEXT    NULL,
    unit    TEXT    NULL,
    price_krw    NUMERIC(14,2)    NULL,
    list_price_krw    NUMERIC(14,2)    NULL,
    is_sold_out    BOOLEAN    NULL,
    recommendable    BOOLEAN    NULL,
    mode_scope    VARCHAR(20)    NULL,
    semantic_id    VARCHAR(30)    NULL,
    allergen_labels    JSONB    NULL,
    source_review_count    BIGINT    NULL,
    source_average_rating    NUMERIC(4,2)    NULL,
    catalog_version    VARCHAR(100)    NOT NULL,
    source_revision    BIGINT    NOT NULL,
    source_payload    JSONB    NULL,
    deleted_at    TIMESTAMPTZ    NULL,
    received_at    TIMESTAMPTZ    NOT NULL    DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE orders__saved_combination_item (
    item_id    VARCHAR(64)    NOT NULL,
    saved_combination_id    VARCHAR(64)    NOT NULL,
    product_id    VARCHAR(64)    NOT NULL,
    sku_id    VARCHAR(64)    NULL,
    role    VARCHAR(20)    NOT NULL,
    quantity    INT    NOT NULL,
    saved_product_payload    JSONB    NULL
);

CREATE TABLE orders__purchased_combination (
    purchase_combination_id    VARCHAR(64)    NOT NULL,
    order_group_id    VARCHAR(64)    NOT NULL,
    user_id    VARCHAR(64)    NOT NULL,
    title    VARCHAR(255)    NOT NULL,
    servings    INT    NULL,
    image_url    TEXT    NULL,
    situation_code    VARCHAR(100)    NULL,
    purchased_at    TIMESTAMPTZ    NOT NULL,
    shared_post_id    VARCHAR(64)    NULL,
    shared_at    TIMESTAMPTZ    NULL
);

CREATE TABLE orders__inbox_event (
    consumer_name    VARCHAR(100)    NOT NULL,
    event_id    VARCHAR(64)    NOT NULL,
    source_service    VARCHAR(30)    NOT NULL,
    aggregate_id    VARCHAR(64)    NOT NULL,
    aggregate_revision    BIGINT    NOT NULL,
    processed_at    TIMESTAMPTZ    NOT NULL    DEFAULT CURRENT_TIMESTAMP
);

ALTER TABLE orders__order_group ADD CONSTRAINT PK_ORDERS__ORDER_GROUP PRIMARY KEY (
    order_group_id
);

ALTER TABLE orders__outbox_event ADD CONSTRAINT PK_ORDERS__OUTBOX_EVENT PRIMARY KEY (
    event_id
);

ALTER TABLE orders__saved_combination ADD CONSTRAINT PK_ORDERS__SAVED_COMBINATION PRIMARY KEY (
    saved_combination_id
);

ALTER TABLE orders__command_receipt ADD CONSTRAINT PK_ORDERS__COMMAND_RECEIPT PRIMARY KEY (
    user_id,
    command_id
);

ALTER TABLE orders__checkout_exclusion ADD CONSTRAINT PK_ORDERS__CHECKOUT_EXCLUSION PRIMARY KEY (
    exclusion_id
);

ALTER TABLE orders__order_line ADD CONSTRAINT PK_ORDERS__ORDER_LINE PRIMARY KEY (
    order_line_id
);

ALTER TABLE orders__cart ADD CONSTRAINT PK_ORDERS__CART PRIMARY KEY (
    cart_id
);

ALTER TABLE orders__checkout_stock_result ADD CONSTRAINT PK_ORDERS__CHECKOUT_STOCK_RESULT PRIMARY KEY (
    sku_id,
    order_id
);

ALTER TABLE orders__cart_entry ADD CONSTRAINT PK_ORDERS__CART_ENTRY PRIMARY KEY (
    entry_id
);

ALTER TABLE orders__cart_item ADD CONSTRAINT PK_ORDERS__CART_ITEM PRIMARY KEY (
    cart_item_id
);

ALTER TABLE orders__purchase_order ADD CONSTRAINT PK_ORDERS__PURCHASE_ORDER PRIMARY KEY (
    order_id
);

ALTER TABLE orders__product_snapshot ADD CONSTRAINT PK_ORDERS__PRODUCT_SNAPSHOT PRIMARY KEY (
    product_id
);

ALTER TABLE orders__saved_combination_item ADD CONSTRAINT PK_ORDERS__SAVED_COMBINATION_ITEM PRIMARY KEY (
    item_id,
    saved_combination_id
);

ALTER TABLE orders__purchased_combination ADD CONSTRAINT PK_ORDERS__PURCHASED_COMBINATION PRIMARY KEY (
    purchase_combination_id
);

ALTER TABLE orders__inbox_event ADD CONSTRAINT PK_ORDERS__INBOX_EVENT PRIMARY KEY (
    consumer_name,
    event_id
);

ALTER TABLE orders__checkout_stock_result ADD CONSTRAINT FK_orders__purchase_order_TO_orders__checkout_stock_result_1 FOREIGN KEY (
    order_id
)
REFERENCES orders__purchase_order (
    order_id
);

ALTER TABLE orders__saved_combination_item ADD CONSTRAINT FK_orders__saved_combination_TO_orders__saved_combination_item_1 FOREIGN KEY (
    saved_combination_id
)
REFERENCES orders__saved_combination (
    saved_combination_id
);


-- 주요 조회·아웃박스 폴링 성능용 보조 인덱스 (팀 ERD 테이블·컬럼·FK 제약은 원본 유지)
CREATE INDEX IF NOT EXISTS IDX_ORDERS__OUTBOX_UNPUBLISHED
    ON orders__outbox_event (occurred_at, event_id)
    WHERE published_at IS NULL;

CREATE INDEX IF NOT EXISTS IDX_ORDERS__CART_USER
    ON orders__cart (user_id);

CREATE INDEX IF NOT EXISTS IDX_ORDERS__CART_ENTRY_CART
    ON orders__cart_entry (cart_id, created_at DESC, entry_id DESC);

CREATE INDEX IF NOT EXISTS IDX_ORDERS__CART_ITEM_ENTRY
    ON orders__cart_item (entry_id);

CREATE INDEX IF NOT EXISTS IDX_ORDERS__PURCHASE_ORDER_USER
    ON orders__purchase_order (user_id, status, paid_at DESC);

CREATE INDEX IF NOT EXISTS IDX_ORDERS__ORDER_GROUP_ORDER
    ON orders__order_group (order_id);

CREATE INDEX IF NOT EXISTS IDX_ORDERS__ORDER_LINE_GROUP
    ON orders__order_line (order_group_id);

CREATE INDEX IF NOT EXISTS IDX_ORDERS__CHECKOUT_EXCLUSION_ORDER
    ON orders__checkout_exclusion (order_id);

CREATE INDEX IF NOT EXISTS IDX_ORDERS__SAVED_COMBINATION_USER
    ON orders__saved_combination (user_id, is_saved, saved_at DESC);

CREATE INDEX IF NOT EXISTS IDX_ORDERS__SAVED_COMBINATION_SOURCE
    ON orders__saved_combination (user_id, source_combination_id);

CREATE INDEX IF NOT EXISTS IDX_ORDERS__PURCHASED_COMBINATION_USER
    ON orders__purchased_combination (user_id, purchased_at DESC);

CREATE INDEX IF NOT EXISTS IDX_ORDERS__PURCHASED_COMBINATION_GROUP
    ON orders__purchased_combination (order_group_id);

CREATE INDEX IF NOT EXISTS IDX_ORDERS__INBOX_CONSUMER_AGG
    ON orders__inbox_event (consumer_name, aggregate_id, aggregate_revision DESC);
