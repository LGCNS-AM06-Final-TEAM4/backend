-- EVT-001 회원 탈퇴: 수명(lifecycle_key) 차단 영속화 및 request_id별 처리 상태 추적 (order-service 내부용)

CREATE TABLE IF NOT EXISTS orders__withdrawal_state (
    request_id      VARCHAR(64)  NOT NULL,
    user_id         VARCHAR(64)  NOT NULL,
    lifecycle_key   VARCHAR(255) NOT NULL,
    status          VARCHAR(20)  NOT NULL,
    error_code      VARCHAR(64)  NULL,
    withdrawn_at    TIMESTAMPTZ  NOT NULL,
    blocked_at      TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    completed_at    TIMESTAMPTZ  NULL,
    updated_at      TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT PK_ORDERS__WITHDRAWAL_STATE PRIMARY KEY (request_id)
);

CREATE INDEX IF NOT EXISTS IDX_ORDERS__WITHDRAWAL_USER_LIFECYCLE
    ON orders__withdrawal_state (user_id, lifecycle_key);
