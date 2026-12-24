#!/usr/bin/env bash
# infra/local/.env를 처음 한 번 만든다.
# - .env.example을 복사하고, DB · Valkey 비밀번호 8개와 JWT 서명 키, 내부 API 공유 키, 검색 서명 키를 랜덤으로 채운다.
# - 주석 처리된 선택 항목은 그대로 둔다.
# - .env가 이미 있으면 아무것도 바꾸지 않고 실패로 끝난다 (DB는 처음 만들 때의 비밀번호를 기억하므로 덮어쓰지 않는다).
# - 비밀번호 값은 화면에 찍지 않는다. 만든 .env의 권한은 600.
# 어느 폴더에서 실행해도 된다: infra/local/scripts/init-env.sh
set -euo pipefail

script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
local_dir="$(cd "${script_dir}/.." && pwd)"
env_file="${local_dir}/.env"
example_file="${local_dir}/.env.example"

required_keys=(
    POSTGRES_PASSWORD
    IDENTITY_DB_PASSWORD
    CATALOG_DB_PASSWORD
    PREFERENCE_DB_PASSWORD
    COMBINATION_DB_PASSWORD
    ORDERS_DB_PASSWORD
    COMMUNITY_DB_PASSWORD
    REDIS_PASSWORD
    JWT_SECRET
    INTERNAL_API_KEY
    SEARCH_TOKEN_KEY
)

fail() {
    echo "init-env: $*" >&2
    exit 1
}

if [ -e "${env_file}" ]; then
    fail "${env_file} 이(가) 이미 있어서 아무것도 바꾸지 않았어요.
  DB 계정은 처음 만들 때의 비밀번호를 쓰기 때문에 덮어쓰지 않아요.
  새로 만들려면 로컬 데이터를 지운 뒤(docker compose --profile all down -v) .env를 지우고 다시 실행하세요."
fi

command -v openssl >/dev/null 2>&1 \
    || fail "openssl 명령이 없어요. macOS는 기본으로 들어 있고, Ubuntu/Debian은 'sudo apt-get install openssl'로 설치하세요."

[ -f "${example_file}" ] || fail "${example_file} 이(가) 없어요. 레포를 다시 받아 주세요."

# 새로 만드는 파일은 처음부터 나만 읽고 쓸 수 있게 한다
umask 077
tmp_file="$(mktemp "${local_dir}/.env.init.XXXXXX")"
trap 'rm -f "${tmp_file}"' EXIT

filled=0
# 마지막 줄에 줄바꿈이 없어도 읽는다
while IFS= read -r line || [ -n "${line}" ]; do
    out="${line}"
    for key in "${required_keys[@]}"; do
        # 값이 비어 있는 "KEY=" 줄만 채운다 (주석 줄 "# KEY=" 는 건드리지 않음)
        if [ "${line}" = "${key}=" ]; then
            bytes=16
            if [ "${key}" = JWT_SECRET ] || [ "${key}" = INTERNAL_API_KEY ] || [ "${key}" = SEARCH_TOKEN_KEY ]; then
                bytes=32
            fi
            value="$(openssl rand -hex "${bytes}")"
            [ "${#value}" -eq "$((bytes * 2))" ] || fail "openssl이 랜덤 값을 만들지 못했어요."
            out="${key}=${value}"
            filled=$((filled + 1))
            break
        fi
    done
    printf '%s\n' "${out}" >>"${tmp_file}"
done <"${example_file}"

[ "${filled}" -eq "${#required_keys[@]}" ] \
    || fail ".env.example에서 빈 필수 칸을 ${#required_keys[@]}개 중 ${filled}개만 찾았어요. .env.example을 확인해 주세요 (.env는 만들지 않았어요)."

# noclobber: 그 사이에 .env가 생겼다면 덮어쓰지 않고 실패한다
set -o noclobber
cat "${tmp_file}" >"${env_file}" \
    || fail "${env_file} 을(를) 만들지 못했어요 (그 사이에 파일이 생겼다면 그대로 두었어요)."
chmod 600 "${env_file}"

echo "init-env: ${env_file} 을(를) 만들었어요. 필수 값 ${filled}개 채웠어요."
