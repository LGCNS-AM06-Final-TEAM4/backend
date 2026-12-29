#!/bin/bash
# 서비스별 스키마 6개와 DB 계정 <스키마>_svc 를 만든다.
# - 각 계정은 자기 스키마의 주인이다. 다른 스키마에는 USAGE 권한이 없어서 읽지도 쓰지도 못한다.
# - public 스키마는 아무도 쓰지 않는다.
# - 피드 검색 색인용 확장 pg_trgm은 community 스키마에 둔다. AWS(infra/aws/base/db_init.sh)와 같다.
# - 비밀번호는 환경변수 <스키마>_DB_PASSWORD 에서 읽는다. 비어 있으면 바로 멈춘다.
#   psql의 \getenv로 읽어서 명령줄 · 로그에 비밀번호가 찍히지 않게 한다.
# postgres 이미지는 데이터 볼륨이 비어 있을 때(처음 띄울 때, down -v 뒤)만 이 스크립트를 한 번 실행한다.
set -euo pipefail

SCHEMAS=(identity catalog preference combination orders community)

# 1) 비밀번호가 다 있는지 먼저 확인 (하나라도 없으면 아무것도 만들지 않음)
for schema in "${SCHEMAS[@]}"; do
    var="${schema^^}_DB_PASSWORD"
    if [ -z "${!var:-}" ]; then
        echo "환경변수 ${var} 가 비어 있어요 (.env 확인)" >&2
        exit 1
    fi
done

# 2) SQL을 만들어 psql 한 번에 흘려보낸다
{
    # 아무나(PUBLIC) DB에 접속하거나 public 스키마를 쓰지 못하게 막는다
    echo "REVOKE ALL ON DATABASE \"${POSTGRES_DB}\" FROM PUBLIC;"
    echo "REVOKE ALL ON SCHEMA public FROM PUBLIC;"
    for schema in "${SCHEMAS[@]}"; do
        role="${schema}_svc"
        var="${schema^^}_DB_PASSWORD"
        cat <<SQL
\\getenv pw ${var}
CREATE ROLE ${role} LOGIN PASSWORD :'pw';
CREATE SCHEMA ${schema} AUTHORIZATION ${role};
GRANT CONNECT ON DATABASE "${POSTGRES_DB}" TO ${role};
ALTER ROLE ${role} SET search_path = ${schema};
SQL
    done
    echo '\unset pw'
    echo "CREATE EXTENSION IF NOT EXISTS pg_trgm WITH SCHEMA community;"
} | psql -v ON_ERROR_STOP=1 --quiet --username "${POSTGRES_USER}" --dbname "${POSTGRES_DB}"

echo "스키마 ${#SCHEMAS[@]}개와 서비스 계정을 만들었어요: ${SCHEMAS[*]}"
