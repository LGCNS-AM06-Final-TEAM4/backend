-- 추천판에 적용된 재료사전 적재판. 속성 사전(dictionary_version)과 독립적으로 바뀐다.
-- NULL은 유효한 재료판을 확인하지 못했다는 뜻이며 재료 제약을 안전하다고 추정하지 않는다.
ALTER TABLE preference.catalog_replica_state
    ADD COLUMN ingredient_release_version varchar(100) NULL,
    ADD CONSTRAINT ck_replica_ingredient_release CHECK (
        ingredient_release_version IS NULL OR ingredient_release_version ~ '^ingredient-[0-9a-f]{64}$'
    );

COMMENT ON COLUMN preference.catalog_replica_state.ingredient_release_version IS
    'CAT-I05 manifest.ingredientReleaseVersion. 확인할 수 없으면 NULL';
COMMENT ON COLUMN preference.user_constraint.mapping_dictionary_version IS
    'target_id의 근거 판. ALLERGEN은 알레르기 사전판, INGREDIENT는 등록 당시 재료 적재판. INGREDIENT의 NULL은 근거 미확인이다';

-- 재료 제약의 현재 적용 결과. 등록 원본(user_constraint)과 행동 원장(swipe_action)은 바꾸지 않는다.
-- target_release가 적용판과 같고 blocked_reason이 없을 때만 target_id를 쓴다. 행이 없으면 미해결이다.
CREATE TABLE preference.user_constraint_ingredient (
    constraint_id varchar(64) PRIMARY KEY REFERENCES preference.user_constraint(constraint_id) ON DELETE CASCADE,
    source_release varchar(100) NOT NULL,
    source_id varchar(255) NOT NULL,
    target_release varchar(100) NOT NULL,
    target_id varchar(255) NOT NULL,
    evidence varchar(64) NOT NULL CHECK (evidence = 'SAME_RELEASE' OR evidence ~ '^[0-9a-f]{64}$'),
    blocked_reason varchar(40) NULL,
    applied_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CHECK (evidence <> 'SAME_RELEASE' OR (source_release = target_release AND source_id = target_id))
);

COMMENT ON TABLE preference.user_constraint_ingredient IS '재료 제약별 재매핑 적용 기록. 제약당 현재 결과 한 행';
COMMENT ON COLUMN preference.user_constraint_ingredient.evidence IS '승인 대응표 파일의 SHA-256. 등록판과 대상판이 같으면 SAME_RELEASE';
COMMENT ON COLUMN preference.user_constraint_ingredient.blocked_reason IS '같은 대상판에서 근거가 충돌해 사용을 멈춘 이유';
