# postgis/postgis 공식 이미지는 arm64(Apple Silicon) 빌드가 없어서 직접 만든다.
# 마이너 버전을 고정하지 않는다. PostGIS 패키지는 항상 최신 17.x 에 맞춰 빌드돼 나오므로,
# 서버를 옛 마이너(17.6)로 고정하면 postgis-3.so 가 없는 심볼을 찾다가 로드에 실패한다.
FROM postgres:17
RUN apt-get update \
 && apt-get install -y --no-install-recommends postgresql-17-postgis-3 \
 && rm -rf /var/lib/apt/lists/*
