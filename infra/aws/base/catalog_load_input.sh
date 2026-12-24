# 실행할 때 run-task의 containerOverrides로 넘긴 배치 값 세 개를 확인한다. fetch와 load 컨테이너가 저마다 맨 먼저 실행한다.
# 기본값은 없다. 하나라도 없거나 모양이 틀리면 S3를 읽거나 DB에 접속하기 전에 멈춘다.
set -euo pipefail
fail() { echo "중단: $1" >&2; exit 1; }
check_input() { # 이름, 모양(정규식), 설명
  local LC_ALL=C
  [[ "${!1:-}" =~ $2 ]] || fail "$1 값이 없거나 모양이 틀려요 ($3). containerOverrides로 fetch와 load에 똑같이 넘겨요"
}

# 배치 번호는 S3 경로에 들어간다. /나 ..가 섞여 다른 폴더를 가리키지 않게 막는다
check_input BATCH_ID '^[0-9]{8}T[0-9]{6}Z-[0-9a-f]{8}$' '날짜T시각Z-16진수 8자'
check_input MANIFEST_SHA256 '^[0-9a-f]{64}$' '소문자 16진수 64자'
check_input ATTRIBUTE_DICTIONARY_VERSION '^[A-Za-z0-9][A-Za-z0-9._-]{0,99}$' '영문 · 숫자 · 점 · 밑줄 · 빼기 100자까지'
INPUTS="$BATCH_ID $MANIFEST_SHA256 $ATTRIBUTE_DICTIONARY_VERSION"
