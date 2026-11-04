-- 정가를 주지 않는 소스(마이리얼트립)를 위한 '가격 인하'.
-- 기준가 = 가격이 바뀌기 직전 30일 동안의 최저가. 현재가가 그보다 낮을 때만 인하로 본다.
-- (할인 직전에 가격을 올렸다가 내리는 '가짜 할인'은 30일 최저가를 넘지 못하므로 인하로 잡히지 않는다)
ALTER TABLE listing
    ADD COLUMN drop_reference_price INTEGER,
    ADD COLUMN price_dropped_at     TIMESTAMPTZ;

ALTER TABLE listing ADD COLUMN drop_rate SMALLINT GENERATED ALWAYS AS (
    CASE
        WHEN drop_reference_price > 0 AND price IS NOT NULL AND price < drop_reference_price
            THEN ((drop_reference_price - price) * 100 / drop_reference_price)::SMALLINT
        ELSE 0
    END
) STORED;

-- 피드의 '할인순'이 쓰는 값: 판매처 할인율과 가격 인하율 중 큰 값.
-- 생성 컬럼은 다른 생성 컬럼을 참조할 수 없어서 두 식을 다시 적는다.
ALTER TABLE listing ADD COLUMN deal_rate SMALLINT GENERATED ALWAYS AS (
    GREATEST(
        CASE
            WHEN original_price > 0 AND price IS NOT NULL AND price < original_price
                THEN ((original_price - price) * 100 / original_price)::SMALLINT
            ELSE 0
        END,
        CASE
            WHEN drop_reference_price > 0 AND price IS NOT NULL AND price < drop_reference_price
                THEN ((drop_reference_price - price) * 100 / drop_reference_price)::SMALLINT
            ELSE 0
        END)
) STORED;

DROP INDEX idx_listing_feed_discount;
CREATE INDEX idx_listing_feed_deal ON listing (deal_rate DESC, id DESC) WHERE status = 'ACTIVE';
