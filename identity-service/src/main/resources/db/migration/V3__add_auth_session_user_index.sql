-- identity-service V3: auth_session.user_id 전체 인덱스 추가 (PR #22 리뷰 의견)
-- V2의 부분 인덱스는 revoked_at IS NULL인 행만 담아, 끊긴 세션까지 포함한 조회와 외래키 검사에는 쓰이지 못함
CREATE INDEX IX_AUTH_SESSION_USER ON auth_session (user_id);
