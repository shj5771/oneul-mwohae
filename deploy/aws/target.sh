# bluegreen.sh 의 AWS 대상. 서버 주소·로드밸런서는 terraform 출력에서 읽는다 (deploy/aws/terraform).
# 필요: aws CLI(로그인), terraform, jq, docker buildx, 서버 SSH 키(SSH_KEY)
# shellcheck shell=bash

TF_DIR="$ROOT/deploy/aws/terraform"
SSH_KEY="${SSH_KEY:-$HOME/.ssh/oneulmwohae}"
REMOTE_DIR="/home/ec2-user/oneul"

target_init() {
  for cmd in aws terraform jq docker; do
    command -v "$cmd" >/dev/null || { echo "$cmd 가 필요하다" >&2; exit 2; }
  done
  LISTENER_ARN=$(terraform -chdir="$TF_DIR" output -raw traffic_listener_arn)
  ALB_DNS=$(terraform -chdir="$TF_DIR" output -raw alb_dns_name)
  TG_BLUE=$(terraform -chdir="$TF_DIR" output -json target_group_arns | jq -r .blue)
  TG_GREEN=$(terraform -chdir="$TF_DIR" output -json target_group_arns | jq -r .green)
  # macOS 기본 bash(3.2)에는 mapfile 이 없다
  SERVER_IPS=($(terraform -chdir="$TF_DIR" output -json server_public_ips | jq -r '.[]'))
}

tg_of() { [ "$1" = blue ] && echo "$TG_BLUE" || echo "$TG_GREEN"; }
ip_of() { [ "$1" = a ] && echo "${SERVER_IPS[0]}" || echo "${SERVER_IPS[1]}"; }
remote() { local s=$1; shift; ssh -i "$SSH_KEY" -o StrictHostKeyChecking=accept-new "ec2-user@$(ip_of "$s")" "$@"; }

# 서버는 t4g(ARM). 맥(ARM)이 아니어도 같은 이미지가 나오게 플랫폼을 고정한다
build_image() { docker buildx build --platform linux/arm64 -t "$1" --load "$ROOT"; }

ship_image() {
  local s=$1 image=$2
  remote "$s" "mkdir -p $REMOTE_DIR"
  scp -i "$SSH_KEY" -q "$ROOT/deploy/aws/compose.app.yaml" "ec2-user@$(ip_of "$s"):$REMOTE_DIR/"
  # 레지스트리 없이 이미지를 그대로 옮긴다. 두 서버가 똑같은 이미지를 돌린다
  docker save "$image" | gzip | remote "$s" "gunzip | docker load" >/dev/null
}

compose() { # 서버 색
  echo "cd $REMOTE_DIR && docker compose --env-file $2.env -p oneul-$2 -f compose.app.yaml"
}

start_color() {
  local s=$1 color=$2 image=$3
  remote "$s" "cd $REMOTE_DIR && printf 'IMAGE=%s\nCOLOR=%s\nPORT=%s\nSERVER=%s\n' '$image' '$color' '$(port_of "$color")' '$s' > $color.env && $(compose "$s" "$color") up -d"
}
restart_color() { remote "$1" "$(compose "$1" "$2") start"; }
stop_color() { remote "$1" "test -f $REMOTE_DIR/$2.env && $(compose "$1" "$2") stop || true"; }

# 대상 그룹(색)의 두 서버가 모두 healthy 여야 한다. 쓰이지 않는 대상 그룹은 헬스체크를 안 하므로
# terraform 이 두 색 모두 리스너 규칙(헤더로 고르기)에 걸어 두었다
color_healthy() {
  local states
  states=$(aws elbv2 describe-target-health --target-group-arn "$(tg_of "$1")" \
    --query 'TargetHealthDescriptions[].TargetHealth.State' --output text)
  [ "$(echo "$states" | tr '\t' '\n' | grep -c '^healthy$')" -eq "${#SERVERS[@]}" ]
}

active_color() {
  local arn
  arn=$(aws elbv2 describe-listeners --listener-arns "$LISTENER_ARN" \
    --query 'Listeners[0].DefaultActions[0].ForwardConfig.TargetGroups[0].TargetGroupArn' --output text)
  [ "$arn" = "None" ] && arn=$(aws elbv2 describe-listeners --listener-arns "$LISTENER_ARN" \
    --query 'Listeners[0].DefaultActions[0].TargetGroupArn' --output text)
  [ "$arn" = "$TG_GREEN" ] && echo green || echo blue
}

switch_to() {
  aws elbv2 modify-listener --listener-arn "$LISTENER_ARN" \
    --default-actions "Type=forward,TargetGroupArn=$(tg_of "$1")" >/dev/null
}

# 관리자 IP 에서만 통하는 헤더 규칙으로 새 색만 골라 실제 API 를 불러 본다
smoke_test() {
  # HTTPS 면 인증서는 도메인 것이라 로드밸런서 주소와 이름이 안 맞는다. 여기서는 앱이 응답하는지만 본다(-k)
  if terraform -chdir="$TF_DIR" output -raw https_enabled | grep -q true; then
    curl -fsSk -o /dev/null -H "X-Oneul-Color: $1" "https://$ALB_DNS/api/deals"
  else
    curl -fsS -o /dev/null -H "X-Oneul-Color: $1" "http://$ALB_DNS/api/deals"
  fi
}
