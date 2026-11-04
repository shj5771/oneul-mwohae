CREATE EXTENSION IF NOT EXISTS postgis;
CREATE EXTENSION IF NOT EXISTS pg_trgm;

-- 소스(마이리얼트립·프립·TourAPI ...)에서 가져온 상품 한 건.
-- 같은 체험이 여러 소스에 있으면 listing이 여러 개 생기고, 동일상품 매칭은 다음 단계에서 묶는다.
CREATE TABLE listing (
    id              BIGSERIAL     PRIMARY KEY,
    source          VARCHAR(20)   NOT NULL,
    external_id     VARCHAR(100)  NOT NULL,
    title           VARCHAR(300)  NOT NULL,
    url             VARCHAR(1000) NOT NULL,
    image_url       VARCHAR(1000),
    category        VARCHAR(30),
    price           INTEGER,               -- 판매가(원). 소스가 안 주면 NULL
    original_price  INTEGER,               -- 정가(원). 소스가 안 주면 NULL
    location        geometry(Point, 4326),
    address         VARCHAR(300),
    sale_ends_at    TIMESTAMPTZ,
    status          VARCHAR(20)   NOT NULL,
    content_hash    VARCHAR(64)   NOT NULL, -- 내용이 그대로면 UPDATE를 건너뛰기 위한 해시
    first_seen_at   TIMESTAMPTZ   NOT NULL,
    last_seen_at    TIMESTAMPTZ   NOT NULL,
    updated_at      TIMESTAMPTZ   NOT NULL,
    CONSTRAINT uq_listing_source_external UNIQUE (source, external_id),
    CONSTRAINT ck_listing_price CHECK (price IS NULL OR price >= 0),
    CONSTRAINT ck_listing_original_price CHECK (original_price IS NULL OR original_price >= 0)
);

CREATE INDEX idx_listing_location   ON listing USING GIST (location);
CREATE INDEX idx_listing_title_trgm ON listing USING GIN (title gin_trgm_ops);
CREATE INDEX idx_listing_source_status_seen ON listing (source, status, last_seen_at);

-- 가격이 바뀔 때만 한 줄 쌓는다. 가짜 할인(할인 직전 정가 인상) 탐지의 원천 데이터.
CREATE TABLE price_snapshot (
    id              BIGSERIAL   PRIMARY KEY,
    listing_id      BIGINT      NOT NULL REFERENCES listing (id),
    price           INTEGER,
    original_price  INTEGER,
    captured_at     TIMESTAMPTZ NOT NULL
);

CREATE INDEX idx_price_snapshot_listing ON price_snapshot (listing_id, captured_at DESC);

-- 소스별 수집 1회의 기록. 파서가 조용히 깨졌는지 판단하는 기준선이 된다.
CREATE TABLE collection_run (
    id              BIGSERIAL    PRIMARY KEY,
    source          VARCHAR(20)  NOT NULL,
    status          VARCHAR(20)  NOT NULL,
    started_at      TIMESTAMPTZ  NOT NULL,
    finished_at     TIMESTAMPTZ  NOT NULL,
    fetched_count   INTEGER      NOT NULL DEFAULT 0,
    skipped_count   INTEGER      NOT NULL DEFAULT 0,
    created_count   INTEGER      NOT NULL DEFAULT 0,
    updated_count   INTEGER      NOT NULL DEFAULT 0,
    expired_count   INTEGER      NOT NULL DEFAULT 0,
    baseline_count  INTEGER,
    message         VARCHAR(1000)
);

CREATE INDEX idx_collection_run_source ON collection_run (source, started_at DESC);
