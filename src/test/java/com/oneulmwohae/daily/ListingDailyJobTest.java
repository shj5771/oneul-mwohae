package com.oneulmwohae.daily;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Date;
import java.time.Clock;
import java.time.ZoneId;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.launch.JobOperator;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import com.oneulmwohae.IntegrationTest;
import com.oneulmwohae.common.RunningBatches;
import com.oneulmwohae.common.StaleExecutionRecovery;

@IntegrationTest
class ListingDailyJobTest {

    private static final int ITEMS = 2_500;

    @Autowired ListingDailyJob job;
    @Autowired JdbcTemplate jdbc;
    @Autowired JobOperator jobOperator;
    @Autowired JobRepository jobRepository;
    @Autowired RunningBatches runningBatches;

    @BeforeEach
    void setUp() {
        jdbc.execute("TRUNCATE price_snapshot, listing_seen, listing, collection_run, listing_daily, listing_daily_target RESTART IDENTITY");
        jdbc.execute("""
                TRUNCATE batch_step_execution_context, batch_job_execution_context, batch_step_execution,
                         batch_job_execution_params, batch_job_execution, batch_job_instance""");
        jdbc.update("""
                INSERT INTO listing (source, external_id, title, url, category, price, status, content_hash,
                                     first_seen_at, last_seen_at, updated_at)
                SELECT 'FRIP', 'P' || g, '상품 ' || g, 'https://example.com/p/' || g, 'TICKET', 10000,
                       CASE WHEN g % 10 = 0 THEN 'EXPIRED' ELSE 'ACTIVE' END, md5(g::text), now(), now(), now()
                  FROM generate_series(1, ?) g""", ITEMS);
    }

    @AfterEach
    void dropTrigger() {
        jdbc.execute("DROP TRIGGER IF EXISTS fail_once ON listing_daily");
        jdbc.execute("DROP FUNCTION IF EXISTS fail_once()");
        jdbc.execute("DROP TRIGGER IF EXISTS slow_once ON listing_daily");
        jdbc.execute("DROP FUNCTION IF EXISTS slow_once()");
    }

    @Test
    void 시작_시각에_판매_중이던_상품을_하루_한_번씩_기록하고_대상_표를_비운다() throws Exception {
        LocalDate day = LocalDate.of(2026, 12, 1);
        List<Long> active = activeIds();

        JobExecution execution = job.run(day);

        assertThat(execution.getStatus()).isEqualTo(BatchStatus.COMPLETED);
        assertThat(recorded(day)).containsExactlyElementsOf(active);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM listing_daily_target", Long.class)).isZero();
        assertThat(job.run(day)).as("같은 날은 한 번만").isNull();
    }

    @Test
    void 실패_후_판매_상태가_바뀌고_재시작해도_대상은_그대로_정확히_한_번씩() throws Exception {
        LocalDate day = LocalDate.of(2026, 12, 2);
        List<Long> active = activeIds();
        // 두 번째 청크(1001~2000번째 대상) 기록 중에 한 번 실패한다
        long failingId = active.get(1_500);
        jdbc.execute("""
                CREATE FUNCTION fail_once() RETURNS trigger AS $$
                BEGIN
                    IF NEW.listing_id = %d THEN RAISE EXCEPTION '의도한 실패'; END IF;
                    RETURN NEW;
                END $$ LANGUAGE plpgsql""".formatted(failingId));
        jdbc.execute("CREATE TRIGGER fail_once BEFORE INSERT ON listing_daily FOR EACH ROW EXECUTE FUNCTION fail_once()");

        assertThat(job.run(day).getStatus()).isEqualTo(BatchStatus.FAILED);
        assertThat(recorded(day)).hasSize(1_000);

        // 재시작 전: 이미 기록한 쪽에서 판매 종료·재판매, 아직 안 한 쪽에서 판매 종료, 새 상품 등록
        jdbc.update("UPDATE listing SET status = 'EXPIRED' WHERE id IN (SELECT id FROM listing WHERE status = 'ACTIVE' AND id < 500 LIMIT 40)");
        jdbc.update("UPDATE listing SET status = 'ACTIVE' WHERE status = 'EXPIRED' AND id BETWEEN 500 AND 900");
        jdbc.update("UPDATE listing SET status = 'EXPIRED' WHERE id IN (SELECT id FROM listing WHERE status = 'ACTIVE' AND id > 2000 LIMIT 30)");
        jdbc.update("""
                INSERT INTO listing (source, external_id, title, url, category, price, status, content_hash,
                                     first_seen_at, last_seen_at, updated_at)
                SELECT 'FRIP', 'N' || g, '새 상품', 'https://example.com/n/' || g, 'TICKET', 10000, 'ACTIVE', md5('n' || g),
                       now(), now(), now() FROM generate_series(1, 20) g""");
        dropTrigger();

        assertThat(job.run(day).getStatus()).isEqualTo(BatchStatus.COMPLETED);
        assertThat(recorded(day)).containsExactlyElementsOf(active);
    }

    /**
     * 서버 2대가 09:10 에 같이 깨어나 같은 날짜를 시작한다. 실행 기록을 만드는 트랜잭션(SERIALIZABLE)이 하나만 통과시킨다.
     * 진 쪽이 받는 직렬화 실패(SQLSTATE 40001)를 그대로 던지던 때(2026-12-07, 이 테스트): 20회 모두 [COMPLETED, 예외].
     * 기록은 매번 정확했지만(한쪽만 돌았다) 진 쪽이 "상품 일일 기록 실패" 오류 로그를 남겨 경보가 매일 울릴 구조였다.
     * 지금은 "다른 인스턴스가 시작했다"로 보고 조용히 물러난다.
     */
    @Test
    void 서버_두_대가_같은_날짜를_동시에_시작하면_하나만_돌고_다른_하나는_조용히_물러난다() throws Exception {
        int trials = 20;
        Map<String, Integer> outcomes = new TreeMap<>();
        for (int t = 0; t < trials; t++) {
            setUp();
            LocalDate day = LocalDate.of(2026, 12, 3);
            CyclicBarrier barrier = new CyclicBarrier(2);
            ExecutorService pool = Executors.newFixedThreadPool(2);
            List<Future<String>> results = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                results.add(pool.submit(() -> {
                    barrier.await();
                    try {
                        JobExecution e = job.run(day);
                        return e == null ? "거절" : e.getStatus().name();
                    } catch (Exception e) {
                        return "예외";
                    }
                }));
            }
            List<String> r = new ArrayList<>();
            for (Future<String> f : results) r.add(f.get(60, TimeUnit.SECONDS));
            pool.shutdown();
            r.sort(Comparator.naturalOrder());
            outcomes.merge(r.toString(), 1, Integer::sum);
            assertThat(recorded(day)).hasSize(activeIds().size());
        }

        assertThat(outcomes).containsOnlyKeys("[COMPLETED, 거절]");
    }

    /**
     * Spring Batch 6 은 JobInstance 와 JobExecution 을 트랜잭션 두 개로 나눠 만든다. 다른 서버가 JobInstance 만 만든 틈에
     * 이 서버가 시작하면 "Cannot find any job execution for job instance" 를 받는다. 리허설(인스턴스 4개가 같은 초에 깨어남)에서
     * 한 번 나와 오류 로그가 남았다 (2026-12-08). 그 틈을 그대로 만들어 본다.
     */
    @Test
    void 다른_서버가_실행_기록을_만드는_중간에_시작해도_오류가_아니라_거절로_본다() throws Exception {
        LocalDate day = LocalDate.of(2026, 12, 6);
        jobRepository.createJobInstance(ListingDailyJob.NAME, ListingDailyJob.parameters(day));   // 다른 서버: 인스턴스까지만

        assertThat(job.run(day)).isNull();
    }

    @Test
    void 기록하던_서버가_죽으면_다른_서버가_진행_기록이_끊긴_실행을_정리하고_이어서_정확히_한_번씩_기록한다() throws Exception {
        LocalDate day = LocalDate.of(2026, 12, 4);
        List<Long> active = activeIds();
        JobExecution killed = dieDuringSecondChunk(day, active);

        // 서버 B: 도는 중이라고 보고 시작하지 않는다. 진행 기록이 방금 전이라 살아 있는 실행일 수 있어 정리도 하지 않는다
        assertThat(job.run(day)).isNull();
        assertThat(job.recoverInterrupted()).isEmpty();

        silentFor(killed.getId(), Duration.ofMinutes(6)); // 기준(5분)이 지나도록 진행 기록이 없다
        assertThat(job.recoverInterrupted()).containsExactly(day);
        JobExecution resumed = job.run(day);

        assertThat(resumed.getStatus()).isEqualTo(BatchStatus.COMPLETED);
        assertThat(recorded(day)).containsExactlyElementsOf(active);
    }

    /**
     * 살아 있는 서버 두 대가 같은 순간에 같은 죽은 실행을 찾아 정리한다. 둘 다 '도는 중'인 실행을 읽은 뒤에 정리하도록 맞춘다.
     * 실행 기록의 version 때문에 한쪽만 정리에 성공하고 다른 쪽은 낙관적 잠금 충돌을 받는다.
     * 그 충돌을 그대로 던지던 때(2026-12-07, 이 테스트): 20회 모두 한쪽이 예외로 끝났다. 지금은 "다른 서버가 먼저 정리했다"로 본다.
     */
    @Test
    void 두_서버가_같은_죽은_실행을_동시에_정리해도_오류_없이_한쪽만_정리하고_이어서_한_번만_돈다() throws Exception {
        int trials = 20;
        Map<String, Integer> outcomes = new TreeMap<>();
        for (int t = 0; t < trials; t++) {
            setUp();
            dropTrigger();
            LocalDate day = LocalDate.of(2026, 12, 5);
            List<Long> active = activeIds();
            JobExecution killed = dieDuringSecondChunk(day, active);
            silentFor(killed.getId(), Duration.ofMinutes(6));

            CyclicBarrier bothLoaded = new CyclicBarrier(2);
            JobOperator gated = (JobOperator) java.lang.reflect.Proxy.newProxyInstance(
                    JobOperator.class.getClassLoader(), new Class<?>[]{JobOperator.class}, (proxy, method, args) -> {
                        if (method.getName().equals("recover")) bothLoaded.await(10, TimeUnit.SECONDS);
                        try {
                            return method.invoke(jobOperator, args);
                        } catch (java.lang.reflect.InvocationTargetException e) {
                            throw e.getCause();
                        }
                    });
            ExecutorService pool = Executors.newFixedThreadPool(2);
            List<Future<String>> results = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                StaleExecutionRecovery recovery = new StaleExecutionRecovery(gated, jobRepository, ListingDailyJob.NAME,
                        "day", List.of("fixTargets", "record", "cleanTargets"), Duration.ofMinutes(5), LocalDateTime::now);
                results.add(pool.submit(() -> {
                    try {
                        return recovery.recover().toString();
                    } catch (Exception e) {
                        return "예외";
                    }
                }));
            }
            List<String> r = new ArrayList<>();
            for (Future<String> f : results) r.add(f.get(30, TimeUnit.SECONDS));
            pool.shutdown();
            r.sort(Comparator.naturalOrder());
            outcomes.merge(r.toString(), 1, Integer::sum);

            assertThat(job.run(day).getStatus()).isEqualTo(BatchStatus.COMPLETED);
            assertThat(recorded(day)).containsExactlyElementsOf(active);
        }

        assertThat(outcomes).containsOnlyKeys("[[2026-12-05], [2026-12-05]]");
    }

    /**
     * 배포로 옛 색이 내려가는 순간(SIGTERM) 기록이 두 번째 청크를 쓰고 있다. 내려가는 서버가 멈추라고 표시하면
     * 그 청크까지만 커밋하고 STOPPED 로 끝난다. '도는 중'(좀비)으로 남지 않으니 다른 서버가 진행 기록이 5분 끊기길
     * 기다리지 않고 다음 감시 주기에 바로 이어 간다.
     */
    @Test
    void 배포로_내려갈_때_돌던_기록은_청크_경계에서_STOPPED_로_멈추고_다른_서버가_기다리지_않고_이어_간다() throws Exception {
        LocalDate day = LocalDate.of(2026, 12, 8);
        List<Long> active = activeIds();
        long slowId = active.get(1_500);   // 두 번째 청크를 쓰는 데 2초 걸리게 한다
        jdbc.execute("""
                CREATE FUNCTION slow_once() RETURNS trigger AS $$
                BEGIN
                    IF NEW.listing_id = %d THEN PERFORM pg_sleep(2); END IF;
                    RETURN NEW;
                END $$ LANGUAGE plpgsql""".formatted(slowId));
        jdbc.execute("CREATE TRIGGER slow_once BEFORE INSERT ON listing_daily FOR EACH ROW EXECUTE FUNCTION slow_once()");

        ExecutorService oldServer = Executors.newSingleThreadExecutor();
        Future<JobExecution> running = oldServer.submit(() -> job.run(day));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (recorded(day).size() < 1_000 && System.nanoTime() < deadline) Thread.sleep(20);
        Thread.sleep(300);   // 두 번째 청크를 쓰는 중

        long signaled = System.nanoTime();
        assertThat(runningBatches.stopAll()).hasSize(1);   // SIGTERM 을 받은 서버가 하는 일
        JobExecution stopped = running.get(30, TimeUnit.SECONDS);
        long stopMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - signaled);
        oldServer.shutdown();

        assertThat(stopped.getStatus()).isEqualTo(BatchStatus.STOPPED);
        assertThat(recorded(day)).as("쓰던 청크까지만 커밋하고 멈춘다").hasSize(2_000);
        assertThat(stopMillis).as("멈추는 데 걸린 시간 = 쓰던 청크가 끝나는 시간").isLessThan(5_000);
        assertThat(jobRepository.findRunningJobExecutions(ListingDailyJob.NAME)).as("좀비가 없다").isEmpty();
        assertThat(job.recoverInterrupted()).as("정리할 것도 없다").isEmpty();
        assertThat(job.stoppedOnShutdown(day)).isTrue();

        // 다른 서버의 다음 감시 주기: 5분을 기다리지 않고 바로 이어 간다
        dropTrigger();
        Clock thatDay = Clock.fixed(day.atTime(9, 12).atZone(ZoneId.of("Asia/Seoul")).toInstant(), ZoneId.of("UTC"));
        new ListingDailyScheduler(job, thatDay).resumeInterrupted();

        JobExecution last = jobRepository.getLastJobExecution(ListingDailyJob.NAME, ListingDailyJob.parameters(day));
        assertThat(last.getStatus()).isEqualTo(BatchStatus.COMPLETED);
        assertThat(recorded(day)).containsExactlyElementsOf(active);
        System.out.printf("[stop-on-shutdown] 멈추라는 표시 → STOPPED %dms, 기록 %d건에서 멈춤%n", stopMillis, 2_000);
    }

    /** 두 번째 청크를 기록하다 서버가 죽은 상태를 만든다: 첫 청크(1,000건)만 남고 실행은 '도는 중'으로 남는다 */
    private JobExecution dieDuringSecondChunk(LocalDate day, List<Long> active) throws Exception {
        long failingId = active.get(1_500);
        jdbc.execute("""
                CREATE FUNCTION fail_once() RETURNS trigger AS $$
                BEGIN
                    IF NEW.listing_id = %d THEN RAISE EXCEPTION '서버 A 가 여기서 죽는다'; END IF;
                    RETURN NEW;
                END $$ LANGUAGE plpgsql""".formatted(failingId));
        jdbc.execute("CREATE TRIGGER fail_once BEFORE INSERT ON listing_daily FOR EACH ROW EXECUTE FUNCTION fail_once()");
        JobExecution killed = job.run(day);
        dropTrigger();
        // 서버가 죽으면 실패로 마무리하지 못하고 '도는 중'으로 남는다
        jdbc.update("UPDATE batch_job_execution SET status = 'STARTED', end_time = NULL WHERE job_execution_id = ?", killed.getId());
        jdbc.update("UPDATE batch_step_execution SET status = 'STARTED', end_time = NULL WHERE job_execution_id = ? AND step_name = 'record'", killed.getId());
        assertThat(recorded(day)).hasSize(1_000);
        return killed;
    }

    /** 서버가 죽은 뒤 이만큼 시간이 흐른 것처럼, 그 실행의 마지막 진행 기록을 앞으로 당긴다 */
    private void silentFor(long jobExecutionId, Duration silence) {
        LocalDateTime past = LocalDateTime.now().minus(silence);
        jdbc.update("UPDATE batch_job_execution SET last_updated = ? WHERE job_execution_id = ?", past, jobExecutionId);
        jdbc.update("UPDATE batch_step_execution SET last_updated = ?, start_time = ? WHERE job_execution_id = ?",
                past, past, jobExecutionId);
    }

    private List<Long> activeIds() {
        return jdbc.queryForList("SELECT id FROM listing WHERE status = 'ACTIVE' ORDER BY id", Long.class);
    }

    private List<Long> recorded(LocalDate day) {
        return jdbc.queryForList("SELECT listing_id FROM listing_daily WHERE day = ? ORDER BY listing_id", Long.class,
                Date.valueOf(day));
    }
}
