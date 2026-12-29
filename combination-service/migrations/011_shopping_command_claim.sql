CREATE TABLE IF NOT EXISTS combination.ai_shopping_command_claim (
    owner VARCHAR(128) NOT NULL,
    key VARCHAR(36) NOT NULL,
    request_id VARCHAR(36) NOT NULL REFERENCES combination.ai_shopping_request(id) ON DELETE CASCADE,
    body JSON NOT NULL,
    fingerprint JSON NOT NULL,
    PRIMARY KEY (owner, key)
);
CREATE INDEX IF NOT EXISTS ix_ai_shopping_command_claim_request_id
    ON combination.ai_shopping_command_claim (request_id);
