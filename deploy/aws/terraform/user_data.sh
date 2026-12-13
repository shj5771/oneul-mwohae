#!/bin/bash
# 서버 첫 부팅 때 한 번: Docker 와 compose 플러그인 설치 (Amazon Linux 2023, ARM)
set -euo pipefail
dnf install -y docker
systemctl enable --now docker
usermod -aG docker ec2-user
mkdir -p /usr/local/lib/docker/cli-plugins
curl -fsSL https://github.com/docker/compose/releases/download/v2.29.7/docker-compose-linux-aarch64 \
  -o /usr/local/lib/docker/cli-plugins/docker-compose
chmod +x /usr/local/lib/docker/cli-plugins/docker-compose
mkdir -p /home/ec2-user/oneul
chown ec2-user:ec2-user /home/ec2-user/oneul
# 시계: Amazon Linux 2023 은 chrony 로 Amazon Time Sync 를 기본으로 쓴다.
# 배치의 "죽은 실행" 판정은 서버끼리 시계가 맞는다고(여유 1분) 가정한다
