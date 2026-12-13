#!/usr/bin/env bash
# 배포로 옛 색이 내려가는 순간 상품 일일 기록이 돌고 있으면 어떻게 되나 — 내려갈 때 멈추라고 표시하기(stop-on-shutdown) 켬/끔 비교.
#   1. 서버 a·b 에 v1 을 띄우고, 상품을 넣고, 기록이 청크마다 CHUNK_SECONDS 초 걸리게 한다 (오래 도는 배치 흉내)
#   2. 일일 기록이 한 번 깨어나 돌기 시작하면 바로 v2 를 블루그린 배포한다 → 기록하던 옛 색이 SIGTERM 을 받는다
#   3. 그 날짜 기록이 끝까지 끝날 때까지 기다리고, 옛 실행이 어떻게 남았는지·새 서버가 언제 이어 갔는지·중복이 없는지 센다
# 일일 기록은 한 번만 깨어나게 둔다. 그 뒤 이어 가기는 감시 주기(1분)만 맡는다 (운영에서 하루 한 번 도는 것과 같게)
#
#   ./deploy/local-ha/rehearse-shutdown.sh on     결과: deploy/local-ha/state/shutdown-on.txt
#   ./deploy/local-ha/rehearse-shutdown.sh off
set -euo pipefail

MODE=${1:?on 또는 off}
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
HA="$ROOT/deploy/local-ha"
STATE="$HA/state"
BG="$ROOT/deploy/bluegreen.sh"
LISTINGS=${LISTINGS:-30000}          # 청크 30개
CHUNK_SECONDS=${CHUNK_SECONDS:-10}   # 청크 30개 × 10초 = 5분짜리 배치. 스케줄 종료 대기(60초)보다 훨씬 길다
export DEPLOY_TARGET=local
export STOP_ON_SHUTDOWN=$([ "$MODE" = on ] && echo true || echo false)
psql() { docker exec oneul-ha-db psql -U oneulmwohae -d oneulmwohae -At -F '|' -c "$1"; }
log() { printf '[%s] %s\n' "$(date +%H:%M:%S)" "$*"; }
OUT="$STATE/shutdown-$MODE.txt"

log "정리"
for s in a b; do for c in blue green; do docker rm -f "oneul-ha-$s-$c" >/dev/null 2>&1 || true; done; done
docker compose -f "$HA/compose.yaml" down -v >/dev/null 2>&1 || true
rm -rf "$STATE" "$HA/lb/Caddyfile" "$HA/lb/active"
mkdir -p "$STATE"

(source "$HA/target.sh"; SERVERS=(a b); target_init)
docker compose -f "$HA/compose.yaml" up -d --wait

# 일일 기록이 깨어나는 시각: 지금부터 5분 뒤 한 번 (v1 이 뜨고 상품을 넣을 시간)
FIRE_M=$(TZ=Asia/Seoul date -v+5M +%-M); FIRE_H=$(TZ=Asia/Seoul date -v+5M +%-H)
export DAILY_CRON="30 $FIRE_M $FIRE_H * * *"
TODAY=$(TZ=Asia/Seoul date -v+5M +%F)
log "stop-on-shutdown=$STOP_ON_SHUTDOWN, 일일 기록은 한국 시간 $FIRE_H:$FIRE_M:30 에 한 번 깨어난다"

"$BG" deploy v1
OLD=$(cat "$HA/lb/active")   # v1 이 뜬 색. v2 배포 때 이 색이 내려간다
NEW=$([ "$OLD" = blue ] && echo green || echo blue)

psql "INSERT INTO listing (source, external_id, title, url, category, price, status, content_hash, first_seen_at, last_seen_at, updated_at)
      SELECT 'FRIP', 'R' || g, '상품 ' || g, 'https://example.com/r/' || g, 'TICKET', 10000, 'ACTIVE', md5(g::text), now(), now(), now()
        FROM generate_series(1, $LISTINGS) g" >/dev/null
psql "CREATE FUNCTION slow_chunk() RETURNS trigger AS \$\$ BEGIN PERFORM pg_sleep($CHUNK_SECONDS); RETURN NULL; END \$\$ LANGUAGE plpgsql" >/dev/null
psql "CREATE TRIGGER slow_chunk BEFORE INSERT ON listing_daily FOR EACH STATEMENT EXECUTE FUNCTION slow_chunk()" >/dev/null
log "상품 $LISTINGS 건, 청크마다 ${CHUNK_SECONDS}초"

log "일일 기록이 돌기 시작하길 기다린다"
for _ in $(seq 1 120); do
  [ -n "$(psql "SELECT 1 FROM batch_job_execution WHERE status = 'STARTED' LIMIT 1")" ] && break
  sleep 3
done
FIRST=$(psql "SELECT min(job_execution_id) FROM batch_job_execution")
[ -n "$FIRST" ] || { log "일일 기록이 시작되지 않았다"; exit 1; }
log "실행 #$FIRST 시작. 바로 v2 를 블루그린 배포한다"
"$BG" deploy v2

log "그 날짜 기록이 끝날 때까지 기다린다 (최대 20분)"
for _ in $(seq 1 240); do
  [ -n "$(psql "SELECT 1 FROM batch_job_execution WHERE status = 'COMPLETED'")" ] && break
  sleep 5
done

{
  echo "stop-on-shutdown=$STOP_ON_SHUTDOWN, 상품 $LISTINGS 건, 청크 1000건마다 ${CHUNK_SECONDS}초, 날짜 $TODAY"
  echo "== 실행 기록 (시각은 UTC)"
  psql "SELECT job_execution_id, status, exit_code, start_time, end_time, last_updated FROM batch_job_execution ORDER BY 1"
  echo "== 내려간 $OLD 의 로그"
  for s in a b; do
    docker logs "oneul-ha-$s-$OLD" 2>&1 | grep -E 'Commencing graceful shutdown|내려가는 중|상품 일일 기록 .* 결과|Shutdown completed|Interrupted|interrupted' | sed "s/^/$s-$OLD: /" || true
    echo "$s-$OLD 종료: $(docker inspect -f '{{.State.FinishedAt}} 종료코드 {{.State.ExitCode}}' "oneul-ha-$s-$OLD")"
  done
  echo "== 이어 간 $NEW 의 로그"
  for s in a b; do
    docker logs "oneul-ha-$s-$NEW" 2>&1 | grep -E '상품 일일 기록|실패로 정리|진행을 기록했다' | sed "s/^/$s-$NEW: /" || true
  done
  echo "== 기록: 전체 / 서로 다른 상품 / 판매 중 상품"
  psql "SELECT (SELECT count(*) FROM listing_daily), (SELECT count(DISTINCT listing_id) FROM listing_daily), (SELECT count(*) FROM listing WHERE status = 'ACTIVE')"
  echo "== ERROR 로그 수: $(for c in $(docker ps -a --format '{{.Names}}' | grep '^oneul-ha-[ab]-'); do docker logs "$c" 2>&1; done | grep -c ' ERROR ' || true)"
} | tee "$OUT"
