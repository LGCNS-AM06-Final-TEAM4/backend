-- 상품 선택을 모으기 시작한 시각. 이때부터 24시간이 모두 모여야 "지금 많이 찾는 상품" 순위를 낸다.
-- 선택 기록이 없는 것과 아직 모으지 않은 것을 구분하려고 저장한다. 행은 항상 하나다.
CREATE TABLE catalog.popular_search_collection (
    singleton BOOLEAN PRIMARY KEY DEFAULT TRUE CHECK (singleton),
    started_at TIMESTAMPTZ NOT NULL
);

INSERT INTO catalog.popular_search_collection (started_at) VALUES (CURRENT_TIMESTAMP);
