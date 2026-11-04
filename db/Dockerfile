# postgis/postgis 공식 이미지는 arm64(Apple Silicon) 빌드가 없어서 직접 만든다.
FROM postgres:17.6
RUN apt-get update \
 && apt-get install -y --no-install-recommends postgresql-17-postgis-3 \
 && rm -rf /var/lib/apt/lists/*
