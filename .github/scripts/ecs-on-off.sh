#!/usr/bin/env bash
# ECS 태스크 켜기 · 끄기. morning-up.yml과 night-down.yml이 부른다.
#   up          : (예비. 먼저 켜는 것은 EventBridge 08:45~08:55) 운영일이면 RDS · NAT 확인 → platform → 업무 서비스 → gateway 순서로 1개씩
#   down        : gateway → 나머지 순서로 0개. 날짜를 보지 않고 언제나 끈다
#   relay-night : cron이 부른다. 18:00까지 기다렸다가 main의 night-down.yml을 실행한다
# 테스트: bash .github/scripts/ecs-on-off.test.sh (실제 AWS를 부르지 않음)
set -euo pipefail

export AWS_REGION="${AWS_REGION:-ap-northeast-2}" AWS_PAGER=""

# Terraform(infra/aws/base)이 만드는 이름. ecs.tf의 ecs_services, data.tf, nat.tf와 같아야 한다
CLUSTER=yorijori-dev
RDS_ID=yorijori-postgres
NAT_NAME=yorijori-nat
BUSINESS=(identity-service catalog-service preference-service combination-service order-service community-service)
ALL=(platform "${BUSINESS[@]}" gateway)

# 켜는 날은 Terraform의 operation_periods 한 곳에서만 읽는다 (EventBridge의 RDS · NAT 일정과 같은 목록)
PERIODS_FILE="${PERIODS_FILE:-$(dirname "$0")/../../infra/aws/base/variables.tf}"

# 켜기 제한 시각(한국시간 HHMM). 시작할 때 한 번, 태스크를 늘리기 직전마다 한 번씩 본다.
# 저녁 끄기(night-down 18:00, EventBridge 예비 예약 18:05) 뒤에 늘리면 밤새 남는다.
# 17:50은 18:00보다 10분 앞이다. 마지막에 켠 gateway를 기다리는 시간(최대 6분)과 AWS 응답이 늦는 경우까지 18:00 전에 끝난다
START_BEFORE=1730
SCALE_UP_BEFORE=1750

# 최대 대기 시간(초). 테스트에서 짧게 바꾼다
POLL="${POLL:-15}"
WAIT_POWER="${WAIT_POWER:-1500}"             # RDS는 08:40에 켜지기 시작해 5~10분 걸린다
WAIT_PLATFORM="${WAIT_PLATFORM:-480}"
WAIT_BUSINESS="${WAIT_BUSINESS:-600}"
WAIT_GATEWAY="${WAIT_GATEWAY:-360}"
WAIT_GATEWAY_STOP="${WAIT_GATEWAY_STOP:-120}" # 연결 정리 30초 + 종료 30초
WAIT_ALL_STOP="${WAIT_ALL_STOP:-240}"         # 둘을 더해도 18:10(RDS · NAT 정지) 전에 끝난다

kst() { TZ=KST-9 date "$@"; }
die() { echo "::error::$*"; exit 1; }

# 오늘이 운영일이면 0, 아니면 1. 목록을 읽지 못하면 휴일로 넘기지 않고 실패한다
is_operation_day() {
  local block periods today start end
  block=$(awk '/^variable "operation_periods"/ { f = 1 } f && /^}/ { exit } f && !/^[[:space:]]*#/' "${PERIODS_FILE}") \
    || die "${PERIODS_FILE}을 읽지 못했습니다."
  periods=$(sed -nE 's/^[[:space:]]*\{[[:space:]]*start[[:space:]]*=[[:space:]]*"([0-9]{4}-[0-9]{2}-[0-9]{2})",[[:space:]]*end[[:space:]]*=[[:space:]]*"([0-9]{4}-[0-9]{2}-[0-9]{2})"[[:space:]]*\},?[[:space:]]*$/\1 \2/p' <<<"${block}")
  # 모양이 바뀌어 일부만 읽히면 운영일을 휴일로 잘못 볼 수 있다
  if [ -z "${periods}" ] || [ "$(wc -l <<<"${periods}")" -ne "$(grep -oE 'start[[:space:]]*=[[:space:]]*"' <<<"${block}" | wc -l)" ]; then
    die "operation_periods를 읽지 못했습니다. infra/aws/base/variables.tf에서 한 줄에 { start = \"날짜\", end = \"날짜\" } 하나씩인지 확인하세요."
  fi

  [ "$(kst +%u)" -le 5 ] || return 1
  today=$(kst +%Y%m%d)
  while read -r start end; do
    if [ "${today}" -ge "${start//-/}" ] && [ "${today}" -le "${end//-/}" ]; then return 0; fi
  done <<<"${periods}"
  return 1
}

wait_power() {
  local deadline=$((SECONDS + WAIT_POWER)) rds nat
  while :; do
    rds=$(aws rds describe-db-instances --db-instance-identifier "${RDS_ID}" --output json) \
      || die "RDS ${RDS_ID}를 조회하지 못했습니다. 이름과 역할 권한을 확인하세요."
    rds=$(jq -r '.DBInstances[0].DBInstanceStatus' <<<"${rds}")
    nat=$(aws ec2 describe-instances --output json --filters "Name=tag:Name,Values=${NAT_NAME}" \
      "Name=instance-state-name,Values=pending,running,stopping,stopped") \
      || die "NAT 인스턴스를 조회하지 못했습니다. 역할 권한을 확인하세요."
    nat=$(jq -r '[.Reservations[].Instances[].State.Name] | join(",")' <<<"${nat}")
    [ -n "${nat}" ] || die "이름이 ${NAT_NAME}인 인스턴스가 없습니다. infra/aws/base/nat.tf와 비교하세요."
    echo "$(kst +%T) RDS=${rds} NAT=${nat}"
    if [ "${rds}" = available ] && [ "${nat}" = running ]; then return 0; fi
    [ "${SECONDS}" -lt "${deadline}" ] \
      || die "RDS(${rds})나 NAT(${nat})가 켜지지 않아 태스크를 늘리지 않았습니다. EventBridge 08:40 일정을 확인하세요."
    sleep "${POLL}"
  done
}

describe_services() {
  services=$(aws ecs describe-services --cluster "${CLUSTER}" --services "${ALL[@]}" --output json)
}

# 켜기 마감이 지났으면 켜져 있는 서비스를 알려 주고 끝낸다. $1 = 켜려던 서비스
check_deadline() {
  local on
  [ "$(kst +%H%M)" -ge "${SCALE_UP_BEFORE}" ] || return 0
  if ! describe_services; then
    on="켜져 있는 서비스를 조회하지 못했으니 ECS 콘솔에서 확인하세요."
  else
    on=$(jq -r '[.services[] | select(.desiredCount > 0) | .serviceName] | join(" ")' <<<"${services}")
    if [ -z "${on}" ]; then
      on="켜져 있는 서비스는 없습니다."
    else
      on="켜져 있는 서비스: ${on}. 18:00 night-down이나 18:05 EventBridge 예비 예약이 끕니다. 지금 끄거나 18:05 뒤에도 켜져 있으면 night-down을 직접 실행하세요."
    fi
  fi
  die "켜기 마감 ${SCALE_UP_BEFORE:0:2}:${SCALE_UP_BEFORE:2}이 지나(지금 $(kst +%H:%M)) $1부터 켜지 않고 멈춥니다. ${on}"
}

# 0개인 서비스만 1개로 늘린다. 이미 켜져 있으면 그대로 둔다
scale_up() {
  local svc
  for svc in "$@"; do
    if jq -e --arg S "${svc}" 'any(.services[]; .serviceName == $S and .desiredCount > 0)' <<<"${services}" >/dev/null; then
      echo "${svc}: 이미 켜져 있음"
    else
      check_deadline "${svc}"
      aws ecs update-service --cluster "${CLUSTER}" --service "${svc}" --desired-count 1 >/dev/null \
        || die "${svc}를 1개로 늘리지 못했습니다."
      echo "${svc}: 0 → 1"
    fi
  done
}

# 태스크가 HEALTHY가 될 때까지 기다린다. RUNNING만 보면 앱이 뜨기 전에 다음 단계로 넘어간다
# 시간이 지나면 1을 돌려주고, 남은 서비스 이름을 pending에 둔다
wait_healthy() {
  local deadline=$((SECONDS + $1)) svc arns tasks
  shift
  while :; do
    arns=$(aws ecs list-tasks --cluster "${CLUSTER}" --output json) || die "태스크 목록을 조회하지 못했습니다."
    tasks='{"tasks":[]}'
    if [ "$(jq '.taskArns | length' <<<"${arns}")" -gt 0 ]; then
      # shellcheck disable=SC2046
      tasks=$(aws ecs describe-tasks --cluster "${CLUSTER}" --tasks $(jq -r '.taskArns[]' <<<"${arns}") --output json) \
        || die "태스크 상태를 조회하지 못했습니다."
    fi
    pending=""
    for svc in "$@"; do
      jq -e --arg G "service:${svc}" 'any(.tasks[]; .group == $G and .lastStatus == "RUNNING" and .healthStatus == "HEALTHY")' \
        <<<"${tasks}" >/dev/null || pending="${pending} ${svc}"
    done
    if [ -z "${pending}" ]; then
      echo "$(kst +%T) 준비됨: $*"
      return 0
    fi
    echo "$(kst +%T) 기다리는 중:${pending}"
    [ "${SECONDS}" -lt "${deadline}" ] || return 1
    sleep "${POLL}"
  done
}

up() {
  if ! is_operation_day; then
    echo "::notice::오늘($(kst +%F))은 운영일이 아니라서 켜지 않습니다 (infra/aws/base/variables.tf의 operation_periods)."
    return 0
  fi
  # cron이 아주 늦게 돌면 저녁 끄기보다 뒤에 켜질 수 있다
  [ "$(kst +%H%M)" -lt "${START_BEFORE}" ] || die "${START_BEFORE:0:2}:${START_BEFORE:2}이 지나 켜지 않습니다. 저녁 끄기 뒤에 태스크가 남을 수 있습니다."

  # 하나라도 없으면 아무것도 바꾸기 전에 멈춘다
  local svc failed=""
  describe_services || die "ECS 서비스를 조회하지 못했습니다. 클러스터 이름(${CLUSTER})과 역할 권한을 확인하세요."
  for svc in "${ALL[@]}"; do
    jq -e --arg S "${svc}" 'any(.services[]; .serviceName == $S and .status == "ACTIVE")' <<<"${services}" >/dev/null \
      || die "ECS 서비스 ${svc}가 클러스터 ${CLUSTER}에 없습니다. infra/aws/base/ecs.tf의 이름과 비교하세요."
  done

  wait_power

  scale_up platform
  wait_healthy "${WAIT_PLATFORM}" platform \
    || die "platform이 준비되지 않아 나머지를 켜지 않았습니다. ECS 콘솔에서 이벤트와 로그를 확인하세요."

  # 업무 서비스 하나가 못 떠도 나머지는 쓸 수 있게 gateway까지 켜고, 실행은 실패로 끝낸다
  scale_up "${BUSINESS[@]}"
  wait_healthy "${WAIT_BUSINESS}" "${BUSINESS[@]}" || failed="${pending}"
  scale_up gateway
  wait_healthy "${WAIT_GATEWAY}" gateway || failed="${failed}${pending}"
  [ -z "${failed}" ] || die "시간 안에 준비되지 않은 서비스:${failed}. 태스크는 켜진 채로 두었습니다."
  echo "모두 켜졌습니다."
}

down() {
  local svc failed="" deadline left arns
  # 실패해도 나머지는 계속 끈다. 이미 0개인 서비스에 0을 보내도 바뀌는 것은 없다
  scale_down() {
    if aws ecs update-service --cluster "${CLUSTER}" --service "$1" --desired-count 0 >/dev/null; then
      echo "$1: 0개로 줄임"
    else
      echo "::error::$1를 0개로 줄이지 못했습니다."
      failed="${failed} $1"
    fi
  }

  # 새 요청부터 막고, 처리 중인 요청이 끝날 시간을 준다
  scale_down gateway
  deadline=$((SECONDS + WAIT_GATEWAY_STOP))
  while describe_services \
    && jq -e 'any(.services[]; .serviceName == "gateway" and .runningCount + .pendingCount > 0)' <<<"${services}" >/dev/null \
    && [ "${SECONDS}" -lt "${deadline}" ]; do
    sleep "${POLL}"
  done

  for svc in "${ALL[@]}"; do
    [ "${svc}" = gateway ] || scale_down "${svc}"
  done

  # 이 목록에 없는 서비스나 따로 실행한 태스크까지, 클러스터에 남은 것이 없어야 한다
  deadline=$((SECONDS + WAIT_ALL_STOP))
  while :; do
    describe_services || die "ECS 서비스를 조회하지 못해 다 꺼졌는지 모릅니다. ECS 콘솔에서 확인하세요."
    arns=$(aws ecs list-tasks --cluster "${CLUSTER}" --output json) \
      || die "태스크 목록을 조회하지 못해 다 꺼졌는지 모릅니다. ECS 콘솔에서 확인하세요."
    left=$(jq -r '[.services[] | select(.runningCount + .pendingCount > 0) | .serviceName] | join(" ")' <<<"${services}")
    arns=$(jq '.taskArns | length' <<<"${arns}")
    if [ -z "${left}" ] && [ "${arns}" -eq 0 ]; then break; fi
    echo "$(kst +%T) 끄는 중: ${left:-(목록 밖 태스크)} / 실행 중인 태스크 ${arns}개"
    [ "${SECONDS}" -lt "${deadline}" ] \
      || die "아직 태스크가 남아 있어 요금이 나갑니다: ${left:-목록 밖 태스크} (실행 중 ${arns}개). ECS 콘솔에서 확인하세요."
    sleep "${POLL}"
  done
  [ -z "${failed}" ] || die "실행 중인 태스크는 없지만 0개로 바꾸지 못한 서비스가 있습니다:${failed}"
  echo "실행 중인 태스크가 없습니다."
}

relay_night() {
  local now
  now=$((10#$(kst +%H) * 3600 + 10#$(kst +%M) * 60 + 10#$(kst +%S)))
  # 전날 저녁 예약이 다음 날까지 밀려 수업 중에 끄는 일을 막는다
  if [ "${now}" -ge $((8 * 3600 + 1800)) ] && [ "${now}" -lt $((17 * 3600 + 1800)) ]; then
    echo "::warning::낮($(kst +%H:%M))에 늦게 도착한 저녁 예약이라 끄지 않습니다."
    return 0
  fi
  if [ "${now}" -ge $((17 * 3600 + 1800)) ] && [ "${now}" -lt $((18 * 3600)) ]; then
    echo "18:00까지 $((18 * 3600 - now))초 기다립니다."
    sleep $((18 * 3600 - now))
  fi
  gh workflow run night-down.yml --ref main
}

case "${1:-}" in
  up) up ;;
  down) down ;;
  relay-night) relay_night ;;
  *) die "사용법: $0 up | down | relay-night" ;;
esac
