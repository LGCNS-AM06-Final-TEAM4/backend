CREATE TABLE IF NOT EXISTS combination.combination_save_command (
    owner VARCHAR(128) NOT NULL,
    key VARCHAR(36) NOT NULL,
    request_hash CHAR(64) NOT NULL,
    combination_id VARCHAR(64) NOT NULL,
    event_id VARCHAR(64) NOT NULL,
    response JSON NOT NULL,
    PRIMARY KEY (owner, key)
);
CREATE INDEX IF NOT EXISTS ix_combination_save_command_combination_id
    ON combination.combination_save_command (combination_id);
