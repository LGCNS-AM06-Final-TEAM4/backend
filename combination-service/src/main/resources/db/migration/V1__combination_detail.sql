-- Run against the combination schema as combination_svc before deploying this API.
-- Generation #129 stores resultId as id in the same transaction as its result/outbox.
CREATE TABLE combination_detail (
    id VARCHAR(128) PRIMARY KEY,
    owner VARCHAR(128) NOT NULL,
    version INTEGER NOT NULL CHECK (version > 0),
    calculation JSON NOT NULL,
    context JSON NOT NULL,
    product_reviews JSON NOT NULL
);
CREATE INDEX ix_combination_detail_owner ON combination_detail (owner);
