CREATE TABLE IF NOT EXISTS combination.combination_detail (
    id VARCHAR(64) PRIMARY KEY,
    owner VARCHAR(64) NOT NULL,
    version INTEGER NOT NULL CHECK (version > 0),
    calculation JSON NOT NULL,
    context JSON NOT NULL,
    product_reviews JSON NOT NULL
);
CREATE INDEX IF NOT EXISTS ix_combination_detail_owner ON combination.combination_detail (owner);
