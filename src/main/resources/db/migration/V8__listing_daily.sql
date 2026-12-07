-- 판매 중인 상품의 하루 기록 (가격 추이·주간 통계용). 하루에 상품 하나당 한 줄.
-- "그날 기준 시각에 판매 중이던 상품 전부를 정확히 한 번" 남기는 것이 목표다.
CREATE TABLE listing_daily (
    day         DATE        NOT NULL,
    listing_id  BIGINT      NOT NULL,
    price       INTEGER,
    deal_rate   SMALLINT    NOT NULL,
    recorded_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (day, listing_id)
);

-- 그날 기록할 상품을 배치 시작 때 한 번에 고정해 두는 작업 표.
-- 상품 표를 직접 페이지로 나눠 읽으면, 도는 동안(또는 실패 후 재시작 전에) 판매 상태가 바뀐 상품만큼
-- 읽을 위치가 밀려 누락·중복이 생긴다. 고정해 둔 목록은 바뀌지 않으므로 키로 이어 읽어도 어긋나지 않는다.
CREATE TABLE listing_daily_target (
    day        DATE   NOT NULL,
    listing_id BIGINT NOT NULL,
    PRIMARY KEY (day, listing_id)
);
