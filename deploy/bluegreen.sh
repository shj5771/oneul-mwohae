#!/usr/bin/env bash
# 블루그린 배포. 서버 2대(a, b)에 색 두 벌(blue 8081, green 8082) 자리가 있고, 로드밸런서는 한 색으로만 보낸다.
#
#   1. 지금 트래픽을 받는 색(live)을 확인하고, 새 버전은 다른 색(next)에 띄운다 — 두 서버 모두
#   2. next 가 두 서버에서 모두 건강해질 때까지 기다린다. 안 되면 next 를 내리고 끝낸다 (트래픽은 한 번도 안 옮겨졌다)
#   3. 헤더로 next 만 골라 실제 API 를 한 번 불러 본다 (전환 전 시험)
#   4. 로드밸런서가 보내는 곳을 next 로 한 번에 바꾼다
#   5. live 로 가던 요청이 끝나길 기다렸다가(DRAIN_SECONDS) live 를 멈춘다. 지우지 않고 멈춰 둬서 rollback 이 바로 된다
#
#   ./deploy/bluegreen.sh deploy [태그]   새 버전 배포 (태그 기본값: 현재 커밋)
#   ./deploy/bluegreen.sh rollback        직전 색으로 되돌리기
#   ./deploy/bluegreen.sh status
#
# 대상: DEPLOY_TARGET=aws(기본, deploy/aws) | local(deploy/local-ha, 내 컴퓨터에서 리허설)
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
TARGET="${DEPLOY_TARGET:-aws}"
SERVERS=(a b)
HEALTH_TIMEOUT="${HEALTH_TIMEOUT:-300}"
DRAIN_SECONDS="${DRAIN_SECONDS:-35}"   # 로드밸런서의 deregistration_delay(30초)보다 길게

log() { printf '[%s] %s\n' "$(date +%H:%M:%S)" "$*"; }
other() { [ "$1" = blue ] && echo green || echo blue; }
port_of() { [ "$1" = blue ] && echo 8081 || echo 8082; }

# 대상별로 아래 함수를 정의한다:
#   target_init, build_image <이미지>, ship_image <서버> <이미지>, start_color <서버> <색> <이미지>,
#   restart_color <서버> <색>, stop_color <서버> <색>, color_healthy <색>, active_color, switch_to <색>, smoke_test <색>
case "$TARGET" in
  aws)   source "$ROOT/deploy/aws/target.sh" ;;
  local) source "$ROOT/deploy/local-ha/target.sh" ;;
  *) echo "DEPLOY_TARGET 은 aws 또는 local" >&2; exit 2 ;;
esac

wait_healthy() {
  local color=$1 waited=0
  until color_healthy "$color"; do
    if [ "$waited" -ge "$HEALTH_TIMEOUT" ]; then return 1; fi
    sleep 5; waited=$((waited + 5))
  done
  log "$color: 서버 ${#SERVERS[@]}대 모두 건강함 (${waited}초)"
}

cmd_deploy() {
  local tag="${1:-$(git -C "$ROOT" rev-parse --short HEAD)}"
  local image="oneulmwohae-app:$tag"
  target_init
  local live next
  live=$(active_color); next=$(other "$live")
  log "지금 트래픽: $live → 새 버전($image)을 $next 에 띄운다"

  build_image "$image"
  for s in "${SERVERS[@]}"; do
    ship_image "$s" "$image"
    start_color "$s" "$next" "$image"
  done

  if ! wait_healthy "$next"; then
    log "$next 가 ${HEALTH_TIMEOUT}초 안에 건강해지지 않았다. 트래픽은 그대로 $live. $next 를 멈춘다"
    for s in "${SERVERS[@]}"; do stop_color "$s" "$next"; done
    exit 1
  fi
  if ! smoke_test "$next"; then
    log "$next 시험 호출 실패. 트래픽은 그대로 $live. $next 를 멈춘다"
    for s in "${SERVERS[@]}"; do stop_color "$s" "$next"; done
    exit 1
  fi

  switch_to "$next"
  log "트래픽 → $next. $live 로 가던 요청이 끝나길 ${DRAIN_SECONDS}초 기다린다"
  sleep "$DRAIN_SECONDS"
  for s in "${SERVERS[@]}"; do stop_color "$s" "$live"; done
  log "완료: $next 가 트래픽을 받는다. 되돌리려면 rollback"
}

cmd_rollback() {
  target_init
  local live prev
  live=$(active_color); prev=$(other "$live")
  log "되돌리기: 멈춰 둔 $prev 를 다시 켠다"
  for s in "${SERVERS[@]}"; do restart_color "$s" "$prev"; done
  wait_healthy "$prev" || { log "$prev 가 건강해지지 않아 되돌리지 못했다. 트래픽은 그대로 $live"; exit 1; }
  switch_to "$prev"
  sleep "$DRAIN_SECONDS"
  for s in "${SERVERS[@]}"; do stop_color "$s" "$live"; done
  log "완료: $prev 가 트래픽을 받는다"
}

cmd_status() {
  target_init
  local live; live=$(active_color)
  log "트래픽을 받는 색: $live"
  for c in blue green; do
    if color_healthy "$c"; then log "$c: 두 서버 모두 건강함"; else log "$c: 건강하지 않거나 멈춰 있음"; fi
  done
}

case "${1:-}" in
  deploy)   shift; cmd_deploy "$@" ;;
  rollback) cmd_rollback ;;
  status)   cmd_status ;;
  *) sed -n '2,18p' "$0"; exit 2 ;;
esac
