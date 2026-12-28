-- #258 EVT-005 순서 기준: 저장 여부(저장·삭제)를 마지막으로 반영한 시각.
-- EVT-005 SAVE·UNSAVE는 이벤트의 occurredAt(지금보다 미래면 지금), ORD-021·024는 처리한 시각을 남긴다. 값은 뒤로 가지 않는다.
-- 이 시각보다 오래된 SAVE·UNSAVE는 저장 여부를 바꾸지 않는다 (늦게 온 예전 SAVE가 삭제를 되돌리지 않게).
-- ORD-I05가 savedStateAt으로 돌려준다. NULL = 저장 여부를 바꾼 적 없음 (임시 저장만 있었던 조합).
ALTER TABLE saved_combination ADD COLUMN saved_state_at TIMESTAMPTZ NULL;

-- 기존 저장 조합은 저장한 시각(saved_at)으로 채운다. 삭제·임시 저장 행은 언제 왜 지워졌는지 구분할 수 없어 비워 둔다.
UPDATE saved_combination SET saved_state_at = saved_at WHERE is_saved AND deleted_at IS NULL;
