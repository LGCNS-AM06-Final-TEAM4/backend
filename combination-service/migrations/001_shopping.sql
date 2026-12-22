-- Run as the combination schema owner before enabling shopping routes.
BEGIN;
CREATE TABLE combination.ai_shopping_request (
 id varchar(36) PRIMARY KEY, owner varchar(128) NOT NULL, payload json NOT NULL,
 revision integer NOT NULL, dirty_count boolean NOT NULL, expires double precision NOT NULL
);
CREATE INDEX ix_ai_shopping_request_expires ON combination.ai_shopping_request(expires);
COMMIT;
