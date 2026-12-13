-- 배치가 아닌 스케줄 작업(TourAPI 수집, 장소 매칭)의 "이번 회차는 누가 맡았나" 기록.
-- 서버 2대(블루그린 전환 중에는 4개)가 같은 cron 으로 깨어나도, 회차(작업 이름 + 예정 시각)마다 먼저 넣은 한 대만 돈다.
-- 배치 Job 은 이 표를 쓰지 않는다: 배치 실행 기록(batch_job_instance)이 같은 날짜를 하나만 통과시킨다.
CREATE TABLE scheduled_slot (
    task       TEXT        NOT NULL,
    slot       TIMESTAMPTZ NOT NULL,   -- cron 이 정한 예정 시각 (실제로 깨어난 시각이 아니라)
    claimed_by TEXT        NOT NULL,   -- 맡은 인스턴스 (예: app-a-green)
    claimed_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (task, slot)
);
