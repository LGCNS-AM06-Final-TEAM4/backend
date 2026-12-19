-- identity-service V2: 회원·인증 테이블 생성
-- 원본: ERD v2 (identity_erd_v2_erdcloud.sql + identity_extra_indexes.sql, 2026-12-18)
-- 위치: identity-service/src/main/resources/db/migration/V2__create_identity_tables.sql
-- 실행 스키마: identity (application.yml의 spring.flyway.schemas)
--
-- 테이블 이름에 서비스 접두어를 붙이지 않음(2026-12-19 회의 결정). ERD v2의 identity__ 접두어는 뺐고, 서비스는 스키마로 구분함.
-- [미정] user_account.status 값: 현재 ACTIVE / WITHDRAWN만 사용 예정. 탈퇴 계정 재가입 허용 여부, 익명화 시점 미정.
-- [미정] withdrawal_task.status 값과 재시도 정책 미정(기본값 PENDING만 ERD에 있음).
-- [미정] 기본 닉네임 생성 규칙의 숫자 자릿수·재시도 횟수(API-ID-001에 없음). 테이블에는 영향 없음.

CREATE TABLE user_account (
	user_id	VARCHAR(64)	NOT NULL,
	nickname	VARCHAR(10)	NOT NULL,
	profile_image_url	TEXT	NULL,
	status	VARCHAR(20)	NOT NULL	DEFAULT 'ACTIVE',
	version	BIGINT	NOT NULL	DEFAULT 0,
	created_at	TIMESTAMPTZ	NOT NULL	DEFAULT CURRENT_TIMESTAMP,
	updated_at	TIMESTAMPTZ	NOT NULL	DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE social_account (
	social_account_id	VARCHAR(64)	NOT NULL,
	user_id	VARCHAR(64)	NOT NULL,
	provider	VARCHAR(16)	NOT NULL,
	provider_subject	VARCHAR(255)	NOT NULL,
	created_at	TIMESTAMPTZ	NOT NULL	DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE auth_session (
	session_id	VARCHAR(64)	NOT NULL,
	user_id	VARCHAR(64)	NOT NULL,
	refresh_token_hash	VARCHAR(128)	NOT NULL,
	expires_at	TIMESTAMPTZ	NOT NULL,
	revoked_at	TIMESTAMPTZ	NULL,
	created_at	TIMESTAMPTZ	NOT NULL	DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE withdrawal_task (
	request_id	VARCHAR(64)	NOT NULL,
	user_id	VARCHAR(64)	NOT NULL,
	status	VARCHAR(20)	NOT NULL	DEFAULT 'PENDING',
	requested_at	TIMESTAMPTZ	NOT NULL	DEFAULT CURRENT_TIMESTAMP,
	completed_at	TIMESTAMPTZ	NULL
);

CREATE TABLE withdrawal_ack (
	request_id	VARCHAR(64)	NOT NULL,
	service_name	VARCHAR(30)	NOT NULL,
	status	VARCHAR(20)	NOT NULL,
	processed_at	TIMESTAMPTZ	NULL,
	error_code	VARCHAR(100)	NULL
);

CREATE TABLE outbox_event (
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

CREATE TABLE inbox_event (
	consumer_name	VARCHAR(100)	NOT NULL,
	event_id	VARCHAR(64)	NOT NULL,
	source_service	VARCHAR(30)	NOT NULL,
	aggregate_id	VARCHAR(64)	NOT NULL,
	aggregate_revision	BIGINT	NOT NULL,
	processed_at	TIMESTAMPTZ	NOT NULL	DEFAULT CURRENT_TIMESTAMP
);

-- 기본키
ALTER TABLE user_account ADD CONSTRAINT PK_USER_ACCOUNT PRIMARY KEY (
	user_id
);

ALTER TABLE social_account ADD CONSTRAINT PK_SOCIAL_ACCOUNT PRIMARY KEY (
	social_account_id
);

ALTER TABLE auth_session ADD CONSTRAINT PK_AUTH_SESSION PRIMARY KEY (
	session_id
);

ALTER TABLE withdrawal_task ADD CONSTRAINT PK_WITHDRAWAL_TASK PRIMARY KEY (
	request_id
);

ALTER TABLE withdrawal_ack ADD CONSTRAINT PK_WITHDRAWAL_ACK PRIMARY KEY (
	request_id,
	service_name
);

ALTER TABLE outbox_event ADD CONSTRAINT PK_OUTBOX_EVENT PRIMARY KEY (
	event_id
);

ALTER TABLE inbox_event ADD CONSTRAINT PK_INBOX_EVENT PRIMARY KEY (
	consumer_name,
	event_id
);

-- 유니크
ALTER TABLE user_account ADD CONSTRAINT UQ_USER_ACCOUNT_NICKNAME UNIQUE (
	nickname
);

ALTER TABLE social_account ADD CONSTRAINT UQ_SOCIAL_ACCOUNT_PROVIDER_SUBJECT UNIQUE (
	provider,
	provider_subject
);

ALTER TABLE auth_session ADD CONSTRAINT UQ_AUTH_SESSION_REFRESH_TOKEN_HASH UNIQUE (
	refresh_token_hash
);

-- 외래키
ALTER TABLE social_account ADD CONSTRAINT FK_user_account_TO_social_account_1 FOREIGN KEY (
	user_id
)
REFERENCES user_account (
	user_id
);

ALTER TABLE auth_session ADD CONSTRAINT FK_user_account_TO_auth_session_1 FOREIGN KEY (
	user_id
)
REFERENCES user_account (
	user_id
);

ALTER TABLE withdrawal_task ADD CONSTRAINT FK_user_account_TO_withdrawal_task_1 FOREIGN KEY (
	user_id
)
REFERENCES user_account (
	user_id
);

ALTER TABLE withdrawal_ack ADD CONSTRAINT FK_withdrawal_task_TO_withdrawal_ack_1 FOREIGN KEY (
	request_id
)
REFERENCES withdrawal_task (
	request_id
);

-- ===== 추가 인덱스 (identity_extra_indexes.sql) =====
-- 탈퇴·로그아웃 시 한 사용자의 살아 있는 세션을 모두 끊을 때 사용
CREATE INDEX IX_AUTH_SESSION_USER_ACTIVE
	ON auth_session (user_id)
	WHERE revoked_at IS NULL;

-- 소셜 계정·탈퇴 요청을 사용자 기준으로 찾을 때 사용(FK 컬럼은 PostgreSQL이 자동으로 인덱스를 만들지 않음)
CREATE INDEX IX_SOCIAL_ACCOUNT_USER ON social_account (user_id);
CREATE INDEX IX_WITHDRAWAL_TASK_USER ON withdrawal_task (user_id);

-- 아직 발행하지 않은 이벤트를 오래된 순서로 찾을 때 사용
CREATE INDEX IX_OUTBOX_EVENT_UNPUBLISHED
	ON outbox_event (occurred_at)
	WHERE published_at IS NULL;
