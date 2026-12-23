#!/usr/bin/env bash
# ecs-on-off.sh 테스트. 가짜 aws · gh · date · sleep만 쓰고 실제 AWS와 GitHub은 부르지 않는다.
# 실행: bash .github/scripts/ecs-on-off.test.sh (경우마다 폴더가 따로라 4개씩 동시에 돈다)
set -euo pipefail

cd "$(dirname "$0")/../.."
SCRIPT="$PWD/.github/scripts/ecs-on-off.sh"
ECS_TF="$PWD/infra/aws/base/ecs.tf"
ROOT=$(mktemp -d)
trap 'rm -rf "${ROOT}"' EXIT
mkdir "${ROOT}/bin" "${ROOT}/cases"

SERVICES="platform identity-service catalog-service preference-service combination-service order-service community-service gateway"

# ---------- 가짜 명령 ----------
# 상태: $S/desired.<서비스>, $S/age.<서비스>(조회할 때마다 1 증가), 기록: $S/log
cat >"${ROOT}/bin/aws" <<'FAKE'
#!/usr/bin/env bash
set -euo pipefail
cmd="$1 $2"
all="$*"
shift 2
[ "${AWS_REGION}" = ap-northeast-2 ] || { echo "wrong region" >&2; exit 1; }
if [ "${DENY:-}" = "${cmd}" ]; then echo "AccessDeniedException: ${cmd}" >&2; exit 254; fi
if [ "${DENY_LATE:-}" = "${cmd}" ] && grep -qxF -- "${LATE_AFTER}" "$S/log"; then echo "AccessDeniedException: ${cmd}" >&2; exit 254; fi
opt() { local k="$1"; shift; while [ $# -gt 0 ]; do [ "$1" = "$k" ] && { echo "$2"; return; }; shift; done; }
case "${cmd}" in
  ecs\ *) [ "$(opt --cluster "$@")" = yorijori-dev ] || { echo ClusterNotFoundException >&2; exit 254; } ;;
esac
missing() { case " ${MISSING:-} " in *" $1 "*) return 0 ;; esac; return 1; }
started() { [ "$(cat "$S/desired.$1")" -gt 0 ]; }
case "${cmd}" in
  "rds describe-db-instances")
    [ "$(opt --db-instance-identifier "$@")" = yorijori-postgres ] || exit 254
    n=$(($(cat "$S/rds" 2>/dev/null || echo 0) + 1)); echo "$n" >"$S/rds"
    st=starting; [ "$n" -gt "${RDS_POLLS:-0}" ] && { st=available; echo "power ready" >>"$S/log"; }
    echo "{\"DBInstances\":[{\"DBInstanceStatus\":\"$st\"}]}" ;;
  "ec2 describe-instances")
    case "${all}" in *"Name=tag:Name,Values=yorijori-nat"*) ;; *) exit 254 ;; esac
    if [ -n "${NO_NAT:-}" ]; then echo '{"Reservations":[]}'
    else echo "{\"Reservations\":[{\"Instances\":[{\"State\":{\"Name\":\"${NAT_STATE:-running}\"}}]}]}"; fi ;;
  "ecs describe-services")
    out=""
    for f in "$S"/desired.*; do
      s="${f##*.}"; missing "$s" && continue
      case " ${all} " in *" $s "*) ;; *) continue ;; esac
      d=$(cat "$f"); r=$d; [ "${STUCK:-}" = "$s" ] && r=1
      out="${out}${out:+,}{\"serviceName\":\"$s\",\"status\":\"ACTIVE\",\"desiredCount\":$d,\"runningCount\":$r,\"pendingCount\":0}"
    done
    echo "{\"services\":[${out}],\"failures\":[]}" ;;
  "ecs update-service")
    s=$(opt --service "$@"); d=$(opt --desired-count "$@")
    missing "$s" && { echo "ServiceNotFoundException" >&2; exit 254; }
    [ "${DENY_SERVICE:-}" = "$s" ] && { echo "AccessDeniedException" >&2; exit 254; }
    echo "$d" >"$S/desired.$s"; echo "$s=$d" >>"$S/log"; echo '{}' ;;
  "ecs list-tasks")
    arns=""
    for f in "$S"/desired.*; do s="${f##*.}"; started "$s" && arns="${arns}${arns:+,}\"$s\""; done
    [ -n "${EXTRA_TASK:-}" ] && arns="${arns}${arns:+,}\"extra\""
    echo "{\"taskArns\":[${arns}]}" ;;
  "ecs describe-tasks")
    out=""
    for f in "$S"/desired.*; do
      s="${f##*.}"; started "$s" || continue
      n=$(($(cat "$S/age.$s" 2>/dev/null || echo 0) + 1)); echo "$n" >"$S/age.$s"
      h=UNKNOWN
      if [ "$n" -ge 3 ] && [ "${NEVER_HEALTHY:-}" != "$s" ]; then h=HEALTHY; [ "$n" -eq 3 ] && echo "$s healthy" >>"$S/log"; fi
      out="${out}${out:+,}{\"group\":\"service:$s\",\"lastStatus\":\"RUNNING\",\"healthStatus\":\"$h\"}"
    done
    echo "{\"tasks\":[${out}]}" ;;
  *) echo "unexpected: ${cmd}" >&2; exit 252 ;;
esac
FAKE
cat >"${ROOT}/bin/date" <<'FAKE'
#!/usr/bin/env bash
# 기록에 LATE_AFTER 줄이 생긴 뒤로는 시각이 LATE_NOW가 된다 (기다리는 동안 시간이 흐른 것)
if [ -n "${LATE_AFTER:-}" ] && grep -qxF -- "${LATE_AFTER}" "$S/log"; then NOW="${NOW% *} ${LATE_NOW}"; fi
if [ "$(uname)" = Darwin ]; then exec /bin/date -j -f "%Y-%m-%d %H:%M:%S" "${NOW}" "$@"; fi
exec /usr/bin/date -d "${NOW}" "$@"
FAKE
cat >"${ROOT}/bin/sleep" <<'FAKE'
#!/usr/bin/env bash
case "$1" in 0.*) exec /bin/sleep "$1" ;; *) echo "sleep $1" >>"$S/log" ;; esac
FAKE
cat >"${ROOT}/bin/gh" <<'FAKE'
#!/usr/bin/env bash
echo "gh $*" >>"$S/log"
FAKE
chmod +x "${ROOT}"/bin/*

# ---------- 도우미 ----------
# run <종료 코드> <up|down|relay-night> <처음 태스크 수> <시각> [환경변수=값 ...]
run() {
  local want="$1" action="$2" desired="$3" now="$4" s got=0
  shift 4
  for s in ${SERVICES}; do echo "${desired}" >"$S/desired.$s"; done
  : >"$S/log"
  env PATH="${ROOT}/bin:${PATH}" S="$S" NOW="${now}" POLL=0.05 WAIT_POWER=2 WAIT_PLATFORM=2 WAIT_BUSINESS=2 \
    WAIT_GATEWAY=2 WAIT_GATEWAY_STOP=1 WAIT_ALL_STOP=1 "$@" bash "${SCRIPT}" "${action}" >"$S/out" 2>&1 || got=$?
  [ "${got}" -eq "${want}" ] || { echo "종료 코드 ${got}, 기대 ${want}"; return 1; }
}
says() { grep -qF -- "$1" "$S/out" || { echo "출력에 없음: $1"; return 1; }; }
no_change() { ! grep -qE '=[01]$' "$S/log" || { echo "바꾸면 안 되는데 바꿈"; return 1; }; }
counts() { # counts <값> <서비스...>
  local v="$1" s; shift
  for s in "$@"; do [ "$(cat "$S/desired.$s")" = "$v" ] || { echo "$s가 $v개가 아님"; return 1; }; done
}
before() { # 앞 기록이 뒤 기록보다 먼저
  local a b
  a=$(grep -nxF -- "$1" "$S/log" | head -1 | cut -d: -f1); b=$(grep -nxF -- "$2" "$S/log" | head -1 | cut -d: -f1)
  [ -n "$a" ] && [ -n "$b" ] && [ "$a" -lt "$b" ] || { echo "순서가 다름: $1 → $2"; return 1; }
}
ups() { # ups <개수> [기록 줄]: 늘린 횟수. 기록 줄을 주면 그 줄 뒤만 센다
  local n
  if [ $# -gt 1 ]; then n=$(awk -v m="$2" 'f && /=1$/ { n++ } $0 == m { f = 1 } END { print f ? n + 0 : "기준 없음" }' "$S/log")
  else n=$(grep -c '=1$' "$S/log" || true); fi
  [ "$n" = "$1" ] || { echo "늘린 횟수 $n, 기대 $1 (${2:-전체})"; return 1; }
}
WORKDAY="2026-12-28 08:33:00"
LATE_START="2026-12-28 17:29:00"

# ---------- 경우 ----------
case_up_normal() {
  local s
  run 0 up 0 "${WORKDAY}" RDS_POLLS=3 && counts 1 ${SERVICES} && before "power ready" "platform=1" || return 1
  for s in ${SERVICES}; do
    case "$s" in platform | gateway) ;; *) before "platform healthy" "$s=1" && before "$s healthy" "gateway=1" || return 1 ;; esac
  done
}
case_up_already_on() { run 0 up 1 "${WORKDAY}" && no_change && says "모두 켜졌습니다"; }
case_up_holidays() {
  local d
  for d in 2026-12-25 2026-12-27 2026-12-31 2027-01-01 2027-01-02 2027-01-18 2027-01-28; do
    run 0 up 0 "$d 08:33:00" && no_change && says "운영일이 아니라서" || { echo "$d"; return 1; }
  done
}
case_up_workdays() {
  local d
  for d in 2026-12-30 2027-01-04 2027-01-15 2027-01-19 2027-01-27; do
    run 0 up 1 "$d 08:33:00" && says "모두 켜졌습니다" || { echo "$d"; return 1; }
  done
}
case_up_periods_unreadable() {
  sed 's/{ start = "2027-01-02", end = "2027-01-17" }/{ end = "2027-01-17", start = "2027-01-02" }/' infra/aws/base/variables.tf >"$S/v.tf"
  run 1 up 0 "${WORKDAY}" PERIODS_FILE="$S/v.tf" && no_change && says "operation_periods를 읽지 못했습니다" || return 1
  run 1 up 0 "${WORKDAY}" PERIODS_FILE="$S/none.tf" && no_change
}
case_up_too_late() { run 1 up 0 "2026-12-28 17:30:00" && no_change && says "17:30이 지나"; }
# 17:29에 시작해 기다리는 동안 켜기 마감(17:50)이 지난 경우
case_up_late_after_power() {
  run 1 up 0 "${LATE_START}" RDS_POLLS=3 LATE_AFTER="power ready" LATE_NOW=17:50:00 && no_change && ups 0 "power ready" \
    && says "켜기 마감 17:50이 지나(지금 17:50) platform부터" && says "켜져 있는 서비스는 없습니다"
}
case_up_late_after_platform() {
  run 1 up 0 "${LATE_START}" LATE_AFTER="platform healthy" LATE_NOW=17:55:00 && ups 1 && ups 0 "platform healthy" && counts 1 platform \
    && says "켜져 있는 서비스: platform. 18:00 night-down이나 18:05"
}
case_up_late_after_business() {
  local t
  for t in 17:50:00 18:07:00; do
    run 1 up 0 "${LATE_START}" LATE_AFTER="order-service healthy" LATE_NOW="$t" && ups 7 && ups 0 "order-service healthy" && counts 0 gateway \
      && says "gateway부터 켜지 않고" || { echo "$t"; return 1; }
    rm -f "$S"/age.*
  done
}
case_up_late_business_never_healthy() { # 리뷰에서 나온 경우: 업무 서비스가 끝내 준비되지 않고 18:07이 됨
  run 1 up 0 "${LATE_START}" NEVER_HEALTHY=order-service LATE_AFTER="community-service healthy" LATE_NOW=18:07:00 \
    && ups 7 && ups 0 "community-service healthy" && counts 0 gateway && says "gateway부터 켜지 않고"
}
case_up_late_between_business() {
  run 1 up 0 "${LATE_START}" LATE_AFTER="catalog-service=1" LATE_NOW=17:50:00 && ups 3 && ups 0 "catalog-service=1" \
    && counts 1 platform identity-service catalog-service && counts 0 preference-service combination-service order-service community-service gateway \
    && says "preference-service부터 켜지 않고"
}
case_up_just_before_deadline() {
  run 0 up 0 "${LATE_START}" LATE_AFTER="power ready" LATE_NOW=17:49:59 && ups 8 && counts 1 ${SERVICES} && says "모두 켜졌습니다"
}
case_up_late_already_on() { run 0 up 1 "${LATE_START}" LATE_AFTER="power ready" LATE_NOW=17:55:00 && no_change && says "모두 켜졌습니다"; }
case_up_late_describe_denied() { # 이미 켠 것을 조회하지 못해도 더 켜지 않는다
  run 1 up 0 "${LATE_START}" LATE_AFTER="platform healthy" LATE_NOW=17:55:00 DENY_LATE="ecs describe-services" && ups 1 && says "ECS 콘솔에서 확인하세요"
}
case_up_missing_service() { run 1 up 0 "${WORKDAY}" MISSING=order-service && no_change && says "order-service가 클러스터"; }
case_up_denied() {
  local c
  for c in "ecs describe-services" "rds describe-db-instances" "ec2 describe-instances"; do
    run 1 up 0 "${WORKDAY}" DENY="$c" && no_change || { echo "$c"; return 1; }
  done
  run 1 up 0 "${WORKDAY}" DENY="ecs update-service" && counts 0 ${SERVICES}
}
case_up_rds_timeout() { run 1 up 0 "${WORKDAY}" RDS_POLLS=99999 && no_change && says "RDS(starting)"; }
case_up_nat_off() { run 1 up 0 "${WORKDAY}" NAT_STATE=stopped && no_change && says "NAT(stopped)"; }
case_up_nat_missing() { run 1 up 0 "${WORKDAY}" NO_NAT=1 && no_change && says "yorijori-nat인 인스턴스가 없습니다"; }
case_up_platform_timeout() {
  run 1 up 0 "${WORKDAY}" NEVER_HEALTHY=platform && counts 1 platform && counts 0 ${SERVICES#platform } && says "platform이 준비되지 않아"
}
case_up_business_timeout() {
  run 1 up 0 "${WORKDAY}" NEVER_HEALTHY=order-service && counts 1 ${SERVICES} && says "준비되지 않은 서비스: order-service."
}
case_down_normal() {
  local s
  run 0 down 1 "2026-12-28 18:00:00" && counts 0 ${SERVICES} && says "실행 중인 태스크가 없습니다" || return 1
  for s in ${SERVICES}; do [ "$s" = gateway ] || before "gateway=0" "$s=0" || return 1; done
}
case_down_holiday() { run 0 down 1 "2027-01-01 18:00:00" && counts 0 ${SERVICES}; }
case_down_already_off() { run 0 down 0 "2026-12-28 18:20:00" && counts 0 ${SERVICES}; }
case_down_missing_service() {
  run 1 down 1 "2026-12-28 18:00:00" MISSING=order-service STUCK=none && counts 0 platform identity-service community-service gateway \
    && says "order-service를 0개로 줄이지 못했습니다"
}
case_down_one_denied() {
  run 1 down 1 "2026-12-28 18:00:00" DENY_SERVICE=gateway && counts 0 ${SERVICES% gateway} && says "gateway를 0개로 줄이지 못했습니다"
}
case_down_describe_denied() {
  run 1 down 1 "2026-12-28 18:00:00" DENY="ecs describe-services" && counts 0 ${SERVICES} && says "다 꺼졌는지 모릅니다"
}
case_down_stuck() { run 1 down 1 "2026-12-28 18:00:00" STUCK=catalog-service && counts 0 ${SERVICES} && says "요금이 나갑니다: catalog-service"; }
case_down_extra_task() { run 1 down 1 "2026-12-28 18:00:00" EXTRA_TASK=1 && says "목록 밖 태스크"; }
case_relay_night() {
  local go="gh workflow run night-down.yml --ref main"
  run 0 relay-night 1 "2026-12-28 17:35:10" && before "sleep 1490" "$go" || return 1
  for t in 18:20:00 23:59:00 00:10:00 08:29:59; do
    run 0 relay-night 1 "2026-12-28 $t" && grep -qxF "$go" "$S/log" && ! grep -q sleep "$S/log" || { echo "$t"; return 1; }
  done
  for t in 08:30:00 12:00:00 17:29:59; do
    run 0 relay-night 1 "2026-12-28 $t" && ! grep -q . "$S/log" && says "늦게 도착한" || { echo "$t"; return 1; }
  done
}
case_names_match_repo() {
  local ours tf deploy
  ours=$(tr ' ' '\n' <<<"${SERVICES}" | sort)
  tf=$({ awk '/^  ecs_services = merge/,/^  \)/' "${ECS_TF}" | sed -nE 's/^ +"([a-z-]+)" += \{ cpu.*/\1/p'
    sed -nE 's/^  java_business = \[(.*)\]/\1/p' "${ECS_TF}" | tr -d '" ' | tr ',' '\n'; } | sort)
  deploy=$(sed -nE 's/^ +all\) SERVICES="(.*)" ;;/\1/p' .github/workflows/deploy.yml | tr ' ' '\n' | sort)
  [ "${ours}" = "${tf}" ] || { echo "ecs.tf와 다름"; return 1; }
  [ "${ours}" = "${deploy}" ] || { echo "deploy.yml과 다름"; return 1; }
  run 0 up 0 "${WORKDAY}" && [ "$(grep -c '=1$' "$S/log")" -eq "$(wc -w <<<"${SERVICES}")" ] || { echo "스크립트 목록과 다름"; return 1; }
}

# ---------- 실행 ----------
cases=$(declare -F | sed -n 's/^declare -f case_//p')
n=0
for c in ${cases}; do
  (
    S="${ROOT}/cases/$c"; mkdir "$S"
    if msg=$("case_$c" 2>&1); then echo "ok   $c"; else echo "FAIL $c: ${msg}"; sed 's/^/       /' "$S/out" 2>/dev/null || true; fi
  ) >"${ROOT}/cases/$c.result" &
  n=$((n + 1))
  [ $((n % 4)) -ne 0 ] || wait
done
wait
cat "${ROOT}"/cases/*.result
! grep -q '^FAIL' "${ROOT}"/cases/*.result
