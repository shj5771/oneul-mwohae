# bluegreen.sh 의 리허설 대상: deploy/local-ha/compose.yaml 이 떠 있어야 한다
# shellcheck shell=bash

HA_DIR="$ROOT/deploy/local-ha"
STATE_DIR="$HA_DIR/state"
LB=oneul-ha-lb

target_init() {
  mkdir -p "$STATE_DIR"
  [ -f "$HA_DIR/lb/active" ] || echo blue > "$HA_DIR/lb/active"
  [ -f "$HA_DIR/lb/Caddyfile" ] || write_caddyfile "$(cat "$HA_DIR/lb/active")"
}

build_image() { docker build -q -t "$1" "$ROOT" >/dev/null; }
ship_image() { :; }   # 같은 컴퓨터라 옮길 필요 없다

app_compose() { # 서버 색
  docker compose --env-file "$STATE_DIR/$1-$2.env" -p "oneul-ha-$1-$2" -f "$HA_DIR/app.yaml" "${@:3}"
}

start_color() {
  local s=$1 color=$2 image=$3
  printf 'IMAGE=%s\nCOLOR=%s\nSERVER=%s\n' "$image" "$color" "$s" > "$STATE_DIR/$s-$color.env"
  app_compose "$s" "$color" up -d --quiet-pull 2>/dev/null
}
restart_color() { app_compose "$1" "$2" start; }
stop_color() { [ -f "$STATE_DIR/$1-$2.env" ] && app_compose "$1" "$2" stop >/dev/null 2>&1 || true; }

answers_up() {
  local s
  for s in "${SERVERS[@]}"; do
    docker exec "$LB" wget -qO- -T 3 "http://oneul-ha-$s-$1:8080/actuator/health" 2>/dev/null | grep -q '"UP"' || return 1
  done
}

# AWS 에서는 ALB 가 보는 상태(대상 그룹 healthy)를 묻는다. Caddy 는 그 상태를 밖에 알려 주지 않아서,
# 같은 규칙(5초 간격으로 2번 연속 성공해야 넣는다)을 여기서 직접 확인한다.
# 처음에는 앱이 응답하는지만 봤는데, Caddy 가 아직 그 색을 넣기 전이라 전환 전 시험 호출이 503 을 받고 배포가 멈췄다 (2026-12-08 리허설)
color_healthy() {
  answers_up "$1" || return 1
  sleep 11
  answers_up "$1"
}

active_color() { cat "$HA_DIR/lb/active"; }

switch_to() {
  write_caddyfile "$1"
  echo "$1" > "$HA_DIR/lb/active"
  # 설정을 바꿔 끼우는 동안 처리 중인 요청은 끊지 않는다
  docker exec "$LB" caddy reload --config /etc/caddy/Caddyfile --adapter caddyfile 2>/dev/null
}

smoke_test() { curl -fsS -o /dev/null -H "X-Oneul-Color: $1" "http://localhost:8088/api/deals"; }

# ALB 를 흉내 낸 설정: 헬스체크 5초마다·2번 실패하면 뺀다(terraform 의 대상 그룹과 같다), 실패한 요청을 다른 서버로 다시 보내지 않는다.
# 고르는 방식은 least_conn. round_robin 은 서버 하나가 빠진 뒤에도 동시 요청이 몰리면 살아 있는 서버를 못 고르고
# "no upstreams available"(503)을 내는 경우가 있었다(리허설에서 남은 서버 혼자일 때 요청의 약 6%). ALB 에는 없는 동작이라 바꿨다
write_caddyfile() {
  local live=$1
  upstreams() { echo "oneul-ha-a-$1:8080 oneul-ha-b-$1:8080"; }
  health() {
    cat <<'EOF'
		health_uri /actuator/health
		health_interval 5s
		health_timeout 3s
		health_fails 2
		health_passes 2
EOF
  }
  cat > "$HA_DIR/lb/Caddyfile" <<EOF
{
	admin localhost:2019
	auto_https off
}

:80 {
	handle /actuator/* {
		respond 404
	}
	@blue header X-Oneul-Color blue
	handle @blue {
		reverse_proxy $(upstreams blue) {
$(health)
		}
	}
	@green header X-Oneul-Color green
	handle @green {
		reverse_proxy $(upstreams green) {
$(health)
		}
	}
	# 지금 트래픽을 받는 색: $live
	handle {
		reverse_proxy $(upstreams "$live") {
			lb_policy least_conn
$(health)
		}
	}
}
EOF
}
