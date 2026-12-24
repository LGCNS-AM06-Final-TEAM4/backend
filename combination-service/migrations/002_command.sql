BEGIN;
CREATE TABLE combination.ai_shopping_command (
 owner varchar(128) NOT NULL, key varchar(36) NOT NULL,
 request_id varchar(36) NOT NULL REFERENCES combination.ai_shopping_request(id) ON DELETE CASCADE,
 body json NOT NULL, response json NOT NULL, PRIMARY KEY(owner,key)
);
CREATE INDEX ix_ai_shopping_command_request_id ON combination.ai_shopping_command(request_id);
COMMIT;
