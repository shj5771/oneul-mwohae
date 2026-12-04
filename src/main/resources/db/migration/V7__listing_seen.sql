-- '이번 수집에서 봤다'는 표시를 상품 행에서 떼어 낸다.
-- 전에는 listing.last_seen_at 을 매일 갱신했는데, 이 컬럼이 인덱스에 들어 있어 내용이 그대로인 상품도
-- 행과 인덱스 전부를 다시 썼다 (20만 건 실험: HOT 갱신 0%, 하루 WAL 361MB).
-- 표시만 좁은 표에 두면 변동 없는 상품은 listing 을 쓰지 않는다 (같은 실험: 상품 행 수정 0건, WAL 37MB).
-- seen_at 에는 인덱스를 두지 않고 페이지를 절반만 채워, 매일 갱신이 같은 페이지 안에서 끝나게 한다.
-- 테스트가 listing 을 TRUNCATE 하므로 외래 키는 두지 않는다. 상품은 삭제하지 않고 만료만 시킨다.
CREATE TABLE listing_seen (
    listing_id BIGINT      PRIMARY KEY,
    seen_at    TIMESTAMPTZ NOT NULL
) WITH (fillfactor = 50);

INSERT INTO listing_seen (listing_id, seen_at)
SELECT id, last_seen_at FROM listing;

COMMENT ON COLUMN listing.last_seen_at IS '내용이 마지막으로 반영된 시각. 수집에서 본 시각은 listing_seen.seen_at';
