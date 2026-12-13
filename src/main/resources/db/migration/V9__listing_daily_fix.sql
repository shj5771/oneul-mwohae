-- 그날 기록 대상을 고정한 기록 (하루 한 줄). 대상 INSERT 와 같은 트랜잭션에서 넣는다.
--
-- 대상 고정 Tasklet 의 커밋과, Spring Batch 가 그 스텝을 COMPLETED 로 적는 커밋은 서로 다른 트랜잭션이다.
-- 그 사이에 프로세스가 죽으면 다시 시작할 때 고정 스텝이 한 번 더 돌고, 그동안 새로 판매를 시작한 상품까지 대상에 더해져
-- 기준 시각 밖의 상품이 기록된 채 COMPLETED 로 끝났다 (DailyCrashRerunProbe: 66번 중 2번, 20건씩).
-- 이 줄이 있으면 두 번째 고정은 아무것도 하지 않는다. target_count 는 끝내기 전 대사(verify 스텝)의 기준이다.
CREATE TABLE listing_daily_fix (
    day          DATE        PRIMARY KEY,
    fixed_at     TIMESTAMPTZ NOT NULL,
    target_count INTEGER     NOT NULL
);
