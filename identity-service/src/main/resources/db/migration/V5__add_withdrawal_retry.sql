-- identity-service V5: 탈퇴 처리 실패 건 재시도 (EVT-007)
-- withdrawal_ack.status: PENDING(identity-service의 사진 삭제만) / DONE / FAILED
-- withdrawal_task.status: PENDING / COMPLETED / FAILED(재시도를 다 썼는데 끝나지 않은 서비스가 있음)
ALTER TABLE withdrawal_ack ADD COLUMN retry_count INT NOT NULL DEFAULT 0;
-- NULL이면 더 시도하지 않음
ALTER TABLE withdrawal_ack ADD COLUMN next_retry_at TIMESTAMPTZ NULL;

CREATE INDEX IX_WITHDRAWAL_ACK_NEXT_RETRY
	ON withdrawal_ack (next_retry_at)
	WHERE next_retry_at IS NOT NULL;

-- 지금까지는 사진 삭제가 실패해도 기록이 없었으므로, 사진이 있던 탈퇴 회원은 한 번 더 지움(이미 지운 파일이면 그대로 성공)
INSERT INTO withdrawal_ack (request_id, service_name, status, next_retry_at)
SELECT t.request_id, 'identity-service', 'PENDING', CURRENT_TIMESTAMP
FROM withdrawal_task t
JOIN user_account u ON u.user_id = t.user_id
WHERE u.profile_image_url IS NOT NULL;
