package com.oneulmwohae.source.myrealtrip;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.launch.JobOperator;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Sort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

import com.oneulmwohae.IntegrationTest;
import com.oneulmwohae.MutableClock;
import com.oneulmwohae.collect.CollectionRun;
import com.oneulmwohae.collect.CollectionRunRepository;
import com.oneulmwohae.collect.CollectionStatus;
import com.oneulmwohae.collect.ListingWriter;
import com.oneulmwohae.listing.ListingRepository;
import com.oneulmwohae.listing.ListingStatus;
import com.oneulmwohae.listing.PriceSnapshotRepository;

/**
 * 마이리얼트립 수집이 도중에 실패했을 때: 받은 것은 남고, 다시 실행하면 멈춘 호출부터 이어 간다.
 *
 * <p>운영 설정(application.yml 의 호출 간격·상한·정렬·지역)을 그대로 쓰고, 마이리얼트립 서버만 가짜로 바꾼다.
 * 대기는 실제로 하지 않고 시계만 앞으로 돌려서 걸린 시간을 잰다.
 *
 * <p>한 번에 받아서 한 번에 저장하던 때 같은 가짜 서버로 잰 값 (2026-11-23):
 * 끝까지 성공하면 호출 102회·21분 53초·166건. 마지막 호출에서 실패하면 저장 0건,
 * 51번째에서 끊기면 처음부터 102회를 다시 호출, 실패한 날은 가격 기록 0건.
 */
@IntegrationTest
class MyRealTripCollectJobTest {

    private static final Logger log = LoggerFactory.getLogger(MyRealTripCollectJobTest.class);

    /** 가짜 서버를 끝까지 수집했을 때. 한 번에 저장하던 때와 같아야 한다 */
    private static final int FULL_RUN_CALLS = 102;
    private static final int FULL_RUN_LISTINGS = 166;

    @Autowired JobRepository jobRepository;
    @Autowired JobOperator jobOperator;
    @Autowired PlatformTransactionManager transactionManager;
    @Autowired ListingWriter listingWriter;
    @Autowired ListingRepository listingRepository;
    @Autowired PriceSnapshotRepository snapshotRepository;
    @Autowired CollectionRunRepository runRepository;
    @Autowired MyRealTripProperties properties;
    @Autowired JdbcTemplate jdbc;
    @Autowired Clock clock;

    private final FakeMyRealTrip server = new FakeMyRealTrip();
    private MyRealTripCollectLauncher launcher;
    private Duration waited = Duration.ZERO;
    private LocalDate day;

    @BeforeEach
    void setUp() {
        jdbc.execute("TRUNCATE price_snapshot, listing_seen, listing, collection_run RESTART IDENTITY");
        jdbc.execute("""
                TRUNCATE batch_step_execution_context, batch_job_execution_context, batch_step_execution,
                         batch_job_execution_params, batch_job_execution, batch_job_instance""");
        Sleeper virtual = d -> {
            waited = waited.plus(d);
            ((MutableClock) clock).advance(d);
        };
        MyRealTripPageReader reader = new MyRealTripPageReader(server, properties, virtual, clock);
        Job job = new MyRealTripCollectJob(jobRepository, transactionManager, reader, listingWriter, clock).build();
        launcher = newLauncher(job);
        day = LocalDate.now(clock);
    }

    @Test
    void 끝까지_성공하면_한_번에_저장하던_때와_같은_결과가_나온다() {
        JobExecution execution = launcher.run(day);

        assertThat(execution.getStatus()).isEqualTo(BatchStatus.COMPLETED);
        assertThat(server.calls).isEqualTo(FULL_RUN_CALLS);
        assertThat(listingRepository.count()).isEqualTo(FULL_RUN_LISTINGS);
        CollectionRun run = lastRun();
        assertThat(run.getStatus()).isEqualTo(CollectionStatus.SUCCESS);
        assertThat(run.getFetchedCount()).isEqualTo(FULL_RUN_LISTINGS);
        assertThat(run.getCreatedCount()).isEqualTo(FULL_RUN_LISTINGS);
        assertThat(run.getJobExecutionId()).isEqualTo(execution.getId());
        log.info("[성공] 호출 {}회, 소요 {}, 저장 {}건", server.calls, format(waited), run.getCreatedCount());
    }

    @Test
    void 마지막_호출에서_실패해도_그때까지_받은_것은_저장되고_다시_실행하면_그_호출만_한다() {
        server.failAt(FULL_RUN_CALLS, new McpException("HTTP 503"));

        JobExecution failed = launcher.run(day);

        assertThat(failed.getStatus()).isEqualTo(BatchStatus.FAILED);
        assertThat(listingRepository.count()).isEqualTo(FULL_RUN_LISTINGS);   // 받은 것은 전부 남는다
        CollectionRun failedRun = lastRun();
        assertThat(failedRun.getStatus()).isEqualTo(CollectionStatus.FAILED);
        assertThat(failedRun.getMessage()).contains("HTTP 503");
        assertThat(failedRun.getCreatedCount()).isEqualTo(FULL_RUN_LISTINGS);

        server.reset();
        waited = Duration.ZERO;
        JobExecution resumed = launcher.run(day);

        assertThat(resumed.getStatus()).isEqualTo(BatchStatus.COMPLETED);
        assertThat(server.calls).isEqualTo(1);
        assertThat(lastRun().getStatus()).isEqualTo(CollectionStatus.SUCCESS);
        assertThat(lastRun().getFetchedCount()).isEqualTo(FULL_RUN_LISTINGS);
        log.info("[마지막 호출 실패] 저장 {}건 유지, 재실행 호출 {}회·{}", FULL_RUN_LISTINGS, server.calls, format(waited));
    }

    @Test
    void 호출_제한으로_중간에_끊기면_다시_실행할_때_끊긴_호출부터_이어_간다() {
        launcher.run(day);                                   // 어제 수집은 정상
        long yesterdaySnapshots = snapshotRepository.count();
        nextDay();

        int failAt = FULL_RUN_CALLS / 2;
        server.failFrom(failAt, new RateLimitedException(Duration.ofSeconds(60)));
        JobExecution failed = launcher.run(day);
        Duration wasted = waited;

        assertThat(failed.getStatus()).isEqualTo(BatchStatus.FAILED);
        assertThat(lastRun().getStatus()).isEqualTo(CollectionStatus.FAILED);
        // 끝까지 못 갔으므로 아직 아무것도 만료시키지 않는다
        assertThat(listingRepository.findAll()).allMatch(l -> l.getStatus() == ListingStatus.ACTIVE);

        server.reset();
        waited = Duration.ZERO;
        JobExecution resumed = launcher.run(day);

        assertThat(resumed.getStatus()).isEqualTo(BatchStatus.COMPLETED);
        assertThat(server.calls).isEqualTo(FULL_RUN_CALLS - failAt + 1);
        CollectionRun run = lastRun();
        assertThat(run.getStatus()).isEqualTo(CollectionStatus.SUCCESS);
        assertThat(run.getFetchedCount()).isEqualTo(FULL_RUN_LISTINGS);
        // 실패 전에 저장한 상품이 '이번에 안 보인 상품'으로 만료되면 안 된다
        assertThat(run.getExpiredCount()).isZero();
        assertThat(listingRepository.findAll()).allMatch(l -> l.getStatus() == ListingStatus.ACTIVE);
        assertThat(snapshotRepository.count()).isEqualTo(yesterdaySnapshots);   // 가격이 그대로라 이력도 그대로
        log.info("[중간 실패 후 재실행] {}회 중 {}회째부터 호출 제한 → 실패까지 {}, 재실행 {}회·{}",
                FULL_RUN_CALLS, failAt, format(wasted), server.calls, format(waited));
    }

    @Test
    void 실패한_날에도_실패_전까지_받은_가격은_기록된다() {
        launcher.run(day);
        long yesterdaySnapshots = snapshotRepository.count();
        nextDay();

        // 모든 상품 가격이 내렸는데 마지막 호출에서 실패
        server.priceOff = 2_000;
        server.failAt(FULL_RUN_CALLS, new McpException("HTTP 503"));
        JobExecution failed = launcher.run(day);

        assertThat(failed.getStatus()).isEqualTo(BatchStatus.FAILED);
        assertThat(snapshotRepository.count()).isEqualTo(yesterdaySnapshots + FULL_RUN_LISTINGS);
        Long dropped = jdbc.queryForObject("SELECT count(*) FROM listing WHERE price_dropped_at IS NOT NULL", Long.class);
        assertThat(dropped).isEqualTo(FULL_RUN_LISTINGS);
        log.info("[실패한 날 가격 기록] 가격이 내린 상품 {}개 중 {}개 기록", FULL_RUN_LISTINGS, dropped);
    }

    @Test
    void 이미_끝난_날짜를_다시_실행하면_아무것도_하지_않는다() {
        launcher.run(day);
        server.reset();

        assertThat(launcher.run(day)).isNull();
        assertThat(server.calls).isZero();
        assertThat(runRepository.count()).isEqualTo(1);
    }

    @Test
    void 수집_도중_앱이_내려가서_도는_중으로_남은_실행을_정리하면_이어서_할_수_있다() {
        int failAt = FULL_RUN_CALLS / 2;
        server.failAt(failAt, new McpException("연결 끊김"));
        JobExecution killed = launcher.run(day);
        // 앱이 죽으면 실패로 마무리하지 못하고 '도는 중'으로 남는다
        jdbc.update("UPDATE batch_job_execution SET status = 'STARTED', end_time = NULL WHERE job_execution_id = ?", killed.getId());
        jdbc.update("UPDATE batch_step_execution SET status = 'STARTED', end_time = NULL WHERE job_execution_id = ?", killed.getId());
        server.reset();

        assertThat(launcher.run(day)).isNull();              // 도는 중이라고 보고 시작하지 않는다
        assertThat(server.calls).isZero();
        // 진행 기록이 방금 전이라 아직은 죽었는지 살아 있는지 모른다. 다른 인스턴스가 돌리는 중일 수 있으니 두다
        assertThat(launcher.recoverInterrupted()).isEmpty();

        silentFor(killed.getId(), staleAfter().plusMinutes(1)); // 기준 시간이 지나도록 진행 기록이 없다
        assertThat(launcher.recoverInterrupted()).containsExactly(day);
        JobExecution resumed = launcher.run(day);

        assertThat(resumed.getStatus()).isEqualTo(BatchStatus.COMPLETED);
        assertThat(server.calls).isEqualTo(FULL_RUN_CALLS - failAt + 1);
        assertThat(listingRepository.count()).isEqualTo(FULL_RUN_LISTINGS);
        assertThat(lastRun().getExpiredCount()).isZero();
    }

    /**
     * 읽던 검색을 2쪽부터 이어 읽던 때 같은 가짜 서버로 잰 값 (2026-11-24): 2쪽에 있던 상품이 재시작 전에 1쪽으로 올라가면
     * 그 상품은 어느 쪽에서도 읽히지 않는다. 상한에 잘리는 카테고리(ticket·activity·tour)는 정렬·지역 검색이 같은 상품을
     * 다시 찾아 줘서 10개 중 0~1개만 만료됐고, 한 번에 다 읽히는 class 는 다시 찾아 줄 검색이 없어 2개 중 2개가 만료됐다.
     * 수집은 성공으로 기록됐다. 지금은 읽던 검색을 1쪽부터 다시 읽는다.
     */
    @Test
    void 실패와_재시작_사이에_검색_순위가_바뀌어도_판매_중인_상품이_만료되지_않는다() {
        launcher.run(day);                                   // 어제 수집은 정상
        int classSecondPage = 1 + server.trace.indexOf(server.trace.stream()
                .filter(c -> c.get("category").equals("class") && (int) c.get("page") == 2).findFirst().orElseThrow());
        nextDay();

        // 부산·class 검색의 1쪽만 받고 2쪽 호출에서 실패
        List<Integer> secondPage = server.defaultOrder("class").subList(10, 12);
        server.failAt(classSecondPage, new McpException("HTTP 503"));
        assertThat(launcher.run(day).getStatus()).isEqualTo(BatchStatus.FAILED);

        // 다시 실행하기 전에 순위가 바뀐다: 2쪽에 있던 상품이 1쪽으로 올라간다. 사라진 상품은 없다
        server.reset();
        server.promote(secondPage);
        JobExecution resumed = launcher.run(day);

        assertThat(resumed.getStatus()).isEqualTo(BatchStatus.COMPLETED);
        CollectionRun run = lastRun();
        assertThat(run.getFetchedCount()).isEqualTo(FULL_RUN_LISTINGS);
        assertThat(run.getExpiredCount()).isZero();
        assertThat(listingRepository.findAll()).allMatch(l -> l.getStatus() == ListingStatus.ACTIVE);
        // 읽던 검색만 처음부터: 1쪽 한 번을 더 호출한다
        assertThat(server.calls).isEqualTo(FULL_RUN_CALLS - classSecondPage + 2);
    }

    @Test
    void 순위가_바뀐_뒤_처음부터_다시_읽으면_만료되는_상품이_없다() {
        launcher.run(day);
        nextDay();

        server.promote(server.defaultOrder("ticket").subList(10, 20));
        JobExecution execution = launcher.run(day);

        assertThat(execution.getStatus()).isEqualTo(BatchStatus.COMPLETED);
        assertThat(lastRun().getFetchedCount()).isEqualTo(FULL_RUN_LISTINGS);
        assertThat(lastRun().getExpiredCount()).isZero();
    }

    /**
     * 배포 중에는 새 인스턴스가 뜰 때 옛 인스턴스가 아직 수집 중일 수 있다.
     * 앱이 뜰 때 '도는 중'인 실행을 전부 죽은 것으로 보던 때(2026-12-02, 같은 가짜 서버): 새 인스턴스 B 가 A 의 살아 있는 실행을
     * 실패로 바꾸고 이어서 93회를 호출해 끝냈고, A 는 다음 청크를 커밋하다 OptimisticLockingFailureException 으로
     * UNKNOWN 상태가 됐다(재시작할 수 없는 상태). 수집 기록에는 SUCCESS 뒤에 A 의 FAILED 가 남아 마지막 수집이 실패로 보였다.
     */
    @Test
    void 다른_인스턴스가_돌리고_있는_수집은_정리하지도_다시_시작하지도_않는다() throws Exception {
        CountDownLatch reached = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        server.pauseAt(10, reached, release);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        Future<JobExecution> a = pool.submit(() -> launcher.run(day));
        assertThat(reached.await(60, TimeUnit.SECONDS)).isTrue();
        // 판정의 전제: 배치는 청크를 커밋할 때마다 스텝 기록(last_updated, version)을 갱신한다. 9번 커밋했으면 9번 이상 갱신됐다
        Map<String, Object> step = jdbc.queryForMap(
                "SELECT commit_count, version, last_updated > start_time AS moved FROM batch_step_execution WHERE step_name = 'fetch'");
        assertThat(step.get("commit_count")).isEqualTo(9L);
        assertThat(((Number) step.get("version")).intValue()).isGreaterThanOrEqualTo(9);
        assertThat(step.get("moved")).isEqualTo(true);

        // 새 인스턴스 B 가 뜬다: 같은 DB, 자기 리더와 Job
        FakeMyRealTrip serverB = new FakeMyRealTrip();
        MyRealTripCollectLauncher launcherB = newLauncher(
                new MyRealTripCollectJob(jobRepository, transactionManager,
                        new MyRealTripPageReader(serverB, properties, d -> { }, clock), listingWriter, clock).build());

        assertThat(launcherB.recoverInterrupted()).isEmpty();
        assertThat(launcherB.run(day)).isNull();
        assertThat(serverB.calls).isZero();

        release.countDown();
        JobExecution execution = a.get(120, TimeUnit.SECONDS);
        pool.shutdown();

        assertThat(execution.getStatus()).isEqualTo(BatchStatus.COMPLETED);
        assertThat(server.calls).isEqualTo(FULL_RUN_CALLS);
        assertThat(runRepository.findAll()).singleElement()
                .satisfies(run -> assertThat(run.getStatus()).isEqualTo(CollectionStatus.SUCCESS));
        assertThat(jdbc.queryForList("SELECT status FROM batch_job_execution", String.class)).containsExactly("COMPLETED");
    }

    /**
     * 옛 인스턴스가 기준 시간보다 오래 멈췄다가(GC·네트워크) 깨어나는 경우. 새 인스턴스가 이미 넘겨받아 끝냈다.
     * 스텝 기록의 version 이 펜싱 토큰 역할을 한다: 옛 인스턴스의 다음 청크는 저장·진행 위치·version 갱신이 한 트랜잭션이라
     * 낙관적 잠금 충돌로 통째로 롤백된다. 물러나는 쪽은 수집 기록(실패)을 남기지 않는다 — 남기면 성공 뒤에 실패가 찍혀 마지막 수집이 실패로 보인다.
     */
    @Test
    void 오래_멈췄다_깨어난_옛_인스턴스는_커밋하지_못하고_기록도_남기지_않고_물러난다() throws Exception {
        CountDownLatch reached = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        server.pauseAt(10, reached, release);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        Future<JobExecution> a = pool.submit(() -> launcher.run(day));
        assertThat(reached.await(60, TimeUnit.SECONDS)).isTrue();
        long aId = jdbc.queryForObject("SELECT job_execution_id FROM batch_job_execution WHERE status = 'STARTED'", Long.class);
        silentFor(aId, staleAfter().plusMinutes(1));         // A 가 멈춘 채 기준 시간이 지났다

        FakeMyRealTrip serverB = new FakeMyRealTrip();
        MyRealTripCollectLauncher launcherB = newLauncher(
                new MyRealTripCollectJob(jobRepository, transactionManager,
                        new MyRealTripPageReader(serverB, properties, d -> { }, clock), listingWriter, clock).build());
        assertThat(launcherB.recoverInterrupted()).containsExactly(day);
        assertThat(launcherB.run(day).getStatus()).isEqualTo(BatchStatus.COMPLETED);

        release.countDown();                                 // A 가 깨어난다
        JobExecution late = a.get(120, TimeUnit.SECONDS);
        pool.shutdown();

        assertThat(late.getStatus()).isNotEqualTo(BatchStatus.COMPLETED);
        // A 의 10번째 청크는 커밋되지 않았다 (9번에서 멈춤)
        assertThat(jdbc.queryForObject("SELECT commit_count FROM batch_step_execution WHERE job_execution_id = ? AND step_name = 'fetch'",
                Long.class, aId)).isEqualTo(9L);
        assertThat(runRepository.findAll()).singleElement()
                .satisfies(run -> assertThat(run.getStatus()).isEqualTo(CollectionStatus.SUCCESS));
        assertThat(listingRepository.count()).isEqualTo(FULL_RUN_LISTINGS);
        assertThat(serverB.calls).isEqualTo(FULL_RUN_CALLS - 9);   // B 는 A 가 커밋한 9번 다음부터
    }

    /**
     * 시작 판정(같은 날짜가 이미 도는지)과 실행 기록 생성은 SERIALIZABLE 트랜잭션 하나라서 둘 다 통과하는 일은 없다.
     * 진 쪽이 받는 직렬화 실패(SQLSTATE 40001)를 오류로 던지던 때(2026-12-02): 20회 모두 한쪽이 PSQLException 으로 끝났다.
     */
    @Test
    void 같은_날짜를_두_인스턴스가_동시에_시작하면_하나만_돌고_다른_하나는_조용히_물러난다() throws Exception {
        int trials = 20;
        Map<String, Integer> outcomes = new TreeMap<>();
        for (int t = 0; t < trials; t++) {
            setUp();
            CyclicBarrier barrier = new CyclicBarrier(2);
            ExecutorService pool = Executors.newFixedThreadPool(2);
            List<FakeMyRealTrip> servers = List.of(new FakeMyRealTrip(), new FakeMyRealTrip());
            List<Future<String>> results = new ArrayList<>();
            for (FakeMyRealTrip srv : servers) {
                srv.delayMillis = 2;
                MyRealTripCollectLauncher l = newLauncher(new MyRealTripCollectJob(jobRepository, transactionManager,
                        new MyRealTripPageReader(srv, properties, d -> { }, clock), listingWriter, clock).build());
                results.add(pool.submit(() -> {
                    barrier.await();
                    try {
                        JobExecution e = l.run(day);
                        return e == null ? "거절" : e.getStatus().name();
                    } catch (Exception e) {
                        return "예외";
                    }
                }));
            }
            List<String> r = new ArrayList<>();
            for (Future<String> f : results) r.add(f.get(180, TimeUnit.SECONDS));
            pool.shutdown();
            r.sort(Comparator.naturalOrder());
            outcomes.merge(r + " 호출 " + (servers.get(0).calls + servers.get(1).calls), 1, Integer::sum);
        }
        log.info("[동시 시작] {}", outcomes);

        assertThat(outcomes).containsOnlyKeys("[COMPLETED, 거절] 호출 " + FULL_RUN_CALLS);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM batch_job_execution", Integer.class)).isEqualTo(1);
    }

    // --- helpers ---

    private Duration staleAfter() {
        return properties.maxChunkDuration().plus(MyRealTripConfig.STALE_MARGIN);
    }

    private MyRealTripCollectLauncher newLauncher(Job job) {
        return new MyRealTripCollectLauncher(jobOperator, jobRepository, job, clock, staleAfter());
    }

    /** 프로세스가 죽은 뒤 이만큼 시간이 흐른 것처럼, 그 실행의 마지막 진행 기록을 앞으로 당긴다 */
    private void silentFor(long jobExecutionId, Duration silence) {
        java.time.LocalDateTime past = java.time.LocalDateTime.now().minus(silence);
        jdbc.update("UPDATE batch_job_execution SET last_updated = ? WHERE job_execution_id = ?", past, jobExecutionId);
        jdbc.update("UPDATE batch_step_execution SET last_updated = ?, start_time = ? WHERE job_execution_id = ?",
                past, past, jobExecutionId);
    }

    private void nextDay() {
        ((MutableClock) clock).advance(Duration.ofDays(1));
        day = day.plusDays(1);
        server.reset();
        waited = Duration.ZERO;
    }

    private CollectionRun lastRun() {
        return runRepository.findAll(Sort.by("id")).getLast();
    }

    private static String format(Duration d) {
        return "%d분 %d초".formatted(d.toMinutes(), d.toSecondsPart());
    }

    /**
     * 확인된 제약을 흉내 낸 가짜 서버: 한 페이지 10개, 검색 하나당 20개까지만, 정렬에 따라 앞쪽 20개가 달라진다.
     * 상품 수는 운영에서 모이는 규모(150개 안팎)에 맞췄다.
     */
    private class FakeMyRealTrip implements McpClient {

        record Product(int id, String category, String area, int price, int reviewRank, int sellingRank) {
        }

        private final List<Product> products = new ArrayList<>();
        int calls;
        final List<Map<String, Object>> trace = new ArrayList<>();
        int servedProducts;
        int priceOff;
        /** 기본 정렬에서 맨 앞으로 올라온 상품 (순위 변동 흉내) */
        private List<Integer> promoted = List.of();
        private int failFrom = Integer.MAX_VALUE;
        private int failUntil = Integer.MAX_VALUE;
        private RuntimeException failure;

        FakeMyRealTrip() {
            String[] areas = {"해운대", "광안리", "기장", "서면", "남포", null, null};
            Map<String, Integer> sizes = Map.of("ticket", 70, "activity", 45, "tour", 30, "class", 12, "kids", 8, "spa_healing", 5);
            int id = 1000;
            for (Map.Entry<String, Integer> e : new java.util.TreeMap<>(sizes).entrySet()) {
                for (int i = 0; i < e.getValue(); i++, id++) {
                    products.add(new Product(id, e.getKey(), areas[id % areas.length],
                            10_000 + (id * 37 % 90) * 1_000, id * 7919 % 1000, id * 104729 % 1000));
                }
            }
        }

        void failAt(int call, RuntimeException e) {
            failFrom = call;
            failUntil = call;
            failure = e;
        }

        void failFrom(int call, RuntimeException e) {
            failFrom = call;
            failUntil = Integer.MAX_VALUE;
            failure = e;
        }

        void promote(List<Integer> ids) {
            promoted = List.copyOf(ids);
        }

        /** 지금 기본 정렬에서 이 카테고리 상품이 나오는 순서 */
        List<Integer> defaultOrder(String category) {
            return products.stream().filter(p -> p.category().equals(category))
                    .sorted(defaultOrder()).map(Product::id).toList();
        }

        private Comparator<Product> defaultOrder() {
            return Comparator.<Product>comparingInt(p -> promoted.contains(p.id()) ? 0 : 1).thenComparingInt(Product::id);
        }

        int delayMillis;
        private int pauseAt = -1;
        private java.util.concurrent.CountDownLatch pauseReached;
        private java.util.concurrent.CountDownLatch pauseRelease;

        void pauseAt(int call, java.util.concurrent.CountDownLatch reached, java.util.concurrent.CountDownLatch release) {
            pauseAt = call;
            pauseReached = reached;
            pauseRelease = release;
        }

        void reset() {
            calls = 0;
            servedProducts = 0;
            failFrom = Integer.MAX_VALUE;
            failUntil = Integer.MAX_VALUE;
        }

        @Override
        public String callTool(String name, Map<String, Object> args) {
            calls++;
            trace.add(args);
            if (delayMillis > 0) {
                try {
                    Thread.sleep(delayMillis);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            if (calls == pauseAt) {
                pauseReached.countDown();
                try {
                    pauseRelease.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            if (calls >= failFrom && calls <= failUntil) {
                throw failure;
            }
            String query = (String) args.get("query");
            String sort = (String) args.get("sort");
            int page = (int) args.get("page");

            Comparator<Product> order = sort == null ? defaultOrder()
                    : switch (sort) {
                        case "price_asc" -> Comparator.comparingInt(Product::price).thenComparingInt(Product::id);
                        case "review_score_desc" -> Comparator.comparingInt(Product::reviewRank);
                        default -> Comparator.comparingInt(Product::sellingRank);
                    };
            List<Product> found = products.stream()
                    .filter(p -> p.category().equals(args.get("category")))
                    .filter(p -> query.equals(properties.query()) || (p.area() != null && query.endsWith(" " + p.area())))
                    .sorted(order)
                    .limit(properties.resultCap())
                    .skip((page - 1) * 10L)
                    .limit(10)
                    .toList();
            if (found.isEmpty()) {
                return "{\"success\":true,\"pagination\":{\"totalCount\":0},\"products\":[]}";
            }
            servedProducts += found.size();
            StringBuilder children = new StringBuilder();
            for (Product p : found) {
                if (!children.isEmpty()) children.append(',');
                children.append("""
                        {"type":"ListViewItem","children":[
                          {"type":"Image","src":"https://img/%1$d.jpg"},
                          {"type":"Text","value":"상품 %1$d","weight":"bold"},
                          {"type":"Text","value":"%2$,d원~"},
                          {"type":"Button","label":"예약하기","onClickAction":{"url":"https://experiences.myrealtrip.com/products/%1$d"}}
                        ]}""".formatted(p.id(), p.price() - priceOff));
            }
            return "{\"widget\":{\"type\":\"ListView\",\"children\":[" + children + "]}}";
        }
    }
}
