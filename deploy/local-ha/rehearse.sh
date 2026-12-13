#!/usr/bin/env bash
# 고가용성·블루그린 리허설 (내 컴퓨터). 부하를 거는 동안:
#   1. 블루그린 배포 두 번 (green → blue 전환)
#   2. 서버 a 를 강제로 죽임 (SIGKILL, 정전처럼)
# 그리고 요청 실패 수, 스케줄 작업이 회차마다 한 번만 돌았는지, 배치가 날짜마다 한 번만 돌았는지를 센다.
#   ./deploy/local-ha/rehearse.sh      결과: deploy/local-ha/state/
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
HA="$ROOT/deploy/local-ha"
STATE="$HA/state"
BG="$ROOT/deploy/bluegreen.sh"
export DEPLOY_TARGET=local
mark() { echo "$(python3 -c 'import time; print(time.time())') $*" >> "$STATE/phases.txt"; echo "== $*"; }
psql() { docker exec oneul-ha-db psql -U oneulmwohae -d oneulmwohae -At -c "$1"; }

echo "== 정리"
for s in a b; do for c in blue green; do
  docker rm -f "oneul-ha-$s-$c" >/dev/null 2>&1 || true
done; done
docker compose -f "$HA/compose.yaml" down -v >/dev/null 2>&1 || true
rm -rf "$STATE" "$HA/lb/Caddyfile" "$HA/lb/active"
mkdir -p "$STATE"

echo "== 기반(DB, 로드밸런서) 띄우기"
(source "$HA/target.sh"; SERVERS=(a b); target_init)
docker compose -f "$HA/compose.yaml" up -d --wait

echo "== 첫 배포 (v1)"
"$BG" deploy v1

echo "== 부하 시작"
rm -f "$STATE/stop"
python3 "$HA/load.py" "$STATE/requests.csv" "$STATE/stop" &
LOAD_PID=$!
mark "평소 (v1)"
sleep 20

mark "블루그린 배포 v2 (전환·옛 색 멈춤 포함)"
"$BG" deploy v2
mark "배포 뒤 평소 (v2)"
sleep 20

LIVE=$(cat "$HA/lb/active")
mark "서버 a 정전 (oneul-ha-a-$LIVE SIGKILL)"
docker kill "oneul-ha-a-$LIVE" >/dev/null
sleep 30
mark "서버 b 혼자"
sleep 15

touch "$STATE/stop"; wait "$LOAD_PID"

echo
echo "== 요청 결과 (8개 스레드가 쉬지 않고 /api/deals 호출)"
python3 "$HA/summarize.py" "$STATE/requests.csv" "$STATE/phases.txt" | tee "$STATE/summary.txt"

echo
echo "== 스케줄 작업(장소 매칭, 리허설에서는 매분): 회차마다 몇 번 돌았나"
for c in $(docker ps -a --format '{{.Names}}' | grep '^oneul-ha-[ab]-'); do
  docker logs "$c" 2>&1 | grep '장소 매칭 대상' | sed -E "s/^([0-9T:-]{16}).*/\1 $c/" || true   # 한 번도 안 맡은 인스턴스도 있다
done | sort | awk '{n[$1]++; who[$1]=who[$1]" "$2} END {for (m in n) print m, n[m]"번:"who[m]}' | sort | tee "$STATE/matching.txt"
echo "회차 기록: $(psql "SELECT count(*) FROM scheduled_slot WHERE task='matching'")개, 맡은 인스턴스별: $(psql "SELECT string_agg(claimed_by || '=' || n, ', ') FROM (SELECT claimed_by, count(*) n FROM scheduled_slot GROUP BY 1 ORDER BY 1) x")"

echo
echo "== 배치(상품 일일 기록, 리허설에서는 매분 :30 에 깨어남): 날짜마다 몇 번 실행됐나"
psql "SELECT p.parameter_value || ' 실행 ' || count(*) || '번, 상태 ' || string_agg(e.status, ',')
        FROM batch_job_execution e JOIN batch_job_instance i USING (job_instance_id)
        JOIN batch_job_execution_params p USING (job_execution_id)
       WHERE i.job_name = 'listingDaily' GROUP BY p.parameter_value" | tee "$STATE/daily.txt"
echo "깨어났지만 물러난 횟수: $(for c in $(docker ps -a --format '{{.Names}}' | grep '^oneul-ha-[ab]-'); do docker logs "$c" 2>&1; done | grep -c '상품 일일 기록 .* 은 이미 끝났거나 도는 중이다\|다른 인스턴스가 같은 순간에 시작했다' || true)"
echo "오류 로그(ERROR): $(for c in $(docker ps -a --format '{{.Names}}' | grep '^oneul-ha-[ab]-'); do docker logs "$c" 2>&1; done | grep -c ' ERROR ' || true)"
