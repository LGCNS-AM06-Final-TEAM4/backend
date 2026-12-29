# RDS 안에 서비스별 스키마 6개와 DB 계정 <스키마>_svc를 만든다. ECS 1회성 작업(db_init.tf)이 bash -c로 실행한다.
# 피드 검색 색인용 확장 pg_bigm도 community 스키마에 설치한다.
# 결과는 로컬(infra/local/db/init/01-schemas.sh)과 같다. 스키마 목록 · 권한 · 확장을 바꾸면 두 파일을 함께 고친다.
#
# 로컬과 다른 점
# - 다시 실행해도 된다. 이미 있으면 비밀번호만 금고 값으로 맞춘다.
# - RDS 관리자는 superuser가 아니라서, 새 계정을 주인으로 스키마를 만들려면 그 계정을 SET 할 권한을 먼저 받아야 한다.
# - 비밀번호는 \password로 바꾼다. SQL에 평문을 쓰면 오류가 났을 때 RDS 로그에 남을 수 있는데, \password는 암호화한 값만 보낸다.
#
# 환경변수: PGHOST · PGUSER · PGDATABASE · PGSSLMODE, 금고에서 PGPASSWORD(관리자) · <스키마>_DB_PASSWORD
set -euo pipefail

SCHEMAS=(identity catalog preference combination orders community)
export PGCONNECT_TIMEOUT=10
run_psql() { psql -X -w -q -v ON_ERROR_STOP=1 "$@"; }

# 1) 비밀번호가 다 있는지 먼저 확인 (하나라도 없으면 아무것도 바꾸지 않음)
for var in PGPASSWORD "${SCHEMAS[@]/%/_DB_PASSWORD}"; do
  var="${var^^}"
  if [ -z "${!var:-}" ]; then
    echo "환경변수 ${var}가 비어 있어요" >&2
    exit 1
  fi
done

# 2) 계정 · 스키마 · 권한. 한 트랜잭션이라 중간에 실패하면 모두 취소된다
{
  echo "SET client_min_messages = warning;"
  echo "BEGIN;"
  echo "REVOKE ALL ON DATABASE \"${PGDATABASE}\" FROM PUBLIC;"
  echo "REVOKE ALL ON SCHEMA public FROM PUBLIC;"
  for schema in "${SCHEMAS[@]}"; do
    role="${schema}_svc"
    cat <<SQL
SELECT 'CREATE ROLE ${role} LOGIN' WHERE NOT EXISTS (SELECT FROM pg_roles WHERE rolname = '${role}') \\gexec
GRANT ${role} TO CURRENT_USER WITH INHERIT FALSE, SET TRUE;
SELECT 'CREATE SCHEMA ${schema} AUTHORIZATION ${role}' WHERE NOT EXISTS (SELECT FROM pg_namespace WHERE nspname = '${schema}') \\gexec
GRANT CONNECT ON DATABASE "${PGDATABASE}" TO ${role};
ALTER ROLE ${role} SET search_path = ${schema};
SQL
  done
  echo "COMMIT;"
} | run_psql

# 3) 비밀번호를 금고 값으로 맞춘다. 값은 표준 입력으로만 넘긴다 (새 비밀번호 · 확인, 두 번)
for schema in "${SCHEMAS[@]}"; do
  var="${schema^^}_DB_PASSWORD"
  printf '%s\n%s\n' "${!var}" "${!var}" | run_psql -c "\\password ${schema}_svc" 2>&1 | sed '/^Enter/d'
done

# 4) 서비스와 똑같이 자기 계정 · 비밀번호로 접속해 확인한다.
#    REVOKE는 권한이 모자라면 오류가 아니라 경고만 내고, 이미 있던 스키마는 주인이 다를 수 있어서 결과를 직접 본다
for schema in "${SCHEMAS[@]}"; do
  var="${schema^^}_DB_PASSWORD"
  PGPASSWORD="${!var}" PGUSER="${schema}_svc" run_psql <<SQL
DO \$\$
BEGIN
  IF current_schema() IS DISTINCT FROM '${schema}'
     OR (SELECT nspowner::regrole::text FROM pg_namespace WHERE nspname = '${schema}') <> current_user THEN
    RAISE EXCEPTION '${schema}: 스키마 주인 또는 search_path가 달라요';
  END IF;
  IF EXISTS (SELECT FROM pg_roles WHERE rolname = current_user AND (rolsuper OR rolcreaterole OR rolcreatedb OR rolreplication OR rolbypassrls))
     OR EXISTS (SELECT FROM pg_auth_members WHERE member = current_user::regrole)
     OR has_database_privilege(current_database(), 'CREATE') OR has_database_privilege(current_database(), 'TEMP') THEN
    RAISE EXCEPTION '${schema}: 계정 권한이 필요한 것보다 넓어요';
  END IF;
  IF EXISTS (SELECT FROM pg_namespace WHERE nspname IN ('public', 'identity', 'catalog', 'preference', 'combination', 'orders', 'community')
             AND nspname <> '${schema}' AND (has_schema_privilege(oid, 'USAGE') OR has_schema_privilege(oid, 'CREATE'))) THEN
    RAISE EXCEPTION '${schema}: 다른 스키마를 쓸 수 있어요';
  END IF;
END
\$\$;
SQL
  echo "확인: ${schema} (${schema}_svc)"
done

echo "완료: 스키마 ${#SCHEMAS[@]}개와 서비스 계정이 준비됐어요"

# 5) 피드 검색용 pg_bigm. 위와 트랜잭션을 나눠서, 여기서 실패해도 계정과 권한은 그대로 쓸 수 있다
bigm_failed() {
  echo "실패: pg_bigm을 준비하지 못했어요. $1 스키마와 서비스 계정은 준비됐어요." >&2
  exit 1
}

preload=$(run_psql -At -c "SHOW shared_preload_libraries") || bigm_failed "shared_preload_libraries를 읽지 못했어요."
if [[ ",${preload// /}," != *,pg_bigm,* ]]; then
  bigm_failed "RDS가 pg_bigm을 아직 불러오지 않았어요(지금 값: ${preload}). 파라미터 그룹을 붙였는지 보고 RDS를 재시작한 뒤 다시 실행하세요."
fi

# 서비스 계정은 확장을 설치할 수 없어 관리자가 설치한다.
# search_path가 자기 스키마뿐이라 community 스키마에 두어야 community_svc가 gin_bigm_ops를 바로 쓴다
run_psql -c "SET client_min_messages = warning" -c "CREATE EXTENSION IF NOT EXISTS pg_bigm WITH SCHEMA community" \
  || bigm_failed "설치 중 오류가 났어요. 위의 오류를 확인하세요."

# community_svc가 색인을 만들 수 있고 두 글자 검색이 그 색인을 쓰는지 본다. 시험 테이블은 ROLLBACK으로 남지 않는다
PGPASSWORD="${COMMUNITY_DB_PASSWORD}" PGUSER=community_svc run_psql <<'SQL' || bigm_failed "설치는 됐지만 확인에서 실패했어요. 위의 오류를 확인하세요."
BEGIN;
CREATE TABLE pg_bigm_check (v text);
CREATE INDEX ON pg_bigm_check USING gin (v gin_bigm_ops);
INSERT INTO pg_bigm_check VALUES ('참치김밥 도시락'), ('라면');
SET LOCAL enable_seqscan = off;
DO $$
DECLARE
  line text;
  plan text := '';
BEGIN
  FOR line IN EXECUTE $q$EXPLAIN SELECT * FROM pg_bigm_check WHERE v LIKE '%김밥%'$q$ LOOP
    plan := plan || line || E'\n';
  END LOOP;
  IF plan NOT LIKE '%Index Cond%' OR (SELECT count(*) FROM pg_bigm_check WHERE v LIKE '%김밥%') <> 1 THEN
    RAISE EXCEPTION '두 글자 검색이 pg_bigm 색인을 쓰지 못해요: %', plan;
  END IF;
END
$$;
ROLLBACK;
SQL

echo "완료: pg_bigm이 준비됐어요 (community_svc로 두 글자 검색 확인)"
