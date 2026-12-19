-- identity-service V2: 회원·인증 테이블 생성
-- 원본: ERD v2 (identity_erd_v2_erdcloud.sql + identity_extra_indexes.sql, 2026-12-18)
-- 위치: identity-service/src/main/resources/db/migration/V2__create_identity_tables.sql
-- 실행 스키마: identity (application.yml의 spring.flyway.schemas)
--
-- [미정] 테이블 이름: ERD 그대로 identity__ 접두어를 유지함. 스키마(identity)로 이미 나뉘어 있어
--        접두어를 뺄지는 팀 확인 필요. 바꾸게 되면 develop 머지 전에는 이 파일을 고치고 로컬 DB를 초기화하면 됨.
-- [미정] user_account.status 값: 현재 ACTIVE / WITHDRAWN만 사용 예정. 탈퇴 계정 재가입 허용 여부, 익명화 시점 미정.
-- [미정] withdrawal_task.status 값과 재시도 정책 미정(기본값 PENDING만 ERD에 있음).
-- [미정] 기본 닉네임 생성 규칙의 숫자 자릿수·재시도 횟수(API-ID-001에 없음). 테이블에는 영향 없음.

CREATE TABLE identity__user_account (
	user_id	VARCHAR(64)	NOT NULL,
	nickname	VARCHAR(10)	NOT NULL,
	profile_image_url	TEXT	NULL,
	status	VARCHAR(20)	NOT NULL	DEFAULT 'ACTIVE',
	version	BIGINT	NOT NULL	DEFAULT 0,
	created_at	TIMESTAMPTZ	NOT NULL	DEFAULT CURRENT_TIMESTAMP,
	updated_at	TIMESTAMPTZ	NOT NULL	DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE identity__social_account (
	social_account_id	VARCHAR(64)	NOT NULL,
	user_id	VARCHAR(64)	NOT NULL,
	provider	VARCHAR(16)	NOT NULL,
	provider_subject	VARCHAR(255)	NOT NULL,
	created_at	TIMESTAMPTZ	NOT NULL	DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE identity__auth_session (
	session_id	VARCHAR(64)	NOT NULL,
	user_id	VARCHAR(64)	NOT NULL,
	refresh_token_hash	VARCHAR(128)	NOT NULL,
	expires_at	TIMESTAMPTZ	NOT NULL,
	revoked_at	TIMESTAMPTZ	NULL,
	created_at	TIMESTAMPTZ	NOT NULL	DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE identity__withdrawal_task (
	request_id	VARCHAR(64)	NOT NULL,
	user_id	VARCHAR(64)	NOT NULL,
	status	VARCHAR(20)	NOT NULL	DEFAULT 'PENDING',
	requested_at	TIMESTAMPTZ	NOT NULL	DEFAULT CURRENT_TIMESTAMP,
	completed_at	TIMESTAMPTZ	NULL
);

CREATE TABLE identity__withdrawal_ack (
	request_id	VARCHAR(64)	NOT NULL,
	service_name	VARCHAR(30)	NOT NULL,
	status	VARCHAR(20)	NOT NULL,
	processed_at	TIMESTAMPTZ	NULL,
	error_code	VARCHAR(100)	NULL
);

CREATE TABLE identity__outbox_event (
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

CREATE TABLE identity__inbox_event (
	consumer_name	VARCHAR(100)	NOT NULL,
	event_id	VARCHAR(64)	NOT NULL,
	source_service	VARCHAR(30)	NOT NULL,
	aggregate_id	VARCHAR(64)	NOT NULL,
	aggregate_revision	BIGINT	NOT NULL,
	processed_at	TIMESTAMPTZ	NOT NULL	DEFAULT CURRENT_TIMESTAMP
);

-- 기본키
ALTER TABLE identity__user_account ADD CONSTRAINT PK_IDENTITY__USER_ACCOUNT PRIMARY KEY (
	user_id
);

ALTER TABLE identity__social_account ADD CONSTRAINT PK_IDENTITY__SOCIAL_ACCOUNT PRIMARY KEY (
	social_account_id
);

ALTER TABLE identity__auth_session ADD CONSTRAINT PK_IDENTITY__AUTH_SESSION PRIMARY KEY (
	session_id
);

ALTER TABLE identity__withdrawal_task ADD CONSTRAINT PK_IDENTITY__WITHDRAWAL_TASK PRIMARY KEY (
	request_id
);

ALTER TABLE identity__withdrawal_ack ADD CONSTRAINT PK_IDENTITY__WITHDRAWAL_ACK PRIMARY KEY (
	request_id,
	service_name
);

ALTER TABLE identity__outbox_event ADD CONSTRAINT PK_IDENTITY__OUTBOX_EVENT PRIMARY KEY (
	event_id
);

ALTER TABLE identity__inbox_event ADD CONSTRAINT PK_IDENTITY__INBOX_EVENT PRIMARY KEY (
	consumer_name,
	event_id
);

-- 유니크
ALTER TABLE identity__user_account ADD CONSTRAINT UQ_IDENTITY__USER_ACCOUNT_NICKNAME UNIQUE (
	nickname
);

ALTER TABLE identity__social_account ADD CONSTRAINT UQ_IDENTITY__SOCIAL_ACCOUNT_PROVIDER_SUBJECT UNIQUE (
	provider,
	provider_subject
);

ALTER TABLE identity__auth_session ADD CONSTRAINT UQ_IDENTITY__AUTH_SESSION_REFRESH_TOKEN_HASH UNIQUE (
	refresh_token_hash
);

-- 외래키
ALTER TABLE identity__social_account ADD CONSTRAINT FK_identity__user_account_TO_identity__social_account_1 FOREIGN KEY (
	user_id
)
REFERENCES identity__user_account (
	user_id
);

ALTER TABLE identity__auth_session ADD CONSTRAINT FK_identity__user_account_TO_identity__auth_session_1 FOREIGN KEY (
	user_id
)
REFERENCES identity__user_account (
	user_id
);

ALTER TABLE identity__withdrawal_task ADD CONSTRAINT FK_identity__user_account_TO_identity__withdrawal_task_1 FOREIGN KEY (
	user_id
)
REFERENCES identity__user_account (
	user_id
);

ALTER TABLE identity__withdrawal_ack ADD CONSTRAINT FK_identity__withdrawal_task_TO_identity__withdrawal_ack_1 FOREIGN KEY (
	request_id
)
REFERENCES identity__withdrawal_task (
	request_id
);

-- ===== 추가 인덱스 (identity_extra_indexes.sql) =====
-- 탈퇴·로그아웃 시 한 사용자의 살아 있는 세션을 모두 끊을 때 사용
CREATE INDEX IX_IDENTITY__AUTH_SESSION_USER_ACTIVE
	ON identity__auth_session (user_id)
	WHERE revoked_at IS NULL;

-- 소셜 계정·탈퇴 요청을 사용자 기준으로 찾을 때 사용(FK 컬럼은 PostgreSQL이 자동으로 인덱스를 만들지 않음)
CREATE INDEX IX_IDENTITY__SOCIAL_ACCOUNT_USER ON identity__social_account (user_id);
CREATE INDEX IX_IDENTITY__WITHDRAWAL_TASK_USER ON identity__withdrawal_task (user_id);

-- 아직 발행하지 않은 이벤트를 오래된 순서로 찾을 때 사용
CREATE INDEX IX_IDENTITY__OUTBOX_EVENT_UNPUBLISHED
	ON identity__outbox_event (occurred_at)
	WHERE published_at IS NULL;
