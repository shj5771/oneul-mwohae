-- 이름 비교용 정규화. 판매처마다 붙이는 수식어(입장권, 이용권, [부산] ...)를 걷어내고 글자만 남긴다.
-- 매칭 규칙을 바꿀 때 DB와 앱이 어긋나지 않도록 정규화는 여기 한 곳에만 둔다.
CREATE FUNCTION match_name(t TEXT) RETURNS TEXT
    LANGUAGE sql IMMUTABLE PARALLEL SAFE AS
$$
SELECT regexp_replace(
           regexp_replace(
               lower(regexp_replace(t, '\[[^]]*\]|\([^)]*\)', ' ', 'g')),   -- [말머리]·(기간·안내문)은 버림
               -- 판매 형태·지역·업종 같은 흔한 말. 이게 남아 있으면 '부산요트투어 A' 와 '부산요트투어 B' 가 비슷하게 나온다
               '부산|입장권|이용권|예매권|탑승권|통합권|티켓|패키지|pkg|할인|특가|1인|왕복|당일|소인권|대인권|시즌권|체험|센텀시티|센텀|본점|요트투어|서핑|강습',
               ' ', 'g'),
           '[^가-힣a-z0-9]', '', 'g')
$$;

-- TourAPI 장소 목록 (관광지·문화시설·레포츠). 피드에 직접 나오지 않고, 위치가 없는 상품에 위치를 붙이는 데 쓴다.
CREATE TABLE place (
    id           BIGSERIAL    PRIMARY KEY,
    content_id   VARCHAR(20)  NOT NULL UNIQUE,
    content_type INTEGER      NOT NULL,
    title        VARCHAR(300) NOT NULL,
    match_key    TEXT         GENERATED ALWAYS AS (match_name(title)) STORED,
    location     geometry(Point, 4326),
    address      VARCHAR(300),
    synced_at    TIMESTAMPTZ  NOT NULL
);

CREATE INDEX idx_place_match_key_trgm ON place USING GIN (match_key gin_trgm_ops);

-- 매칭 결과. 매칭이 안 됐어도 matched_at 을 남겨서 같은 상품을 매번 다시 비교하지 않게 한다.
ALTER TABLE listing
    ADD COLUMN place_id    BIGINT REFERENCES place (id),
    ADD COLUMN match_score DOUBLE PRECISION,
    ADD COLUMN matched_at  TIMESTAMPTZ;
