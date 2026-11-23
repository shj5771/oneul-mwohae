package com.oneulmwohae.source.myrealtrip;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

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
        jdbc.execute("TRUNCATE price_snapshot, listing, collection_run RESTART IDENTITY");
        jdbc.execute("""
                TRUNCATE batch_step_execution_context, batch_job_execution_context, batch_step_execution,
                         batch_job_execution_params, batch_job_execution, batch_job_instance""");
        Sleeper virtual = d -> {
            waited = waited.plus(d);
            ((MutableClock) clock).advance(d);
        };
        MyRealTripPageReader reader = new MyRealTripPageReader(server, properties, virtual, clock);
        Job job = new MyRealTripCollectJob(jobRepository, transactionManager, reader, listingWriter, clock).build();
        launcher = new MyRealTripCollectLauncher(jobOperator, jobRepository, job, clock);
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

        assertThat(launcher.recoverInterrupted()).isEqualTo(1);
        JobExecution resumed = launcher.run(day);

        assertThat(resumed.getStatus()).isEqualTo(BatchStatus.COMPLETED);
        assertThat(server.calls).isEqualTo(FULL_RUN_CALLS - failAt + 1);
        assertThat(listingRepository.count()).isEqualTo(FULL_RUN_LISTINGS);
        assertThat(lastRun().getExpiredCount()).isZero();
    }

    // --- helpers ---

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
        int servedProducts;
        int priceOff;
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

        void reset() {
            calls = 0;
            servedProducts = 0;
            failFrom = Integer.MAX_VALUE;
            failUntil = Integer.MAX_VALUE;
        }

        @Override
        public String callTool(String name, Map<String, Object> args) {
            calls++;
            if (calls >= failFrom && calls <= failUntil) {
                throw failure;
            }
            String query = (String) args.get("query");
            String sort = (String) args.get("sort");
            int page = (int) args.get("page");

            Comparator<Product> order = sort == null ? Comparator.comparingInt(Product::id)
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
