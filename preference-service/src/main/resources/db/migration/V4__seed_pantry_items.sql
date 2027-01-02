-- 보유 조미료 표준 목록 1차 25종. ID는 화면이 쓰는 값과 같다.
-- 레시피 재료 ID가 확인되지 않은 양조간장·초고추장·볶음 들깨는 넣지 않는다.
-- 배포 환경에 preference.context.seasonings 대응표가 먼저 있어야 한다. 없으면 PREF-I01이 503을 준다.
-- 뜻이 바뀌면 이 행을 고치지 않고 새 ID를 만든다. 재료사전 대응이 확정되지 않아 semantic_id는 비워 둔다.
-- 서비스 계정에는 TEMP 권한이 없어 임시 테이블 대신 일반 테이블을 쓰고 끝에서 지운다. 실패하면 트랜잭션과 함께 사라진다.
CREATE TABLE preference.pantry_seed (
    pantry_item_id VARCHAR(64) PRIMARY KEY,
    name           VARCHAR(255) NOT NULL UNIQUE,
    category       VARCHAR(100) NOT NULL
);

INSERT INTO preference.pantry_seed (pantry_item_id, name, category) VALUES
    ('salt', '소금', 'BASIC'),
    ('sugar', '설탕', 'BASIC'),
    ('soy-sauce', '간장', 'BASIC'),
    ('cooking-oil', '식용유', 'BASIC'),
    ('sesame-oil', '참기름', 'BASIC'),
    ('pepper', '후추', 'BASIC'),
    ('vinegar', '식초', 'BASIC'),
    ('perilla-oil', '들기름', 'BASIC'),
    ('soup-soy-sauce', '국간장', 'BASIC'),
    ('mirin', '맛술', 'BASIC'),
    ('starch-syrup', '물엿', 'BASIC'),
    ('oligosaccharide', '올리고당', 'BASIC'),
    ('gochujang', '고추장', 'PASTE'),
    ('doenjang', '된장', 'PASTE'),
    ('ssamjang', '쌈장', 'PASTE'),
    ('chunjang', '춘장', 'PASTE'),
    ('red-pepper-powder', '고춧가루', 'POWDER_SAUCE'),
    ('sesame', '참깨', 'POWDER_SAUCE'),
    ('ketchup', '케첩', 'POWDER_SAUCE'),
    ('mayonnaise', '마요네즈', 'POWDER_SAUCE'),
    ('oyster-sauce', '굴소스', 'POWDER_SAUCE'),
    ('perilla-powder', '들깨가루', 'POWDER_SAUCE'),
    ('curry-powder', '카레가루', 'POWDER_SAUCE'),
    ('starch', '전분', 'POWDER_SAUCE'),
    ('mustard', '머스타드', 'POWDER_SAUCE');

-- 이미 있는 행과 값이 다르면 덮어쓰지 않고 배포를 멈춘다.
DO $$
DECLARE conflicts TEXT;
BEGIN
    SELECT string_agg(p.pantry_item_id, ', ' ORDER BY p.pantry_item_id) INTO conflicts
    FROM preference.pantry_item p JOIN preference.pantry_seed s USING (pantry_item_id)
    WHERE (p.name, p.category, p.dictionary_version, p.active, p.semantic_id)
          IS DISTINCT FROM (s.name, s.category, 'pantry-v1', true, NULL);
    IF conflicts IS NOT NULL THEN
        RAISE EXCEPTION 'pantry_item 기존 값이 표준 목록과 다릅니다: %', conflicts;
    END IF;
END $$;

INSERT INTO preference.pantry_item (pantry_item_id, name, category, dictionary_version, active)
SELECT pantry_item_id, name, category, 'pantry-v1', true FROM preference.pantry_seed
ON CONFLICT (pantry_item_id) DO NOTHING;

DROP TABLE preference.pantry_seed;
