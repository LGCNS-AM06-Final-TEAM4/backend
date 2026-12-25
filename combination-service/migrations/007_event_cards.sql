BEGIN;
CREATE TABLE combination.ai_event_card_run (
 id varchar(36) PRIMARY KEY,
 request_id varchar(36) NOT NULL REFERENCES combination.ai_shopping_request(id) ON DELETE CASCADE,
 owner varchar(128) NOT NULL, snapshot json NOT NULL, status varchar(16) NOT NULL,
 deadline double precision NOT NULL, cards json NOT NULL
);
CREATE INDEX ix_ai_event_card_run_request_id ON combination.ai_event_card_run(request_id);
COMMIT;
