-- 할인율을 저장 시점에 계산해 두는 생성 컬럼. 정렬·필터에 인덱스를 쓰려면 매 쿼리 계산보다 이쪽이 낫다.
-- 정가가 없거나 판매가가 정가 이상이면 0.
ALTER TABLE listing ADD COLUMN discount_rate SMALLINT GENERATED ALWAYS AS (
    CASE
        WHEN original_price > 0 AND price IS NOT NULL AND price < original_price
            THEN ((original_price - price) * 100 / original_price)::SMALLINT
        ELSE 0
    END
) STORED;

-- 피드 정렬별 인덱스. ACTIVE 상품만 피드에 나오므로 부분 인덱스로 둔다.
CREATE INDEX idx_listing_feed_discount ON listing (discount_rate DESC, id DESC)
    WHERE status = 'ACTIVE';
CREATE INDEX idx_listing_feed_ending ON listing (sale_ends_at, id)
    WHERE status = 'ACTIVE' AND sale_ends_at IS NOT NULL;

-- 반경 검색은 미터 단위가 필요해서 geography 로 캐스팅한다.
-- geometry 인덱스는 캐스팅된 식에 쓰이지 않으므로 식 인덱스를 따로 만든다.
CREATE INDEX idx_listing_location_geog ON listing USING GIST ((location::geography));
