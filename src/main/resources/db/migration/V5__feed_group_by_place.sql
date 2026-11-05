-- 피드에서 같은 장소 상품을 묶을 때(대표 고르기, 개수 세기) 장소별로 바로 찾기 위한 인덱스
CREATE INDEX idx_listing_active_place ON listing (place_id, price, id)
    WHERE status = 'ACTIVE' AND place_id IS NOT NULL;
