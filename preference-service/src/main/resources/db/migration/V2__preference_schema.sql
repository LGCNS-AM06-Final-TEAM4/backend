-- PostgreSQL 18 · preference_svc 소유의 preference 스키마에 최초 설치한다.

CREATE TABLE preference.swipe_session (
	session_id	VARCHAR(64)	NOT NULL,
	user_id	VARCHAR(64)	NOT NULL,
	generation	BIGINT	NOT NULL,
	scope_key	VARCHAR(100)	NOT NULL,
	mode	VARCHAR(20)	NOT NULL,
	status	VARCHAR(20)	NOT NULL,
	snapshot_revision	BIGINT	NOT NULL	DEFAULT 0,
	created_at	TIMESTAMPTZ	NOT NULL	DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE preference.product_day_contribution (
	preference_epoch	BIGINT	NOT NULL,
	activity_date	DATE	NOT NULL,
	product_id	VARCHAR(64)	NOT NULL,
	user_id	VARCHAR(64)	NOT NULL,
	like_signal	NUMERIC(20,8)	NOT NULL,
	wishlist_signal	NUMERIC(20,8)	NOT NULL,
	effective_positive_signal	NUMERIC(20,8)	NOT NULL,
	allocation_evidence	JSONB	NOT NULL,
	policy_version	VARCHAR(100)	NOT NULL
);

CREATE TABLE preference.outbox_event (
	event_id	VARCHAR(64)	NOT NULL,
	event_type	VARCHAR(100)	NOT NULL,
	aggregate_type	VARCHAR(60)	NOT NULL,
	aggregate_id	VARCHAR(64)	NOT NULL,
	aggregate_revision	BIGINT	NOT NULL,
	schema_version	VARCHAR(30)	NOT NULL,
	payload	JSONB	NOT NULL,
	occurred_at	TIMESTAMPTZ	NOT NULL	DEFAULT CURRENT_TIMESTAMP,
	published_at	TIMESTAMPTZ	NULL,
	attempt_count	INT	NOT NULL	DEFAULT 0
);

CREATE TABLE preference.inbox_event (
	consumer_name	VARCHAR(100)	NOT NULL,
	event_id	VARCHAR(64)	NOT NULL,
	source_service	VARCHAR(30)	NOT NULL,
	aggregate_id	VARCHAR(64)	NOT NULL,
	aggregate_revision	BIGINT	NOT NULL,
	processed_at	TIMESTAMPTZ	NOT NULL	DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE preference.preference_change_journal (
	change_ord	BIGINT	NOT NULL,
	user_id	VARCHAR(64)	NOT NULL,
	preference_epoch	BIGINT	NOT NULL,
	authority_revision	BIGINT	NOT NULL,
	change_type	VARCHAR(40)	NOT NULL,
	reference_id	VARCHAR(64)	NULL,
	payload	JSONB	NOT NULL,
	created_at	TIMESTAMPTZ	NOT NULL	DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE preference.general_activity_day (
	preference_epoch	BIGINT	NOT NULL,
	activity_date	DATE	NOT NULL,
	user_id	VARCHAR(64)	NOT NULL,
	bucket_payload	JSONB	NOT NULL,
	last_event_ord	BIGINT	NOT NULL,
	updated_at	TIMESTAMPTZ	NOT NULL	DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE preference.modal_activity_day (
	preference_epoch	BIGINT	NOT NULL,
	activity_date	DATE	NOT NULL,
	user_id	VARCHAR(64)	NOT NULL,
	bucket_payload	JSONB	NOT NULL,
	last_event_ord	BIGINT	NOT NULL,
	updated_at	TIMESTAMPTZ	NOT NULL	DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE preference.swipe_slot (
	slot_no	INT	NOT NULL,
	session_id	VARCHAR(64)	NOT NULL,
	product_id	VARCHAR(64)	NOT NULL,
	snapshot_id	VARCHAR(64)	NOT NULL,
	slot_state	VARCHAR(20)	NOT NULL,
	reason_evidence	JSONB	NULL,
	exposed_at	TIMESTAMPTZ	NULL
);

CREATE TABLE preference.attribute_definition_snapshot (
	dictionary_version	VARCHAR(100)	NOT NULL,
	attribute_id	VARCHAR(64)	NOT NULL,
	scope	VARCHAR(100)	NOT NULL,
	kind	VARCHAR(50)	NOT NULL,
	value	TEXT	NOT NULL,
	match_eligible	BOOLEAN	NOT NULL
);

CREATE TABLE preference.wishlist (
	product_id	VARCHAR(64)	NOT NULL,
	user_id	VARCHAR(64)	NOT NULL,
	active_add_event_id	VARCHAR(64)	NOT NULL,
	added_at	TIMESTAMPTZ	NOT NULL,
	revision	BIGINT	NOT NULL
);

CREATE TABLE preference.product_snapshot (
	product_id	VARCHAR(64)	NOT NULL,
	name	TEXT	NOT NULL,
	brand	VARCHAR(255)	NULL,
	department	VARCHAR(100)	NULL,
	category_leaf	VARCHAR(100)	NULL,
	image_url	TEXT	NULL,
	product_url	TEXT	NULL,
	unit	TEXT	NULL,
	price_krw	NUMERIC(14,2)	NULL,
	list_price_krw	NUMERIC(14,2)	NULL,
	is_sold_out	BOOLEAN	NULL,
	recommendable	BOOLEAN	NULL,
	mode_scope	VARCHAR(20)	NULL,
	semantic_id	VARCHAR(30)	NULL,
	allergen_labels	JSONB	NULL,
	source_review_count	BIGINT	NULL,
	source_average_rating	NUMERIC(4,2)	NULL,
	catalog_version	VARCHAR(100)	NOT NULL,
	source_revision	BIGINT	NOT NULL,
	source_payload	JSONB	NULL,
	deleted_at	TIMESTAMPTZ	NULL,
	received_at	TIMESTAMPTZ	NOT NULL	DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE preference.pantry_item (
	pantry_item_id	VARCHAR(64)	NOT NULL,
	name	VARCHAR(255)	NOT NULL,
	category	VARCHAR(50)	NOT NULL,
	semantic_id	VARCHAR(30)	NULL,
	dictionary_version	VARCHAR(100)	NOT NULL,
	active	BOOLEAN	NOT NULL	DEFAULT TRUE
);

CREATE TABLE preference.product_attribute_snapshot (
	product_id	VARCHAR(64)	NOT NULL,
	dictionary_version	VARCHAR(100)	NOT NULL,
	attribute_id	VARCHAR(64)	NOT NULL
);

CREATE TABLE preference.price_activity_day (
	preference_epoch	BIGINT	NOT NULL,
	activity_date	DATE	NOT NULL,
	user_id	VARCHAR(64)	NOT NULL,
	bucket_payload	JSONB	NOT NULL,
	last_event_ord	BIGINT	NOT NULL,
	updated_at	TIMESTAMPTZ	NOT NULL	DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE preference.onboarding (
	user_id	VARCHAR(64)	NOT NULL,
	questionnaire_version	VARCHAR(100)	NOT NULL,
	shopping_type	VARCHAR(50)	NULL,
	usage_contexts	JSONB	NOT NULL,
	household_size_band	VARCHAR(30)	NULL,
	household_size	INT	NULL,
	cooking_frequency	VARCHAR(40)	NULL,
	favorite_food_ids	JSONB	NOT NULL,
	allergy_selection_status	VARCHAR(30)	NOT NULL	DEFAULT 'UNANSWERED',
	current_step	INT	NOT NULL	DEFAULT 1,
	completed_at	TIMESTAMPTZ	NULL,
	revision	BIGINT	NOT NULL	DEFAULT 0,
	updated_at	TIMESTAMPTZ	NOT NULL	DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE preference.wishlist_event (
	event_id	VARCHAR(64)	NOT NULL,
	user_id	VARCHAR(64)	NOT NULL,
	command_id	VARCHAR(64)	NOT NULL,
	product_id	VARCHAR(64)	NOT NULL,
	event_type	VARCHAR(10)	NOT NULL,
	related_add_event_id	VARCHAR(64)	NULL,
	preference_epoch	BIGINT	NOT NULL,
	activity_date	DATE	NOT NULL,
	signal	NUMERIC(20,8)	NOT NULL,
	frozen_attribute_ids	JSONB	NOT NULL,
	dictionary_version	VARCHAR(100)	NOT NULL,
	scoring_policy_version	VARCHAR(100)	NOT NULL,
	created_at	TIMESTAMPTZ	NOT NULL	DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE preference.preference_checkpoint (
	preference_epoch	BIGINT	NOT NULL,
	user_id	VARCHAR(64)	NOT NULL,
	authority_revision	BIGINT	NOT NULL,
	through_event_ord	BIGINT	NOT NULL,
	through_change_ord	BIGINT	NOT NULL,
	format_version	SMALLINT	NOT NULL,
	state	JSONB	NOT NULL,
	created_at	TIMESTAMPTZ	NOT NULL	DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE preference.user_preference (
	user_id	VARCHAR(64)	NOT NULL,
	preference_epoch	BIGINT	NOT NULL	DEFAULT 0,
	authority_revision	BIGINT	NOT NULL	DEFAULT 0,
	next_event_ord	BIGINT	NOT NULL	DEFAULT 1,
	next_change_ord	BIGINT	NOT NULL	DEFAULT 1,
	reset_fence	BIGINT	NOT NULL	DEFAULT 0,
	confirmed_like_count	BIGINT	NOT NULL	DEFAULT 0,
	personalization_unlocked	BOOLEAN	NOT NULL	DEFAULT FALSE,
	personalization_enabled	BOOLEAN	NOT NULL	DEFAULT FALSE,
	constraint_version	BIGINT	NOT NULL	DEFAULT 0,
	pantry_revision	BIGINT	NOT NULL	DEFAULT 0,
	session_generation	BIGINT	NOT NULL	DEFAULT 0,
	updated_at	TIMESTAMPTZ	NOT NULL	DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE preference.swipe_action (
	action_id	VARCHAR(64)	NOT NULL,
	user_id	VARCHAR(64)	NOT NULL,
	session_id	VARCHAR(64)	NOT NULL,
	command_id	VARCHAR(64)	NOT NULL,
	product_id	VARCHAR(64)	NOT NULL,
	preference_epoch	BIGINT	NOT NULL,
	event_ord	BIGINT	NULL,
	action_type	VARCHAR(30)	NOT NULL,
	status	VARCHAR(20)	NOT NULL,
	occurred_at	TIMESTAMPTZ	NOT NULL,
	activity_date	DATE	NOT NULL,
	committed_at	TIMESTAMPTZ	NULL,
	frozen_attribute_ids	JSONB	NOT NULL,
	dictionary_version	VARCHAR(100)	NOT NULL,
	catalog_version	VARCHAR(100)	NOT NULL,
	price_krw	NUMERIC(14,2)	NULL,
	department_id	VARCHAR(64)	NULL,
	product_type_id	VARCHAR(64)	NULL,
	scoring_policy_version	VARCHAR(100)	NOT NULL,
	applied_weight	NUMERIC(12,6)	NULL,
	payload	JSONB	NOT NULL
);

CREATE TABLE preference.command_receipt (
	command_id	VARCHAR(64)	NOT NULL,
	user_id	VARCHAR(64)	NOT NULL,
	request_hash	CHAR(64)	NOT NULL,
	preference_epoch	BIGINT	NOT NULL,
	response_payload	JSONB	NOT NULL,
	created_at	TIMESTAMPTZ	NOT NULL	DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE preference.recommendation_snapshot (
	snapshot_id	VARCHAR(64)	NOT NULL,
	user_id	VARCHAR(64)	NOT NULL,
	session_id	VARCHAR(64)	NOT NULL,
	preference_epoch	BIGINT	NOT NULL,
	authority_revision	BIGINT	NOT NULL,
	constraint_version	BIGINT	NOT NULL,
	session_generation	BIGINT	NOT NULL,
	catalog_version	VARCHAR(100)	NOT NULL,
	payload	JSONB	NOT NULL,
	published_at	TIMESTAMPTZ	NOT NULL	DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE preference.user_pantry_item (
	user_id	VARCHAR(64)	NOT NULL,
	pantry_item_id	VARCHAR(64)	NOT NULL,
	owned	BOOLEAN	NOT NULL	DEFAULT TRUE,
	updated_at	TIMESTAMPTZ	NOT NULL	DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE preference.user_constraint (
	constraint_id	VARCHAR(64)	NOT NULL,
	user_id	VARCHAR(64)	NOT NULL,
	source_type	VARCHAR(40)	NOT NULL,
	target_type	VARCHAR(20)	NOT NULL,
	target_id	VARCHAR(255)	NULL,
	display_name	VARCHAR(255)	NOT NULL,
	status	VARCHAR(20)	NOT NULL,
	preference_epoch	BIGINT	NULL,
	source_action_id	VARCHAR(64)	NULL,
	created_at	TIMESTAMPTZ	NOT NULL	DEFAULT CURRENT_TIMESTAMP
);

ALTER TABLE preference.swipe_session ADD PRIMARY KEY (session_id);
ALTER TABLE preference.product_day_contribution ADD PRIMARY KEY (preference_epoch, activity_date, product_id, user_id);
ALTER TABLE preference.outbox_event ADD PRIMARY KEY (event_id);
ALTER TABLE preference.inbox_event ADD PRIMARY KEY (consumer_name, event_id);
ALTER TABLE preference.preference_change_journal ADD PRIMARY KEY (change_ord, user_id);
ALTER TABLE preference.general_activity_day ADD PRIMARY KEY (preference_epoch, activity_date, user_id);
ALTER TABLE preference.modal_activity_day ADD PRIMARY KEY (preference_epoch, activity_date, user_id);
ALTER TABLE preference.swipe_slot ADD PRIMARY KEY (slot_no, session_id);
ALTER TABLE preference.attribute_definition_snapshot ADD PRIMARY KEY (dictionary_version, attribute_id);
ALTER TABLE preference.wishlist ADD PRIMARY KEY (product_id, user_id);
ALTER TABLE preference.product_snapshot ADD PRIMARY KEY (product_id);
ALTER TABLE preference.pantry_item ADD PRIMARY KEY (pantry_item_id);
ALTER TABLE preference.product_attribute_snapshot ADD PRIMARY KEY (product_id, dictionary_version, attribute_id);
ALTER TABLE preference.price_activity_day ADD PRIMARY KEY (preference_epoch, activity_date, user_id);
ALTER TABLE preference.onboarding ADD PRIMARY KEY (user_id);
ALTER TABLE preference.wishlist_event ADD PRIMARY KEY (event_id);
ALTER TABLE preference.preference_checkpoint ADD PRIMARY KEY (preference_epoch, user_id);
ALTER TABLE preference.user_preference ADD PRIMARY KEY (user_id);
ALTER TABLE preference.swipe_action ADD PRIMARY KEY (action_id);
ALTER TABLE preference.command_receipt ADD PRIMARY KEY (command_id, user_id);
ALTER TABLE preference.recommendation_snapshot ADD PRIMARY KEY (snapshot_id);
ALTER TABLE preference.user_pantry_item ADD PRIMARY KEY (user_id, pantry_item_id);
ALTER TABLE preference.user_constraint ADD PRIMARY KEY (constraint_id);
ALTER TABLE preference.swipe_session ADD FOREIGN KEY (user_id) REFERENCES preference.user_preference (user_id);
ALTER TABLE preference.product_day_contribution ADD FOREIGN KEY (user_id) REFERENCES preference.user_preference (user_id);
ALTER TABLE preference.preference_change_journal ADD FOREIGN KEY (user_id) REFERENCES preference.user_preference (user_id);
ALTER TABLE preference.general_activity_day ADD FOREIGN KEY (user_id) REFERENCES preference.user_preference (user_id);
ALTER TABLE preference.modal_activity_day ADD FOREIGN KEY (user_id) REFERENCES preference.user_preference (user_id);
ALTER TABLE preference.swipe_slot ADD FOREIGN KEY (session_id) REFERENCES preference.swipe_session (session_id);
ALTER TABLE preference.swipe_slot ADD FOREIGN KEY (snapshot_id) REFERENCES preference.recommendation_snapshot (snapshot_id);
ALTER TABLE preference.wishlist ADD FOREIGN KEY (user_id) REFERENCES preference.user_preference (user_id);
ALTER TABLE preference.product_attribute_snapshot ADD FOREIGN KEY (product_id) REFERENCES preference.product_snapshot (product_id);
ALTER TABLE preference.price_activity_day ADD FOREIGN KEY (user_id) REFERENCES preference.user_preference (user_id);
ALTER TABLE preference.onboarding ADD FOREIGN KEY (user_id) REFERENCES preference.user_preference (user_id);
ALTER TABLE preference.wishlist_event ADD FOREIGN KEY (user_id) REFERENCES preference.user_preference (user_id);
ALTER TABLE preference.preference_checkpoint ADD FOREIGN KEY (user_id) REFERENCES preference.user_preference (user_id);
ALTER TABLE preference.swipe_action ADD FOREIGN KEY (user_id) REFERENCES preference.user_preference (user_id);
ALTER TABLE preference.swipe_action ADD FOREIGN KEY (session_id) REFERENCES preference.swipe_session (session_id);
ALTER TABLE preference.command_receipt ADD FOREIGN KEY (user_id) REFERENCES preference.user_preference (user_id);
ALTER TABLE preference.recommendation_snapshot ADD FOREIGN KEY (user_id) REFERENCES preference.user_preference (user_id);
ALTER TABLE preference.recommendation_snapshot ADD FOREIGN KEY (session_id) REFERENCES preference.swipe_session (session_id);
ALTER TABLE preference.user_pantry_item ADD FOREIGN KEY (user_id) REFERENCES preference.user_preference (user_id);
ALTER TABLE preference.user_pantry_item ADD FOREIGN KEY (pantry_item_id) REFERENCES preference.pantry_item (pantry_item_id);
ALTER TABLE preference.user_constraint ADD FOREIGN KEY (user_id) REFERENCES preference.user_preference (user_id);
ALTER TABLE preference.product_attribute_snapshot ADD FOREIGN KEY (dictionary_version, attribute_id) REFERENCES preference.attribute_definition_snapshot (dictionary_version, attribute_id);

ALTER TABLE preference.swipe_session ADD COLUMN navigation_state jsonb;
ALTER TABLE preference.swipe_slot ADD COLUMN delivery_context jsonb;
-- P02 · 직접 입력 알레르기의 원문과 사전 매핑 상태
ALTER TABLE preference.user_constraint
    ADD COLUMN raw_input_text text,
    ADD COLUMN mapping_status varchar(20),
    ADD COLUMN mapping_dictionary_version varchar(100),
    ADD CONSTRAINT fk_constraint_source_action FOREIGN KEY (source_action_id) REFERENCES preference.swipe_action(action_id),
    ADD CONSTRAINT ck_user_constraint_mapping_status CHECK (
        mapping_status IS NULL OR mapping_status IN ('UNMAPPED', 'REVIEW_REQUIRED', 'MAPPED', 'STALE')
    ),
    ADD CONSTRAINT ck_user_constraint_raw_status CHECK (
        raw_input_text IS NULL OR mapping_status IS NOT NULL
    ),
    ADD CONSTRAINT ck_user_constraint_mapped CHECK (
        mapping_status IS NULL OR mapping_status <> 'MAPPED'
        OR (target_id IS NOT NULL AND mapping_dictionary_version IS NOT NULL)
    ),
    ADD CONSTRAINT ck_user_constraint_unresolved CHECK (
        mapping_status IS NULL OR mapping_status NOT IN ('UNMAPPED', 'REVIEW_REQUIRED')
        OR (target_id IS NULL AND mapping_dictionary_version IS NULL)
    );

ALTER TABLE preference.swipe_action
    ADD CONSTRAINT ck_swipe_action_state CHECK (
      (status = 'CONFIRMED' AND event_ord IS NOT NULL AND committed_at IS NOT NULL)
      OR (status IN ('PENDING','STAGED_SAFETY','CANCELLED') AND event_ord IS NULL AND committed_at IS NULL)
    ),
    ADD CONSTRAINT ck_staged_safety_action CHECK (status <> 'STAGED_SAFETY' OR action_type = 'CANNOT_EAT');
CREATE UNIQUE INDEX uq_swipe_pending ON preference.swipe_action (user_id, preference_epoch) WHERE status = 'PENDING';
CREATE UNIQUE INDEX uq_swipe_staged_safety ON preference.swipe_action (user_id, preference_epoch) WHERE status = 'STAGED_SAFETY';
CREATE UNIQUE INDEX uq_swipe_event_order ON preference.swipe_action (user_id, preference_epoch, event_ord) WHERE event_ord IS NOT NULL;

CREATE TABLE preference.catalog_replica_state (
    singleton boolean PRIMARY KEY DEFAULT true CHECK (singleton),
    catalog_version varchar(100) NOT NULL,
    dictionary_version varchar(100) NOT NULL,
    manifest_hash char(64) NOT NULL,
    applied_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE TABLE preference.user_guide_history (
    user_id varchar(64) NOT NULL REFERENCES preference.user_preference(user_id),
    source_lifecycle_key varchar(255) NOT NULL,
    guide_code varchar(30) NOT NULL CHECK (guide_code IN ('HOME_INTRO','FIRST_UNLOCK_MODAL','TASTE_TAB_COACHMARK')),
    claim_token varchar(64) UNIQUE,
    claimed_at timestamptz,
    shown_at timestamptz,
    terminal_action varchar(20) CHECK (terminal_action IN ('COMPLETED','SKIPPED','LATER','RESET_SUPPRESSED')),
    terminal_at timestamptz,
    PRIMARY KEY (user_id, source_lifecycle_key, guide_code),
    CHECK ((terminal_action IS NULL) = (terminal_at IS NULL))
);
ALTER TABLE preference.pantry_item ADD CONSTRAINT uq_pantry_dictionary_pair UNIQUE (pantry_item_id, dictionary_version);
CREATE TABLE preference.pantry_input_entry (
    entry_id varchar(64) PRIMARY KEY,
    user_id varchar(64) NOT NULL REFERENCES preference.user_preference(user_id),
    raw_text text NOT NULL,
    search_key varchar(255) NOT NULL,
    normalization_policy_version varchar(100) NOT NULL,
    mapping_status varchar(24) NOT NULL DEFAULT 'UNMAPPED'
        CHECK (mapping_status IN ('UNMAPPED','REVIEW_REQUIRED','MAPPED','STALE')),
    mapping_revision bigint NOT NULL DEFAULT 0 CHECK (mapping_revision >= 0),
    entry_revision bigint NOT NULL DEFAULT 1 CHECK (entry_revision > 0),
    pantry_item_id varchar(64),
    dictionary_version varchar(100),
    mapping_evidence jsonb,
    owned boolean NOT NULL DEFAULT true,
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    FOREIGN KEY (pantry_item_id, dictionary_version)
        REFERENCES preference.pantry_item(pantry_item_id, dictionary_version) MATCH FULL,
    CHECK (mapping_status <> 'MAPPED' OR pantry_item_id IS NOT NULL)
);
CREATE TABLE preference.privacy_operation (
    withdrawal_request_id varchar(64) PRIMARY KEY,
    user_id varchar(64) NOT NULL,
    source_lifecycle_key varchar(255) NOT NULL,
    state varchar(20) NOT NULL CHECK (state IN ('BLOCKED','LOCAL_DONE')),
    blocked_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    completed_at timestamptz,
    CHECK ((state = 'LOCAL_DONE') = (completed_at IS NOT NULL)),
    UNIQUE (user_id, source_lifecycle_key)
);
CREATE INDEX ix_impression_daily ON preference.swipe_slot (exposed_at, session_id, product_id) WHERE exposed_at IS NOT NULL;
CREATE INDEX ix_swipe_action_user ON preference.swipe_action (user_id, preference_epoch);
CREATE INDEX ix_wishlist_user ON preference.wishlist (user_id, added_at DESC);
