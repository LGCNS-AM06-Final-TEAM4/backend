BEGIN;
CREATE TABLE combination.ai_card_image (
 id varchar(36) PRIMARY KEY,
 recipe_id varchar(255) NOT NULL, scene varchar(80) NOT NULL, theme varchar(80) NOT NULL,
 s3_key varchar(255) NOT NULL UNIQUE,
 status varchar(16) NOT NULL CHECK (status IN ('APPROVED', 'UNREVIEWED', 'REJECTED')),
 provider varchar(40) NOT NULL, prompt text NOT NULL, created_at double precision NOT NULL
);
CREATE INDEX ix_ai_card_image_subject ON combination.ai_card_image(recipe_id, scene, theme);
COMMIT;
