-- WBS 2.7.6: 피드 저장 해제(API-COM-006)는 행을 지우지 않고 deleted_at으로 표시한다(API 명세서 개요 '삭제 처리').
-- 다시 저장하면 같은 행을 되살리고 created_at을 저장한 시각으로 바꾼다.
ALTER TABLE post_bookmark ADD COLUMN deleted_at TIMESTAMPTZ NULL;

-- 내 피드 저장 탭(API-COM-012 BOOKMARKED) 저장 최신순: 해제한 것은 뺀다
DROP INDEX ix_post_bookmark__user_created;
CREATE INDEX ix_post_bookmark__user_created
    ON post_bookmark (user_id, created_at DESC)
    WHERE deleted_at IS NULL;
