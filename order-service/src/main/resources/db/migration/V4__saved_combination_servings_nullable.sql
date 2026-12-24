-- 인원을 모르는 조합(인원 없는 피드를 결제해 C-01에서 저장)은 1명으로 지어내지 않고 비워 둔다.
-- purchased_combination.servings와 같은 규칙. 기존 행은 그대로.
ALTER TABLE saved_combination ALTER COLUMN servings DROP NOT NULL;
