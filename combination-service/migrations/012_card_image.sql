BEGIN;
-- An earlier version of this file made only the first table, so each is made when missing.
CREATE TABLE IF NOT EXISTS combination.ai_card_image (
 id varchar(36) PRIMARY KEY,
 recipe_id varchar(255) NOT NULL, scene varchar(80) NOT NULL, theme varchar(80) NOT NULL,
 s3_key varchar(255) NOT NULL UNIQUE,
 status varchar(16) NOT NULL CHECK (status IN ('APPROVED', 'UNREVIEWED', 'REJECTED')),
 provider varchar(40) NOT NULL, prompt text NOT NULL, created_at double precision NOT NULL
);
CREATE INDEX IF NOT EXISTS ix_ai_card_image_subject ON combination.ai_card_image(recipe_id, scene, theme);
-- The image somebody is making now. Two requests never make the same one.
CREATE TABLE IF NOT EXISTS combination.ai_card_image_claim (
 recipe_id varchar(255) NOT NULL, scene varchar(80) NOT NULL, theme varchar(80) NOT NULL,
 owner varchar(36) NOT NULL, expires_at double precision NOT NULL,
 PRIMARY KEY (recipe_id, scene, theme)
);
-- Images asked of each server on one of its days, for the daily limits.
CREATE TABLE IF NOT EXISTS combination.ai_image_usage (
 server varchar(40) NOT NULL, day varchar(10) NOT NULL,
 used integer NOT NULL CHECK (used >= 0),
 PRIMARY KEY (server, day)
);
COMMIT;
