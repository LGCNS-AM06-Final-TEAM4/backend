# 받아 둔 상품 배치를 확인하고 catalog DB에 넣는다. ECS 1회성 작업(catalog_load.tf)의 load 컨테이너가 bash -c로 실행한다.
#
# - manifest.json은 Terraform에 고정한 해시와, 나머지 파일은 manifest에 적힌 해시와 비교한다. 다르면 DB에 쓰기 전에 멈춘다.
# - 로그에는 건수 · 해시 · 버전만 남긴다. 오류에 상품 내용이 섞이지 않게 psql 오류는 짧게(terse) 찍는다.
#
# 환경변수: ACTION(load · check · undo), BATCH_DIR · BATCH_ID · MANIFEST_SHA256 · *_DICTIONARY_VERSION, *_SQL, PG*, 금고에서 PGPASSWORD
set -euo pipefail

export PGCONNECT_TIMEOUT=10
run_psql() { psql -X -w -q -v ON_ERROR_STOP=1 -v VERBOSITY=terse "$@"; }
fail() { echo "중단: $1" >&2; exit 1; }

case "$ACTION" in load | check | undo) ;; *) fail "ACTION은 load, check, undo 중 하나여야 해요" ;; esac
[ -n "${PGPASSWORD:-}" ] || fail "환경변수 PGPASSWORD가 비어 있어요"
cd "$BATCH_DIR"

# 1) manifest를 고정한 해시와 비교
echo "$MANIFEST_SHA256  manifest.json" | sha256sum -c --status || fail "manifest.json의 해시가 고정한 값과 달라요"

# 2) 나머지 파일을 manifest와 비교 (JSON을 읽으려고 DB에 SELECT만 한다)
HASHES=$(run_psql -At -F '  ' <<'SQL'
\set manifest `cat manifest.json`
\getenv batch_id BATCH_ID
SELECT f->>'sha256', f->>'relativePath'
  FROM jsonb_array_elements(:'manifest'::jsonb->'files') f
 WHERE :'manifest'::jsonb->>'batchId' = :'batch_id'
   AND f->>'role' IN ('curated_products', 'allergen_dictionary', 'allergen_evidence', 'attribute_dictionary');
SQL
)
[ "$(grep -c . <<<"$HASHES")" = 4 ] || fail "manifest의 배치 번호나 파일 목록이 예상과 달라요"
sha256sum -c <<<"$HASHES" || fail "받은 파일의 해시가 manifest와 달라요"

# 3) 테이블은 catalog-service의 Flyway가 만든다
[ "$(run_psql -Atc "SELECT to_regclass('catalog.catalog_release_item') IS NOT NULL")" = t ] ||
  fail "catalog 테이블이 없어요. catalog-service를 먼저 켜요"

case "$ACTION" in
  load)
    run_psql -f <(printf '%s\n' "$LOAD_SQL")
    echo "적재 완료: 배치 $BATCH_ID"
    ;;
  undo)
    run_psql -f <(printf '%s\n' "$UNDO_SQL")
    echo "되돌리기 완료: 배치 $BATCH_ID"
    exit 0
    ;;
esac

# 4) 대조표와 대조용 JSON
RESULT=$(run_psql -f <(printf '%s\n' "$CHECK_SQL"))
echo "$RESULT"
if grep -q '다름' <<<"$RESULT"; then
  fail "건수가 예상과 다른 항목이 있어요. 넣은 데이터는 DB에 그대로 있어요"
fi
echo "완료: 대조표가 모두 일치해요"
