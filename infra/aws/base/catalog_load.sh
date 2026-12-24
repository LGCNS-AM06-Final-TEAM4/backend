# 받아 둔 상품 배치를 확인하고 catalog DB에 넣는다. ECS 1회성 작업(catalog_load.tf)의 load 컨테이너가 bash -c로 실행한다.
#
# - 앞에 catalog_load_input.sh가 붙는다 (배치 값 확인, fail 함수).
# - manifest.json은 실행할 때 넘긴 해시와, 나머지 파일은 manifest에 적힌 해시와 비교한다. 다르면 DB에 쓰기 전에 멈춘다.
# - 로그에는 건수 · 해시 · 버전만 남긴다. 오류에 상품 내용이 섞이지 않게 psql 오류는 짧게(terse) 찍는다.
#
# 환경변수: ACTION(load · check · undo), BATCH_DIR, HOME_CATEGORIES_GZ, SEARCH_DICTIONARY_VERSION, *_SQL, PG*, 금고에서 PGPASSWORD
# 실행할 때 넘기는 값: BATCH_ID, MANIFEST_SHA256, ATTRIBUTE_DICTIONARY_VERSION

export PGCONNECT_TIMEOUT=10
run_psql() { psql -X -w -q -v ON_ERROR_STOP=1 -v VERBOSITY=terse "$@"; }

case "$ACTION" in load | check | undo) ;; *) fail "ACTION은 load, check, undo 중 하나여야 해요" ;; esac
[ -n "${PGPASSWORD:-}" ] || fail "환경변수 PGPASSWORD가 비어 있어요"
cd "$BATCH_DIR"

# 1) fetch가 받은 값과 같은지, manifest가 실행할 때 넘긴 해시와 같은지 확인
[ "$(cat inputs)" = "$INPUTS" ] || fail "fetch와 load가 받은 배치 값이 서로 달라요"
echo "$MANIFEST_SHA256  manifest.json" | sha256sum -c --status || fail "manifest.json의 해시가 넘긴 값과 달라요"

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

# 4) 예상 건수. 적재 SQL과 같은 실수를 하지 않게, JSON으로 풀지 않고 원본 파일의 글자에서 따로 센다
count_source() {
  LC_ALL=C awk '
    function has(key, value) { return $0 ~ ("\"" key "\"[ \t]*:[ \t]*" value) }
    function part(key, shape,   s) { # "key": 뒤의 [...]나 {...} 안쪽 글자
      if (!match($0, "\"" key "\"[ \t]*:[ \t]*" shape)) return ""
      s = substr($0, RSTART, RLENGTH); sub(/^"[^"]*"[ \t]*:[ \t]*./, "", s)
      s = substr(s, 1, length(s) - 1); gsub(/[ \t]/, "", s); return s
    }
    function scalar(key,   s) { # "key": 뒤의 숫자나 문자열 하나. 없거나 null이면 빈 값
      if (!match($0, "\"" key "\"[ \t]*:[ \t]*(\"[^\"]*\"|[^\",} \t\r]+)")) return ""
      s = substr($0, RSTART, RLENGTH); sub(/^"[^"]*"[ \t]*:[ \t]*/, "", s)
      if (s == "null") return ""
      gsub(/"/, "", s); return s
    }
    /[^ \t\r]/ {
      products++
      candidate += has("project_candidate_eligible", "true"); excluded += has("project_candidate_eligible", "false")
      sold_out += has("is_sold_out", "true"); not_recommendable += has("recommendable", "false")
      c = split(part("allergen_codes_contained", "\\[[^]]*\\]"), x, ","); m = split(part("allergen_codes_may_contain", "\\[[^]]*\\]"), x, ",")
      contains += c; may_contain += m; if (c + m) labeled++
      if (has("allergen_verification_status", "\"VERIFIED\"")) { verified += c + m; verified_all++; if (c + m) verified_products++ }
      # 한 상품에 같은 속성 번호가 두 번 있으면 한 번만 센다. 상품 종류(product_type_id)도 함께 센다
      s = part("attribute_ids", "[{][^}]*[}]"); split("", seen)
      while (match(s, /\[[^]]*\]/)) {
        n = split(substr(s, RSTART + 1, RLENGTH - 2), x, ","); s = substr(s, RSTART + RLENGTH)
        for (i = 1; i <= n; i++) { gsub(/"/, "", x[i]); if (!(x[i] in seen)) { seen[x[i]] = 1; links++ } }
      }
      s = scalar("product_type_id"); if (s != "" && !(s in seen)) links++
    }
    END {
      printf "e_products=%d\ne_candidate=%d\ne_excluded=%d\ne_sold_out=%d\ne_not_recommendable=%d\n", products, candidate, excluded, sold_out, not_recommendable
      printf "e_contains=%d\ne_may_contain=%d\ne_labeled=%d\ne_verified=%d\ne_verified_products=%d\ne_verified_all=%d\ne_links=%d\n", contains, may_contain, labeled, verified, verified_products, verified_all, links
    }' curated/products.jsonl
  echo "e_attributes=$(grep -o '"id"[[:space:]]*:' raw/attribute-dictionary.json | wc -l | tr -d ' ')"
  echo "e_categories=$(base64 -d <<<"$HOME_CATEGORIES_GZ" | gzip -d | grep -oE '"homeCategoryId"[[:space:]]*:[[:space:]]*"[^"]*"' | sort -u | wc -l | tr -d ' ')"
}
COUNTS=$(count_source)
EXPECTED=()
while read -r pair; do EXPECTED+=(-v "$pair"); done <<<"$COUNTS"

case "$ACTION" in
  load)
    echo "상품을 넣고 있어요. 몇 분 동안 로그가 없을 수 있어요"
    run_psql -f <(printf '%s\n' "$LOAD_SQL")
    echo "적재 완료: 배치 $BATCH_ID"
    ;;
  undo)
    run_psql -f <(printf '%s\n' "$UNDO_SQL")
    echo "되돌리기 완료: 배치 $BATCH_ID"
    exit 0
    ;;
esac

# 5) 대조표와 대조용 JSON
VERIFIED_ALL=$(sed -n 's/^e_verified_all=//p' <<<"$COUNTS")
echo "파일에서 VERIFIED인 상품: ${VERIFIED_ALL}개 (데이터의 validation-report.json에 있는 verified_true와 같아야 해요)"
echo "그중 알레르기 표시가 없어 DB에 확인 상태를 남길 수 없는 상품: $((VERIFIED_ALL - $(sed -n 's/^e_verified_products=//p' <<<"$COUNTS")))개"
RESULT=$(run_psql "${EXPECTED[@]}" -f <(printf '%s\n' "$CHECK_SQL"))
echo "$RESULT"
if grep -q '다름' <<<"$RESULT"; then
  fail "건수가 예상과 다른 항목이 있어요. 넣은 데이터는 DB에 그대로 있어요"
fi
echo "완료: 대조표가 모두 일치해요"
