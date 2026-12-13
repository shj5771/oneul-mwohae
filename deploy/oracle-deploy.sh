#!/usr/bin/env bash
# 오늘 뭐해를 Oracle Cloud 무료 서버(Ubuntu, ARM)에 올린다.
#   ./deploy/oracle-deploy.sh <서버 공인 IP> [--restore]
# --restore: 첫 배포 때 probe-data/server-backup/db-dump.sql.gz 를 빈 DB에 복원한 뒤 앱을 띄운다
# 로컬 .env(git 제외)에 TOURAPI_SERVICE_KEY / MYREALTRIP_API_KEY 가 있으면 서버로 옮긴다.
# DB_PASSWORD 는 서버에 이미 있으면 그대로 두고, 없으면 새로 만든다.
set -euo pipefail

IP="${1:?서버 IP를 주세요}"
RESTORE="${2:-}"
KEY="${SSH_KEY:-$HOME/.ssh/oneul-mwohae-oci}"
USER_AT="ubuntu@$IP"
SSH=(ssh -i "$KEY" -o StrictHostKeyChecking=accept-new "$USER_AT")
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
SITE="${SITE_ADDRESS:-${IP//./-}.sslip.io}"

echo "== 1. 서버 준비 (docker, 방화벽)"
"${SSH[@]}" 'bash -s' <<'REMOTE'
set -euo pipefail
if ! command -v docker >/dev/null; then
  sudo apt-get update -qq
  sudo DEBIAN_FRONTEND=noninteractive apt-get install -y -qq docker.io docker-compose-v2 iptables-persistent
  sudo usermod -aG docker ubuntu
fi
# Oracle Ubuntu 이미지는 iptables 가 22번 외에는 막는다
for p in 80 443; do
  sudo iptables -C INPUT -p tcp --dport $p -j ACCEPT 2>/dev/null || sudo iptables -I INPUT 6 -p tcp --dport $p -j ACCEPT
done
sudo netfilter-persistent save >/dev/null
mkdir -p ~/oneul-mwohae
REMOTE

echo "== 2. 코드 보내기 (커밋된 HEAD)"
git -C "$ROOT" archive --format=tar HEAD | "${SSH[@]}" 'tar -x -C ~/oneul-mwohae'

echo "== 3. .env"
LOCAL_ENV=""
[ -f "$ROOT/.env" ] && LOCAL_ENV="$(grep -E '^(TOURAPI_SERVICE_KEY|MYREALTRIP_API_KEY)=' "$ROOT/.env" || true)"
printf '%s\n' "$LOCAL_ENV" | "${SSH[@]}" 'umask 077; cat > ~/oneul-mwohae/.env.incoming'
"${SSH[@]}" "SITE='$SITE' bash -s" <<'REMOTE'
set -euo pipefail
cd ~/oneul-mwohae
touch .env && chmod 600 .env
keys="$(cat .env.incoming)"; rm -f .env.incoming
set_kv() { grep -v "^$1=" .env > .env.tmp || true; echo "$1=$2" >> .env.tmp; mv .env.tmp .env; }
grep -q '^DB_PASSWORD=.' .env || set_kv DB_PASSWORD "$(openssl rand -hex 24)"
set_kv SITE_ADDRESS "$SITE"
while IFS= read -r line; do [ -n "$line" ] && set_kv "${line%%=*}" "${line#*=}"; done <<< "$keys"
echo "서버 .env 항목: $(cut -d= -f1 .env | tr '\n' ' ')"
for k in TOURAPI_SERVICE_KEY MYREALTRIP_API_KEY; do grep -q "^$k=." .env || echo "  주의: $k 가 비어 있어 그 소스는 수집하지 않습니다"; done
REMOTE

COMPOSE="cd ~/oneul-mwohae && sudo docker compose -f compose.prod.yaml"

if [ "$RESTORE" = "--restore" ]; then
  echo "== 4. DB만 먼저 띄우고 백업 복원"
  "${SSH[@]}" "$COMPOSE up -d --build db && until sudo docker compose -f compose.prod.yaml exec -T db pg_isready -U oneulmwohae >/dev/null 2>&1; do sleep 2; done"
  TABLES="$("${SSH[@]}" "$COMPOSE exec -T db psql -U oneulmwohae -d oneulmwohae -tAc \"select count(*) from information_schema.tables where table_schema='public'\"")"
  if [ "$TABLES" -gt 2 ]; then
    echo "DB에 이미 테이블이 $TABLES 개 있어 복원을 건너뜁니다"
  else
    gzip -dc "$ROOT/probe-data/server-backup/db-dump.sql.gz" \
      | "${SSH[@]}" "$COMPOSE exec -T db psql -q -v ON_ERROR_STOP=1 -U oneulmwohae -d oneulmwohae" >/dev/null
    echo "복원 완료"
  fi
fi

echo "== 5. 전체 띄우기 (서버에서 빌드)"
"${SSH[@]}" "$COMPOSE up -d --build"

echo "== 6. 확인"
for i in $(seq 1 60); do
  if curl -fsS -o /dev/null "https://$SITE/"; then echo "열림: https://$SITE/"; exit 0; fi
  sleep 5
done
echo "아직 https://$SITE/ 가 응답하지 않습니다. 로그: ssh -i $KEY $USER_AT '$COMPOSE logs --tail=80'"
exit 1
