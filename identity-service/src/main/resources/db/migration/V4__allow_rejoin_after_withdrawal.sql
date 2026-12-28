-- identity-service V4: 탈퇴 후 재가입 허용 (API-ID-007)
-- 탈퇴한 회원의 소셜 연결은 지우지 않고 탈퇴 시각을 남기며, 중복은 탈퇴하지 않은 행끼리만 검사함
ALTER TABLE social_account ADD COLUMN withdrawn_at TIMESTAMPTZ NULL;

-- 이미 탈퇴 상태인 회원이 있으면 채움(정확한 탈퇴 시각이 없어 updated_at으로 대신함)
UPDATE social_account s
SET withdrawn_at = u.updated_at
FROM user_account u
WHERE u.user_id = s.user_id
	AND u.status = 'WITHDRAWN';

ALTER TABLE social_account DROP CONSTRAINT UQ_SOCIAL_ACCOUNT_PROVIDER_SUBJECT;

CREATE UNIQUE INDEX UQ_SOCIAL_ACCOUNT_ACTIVE_PROVIDER_SUBJECT
	ON social_account (provider, provider_subject)
	WHERE withdrawn_at IS NULL;
