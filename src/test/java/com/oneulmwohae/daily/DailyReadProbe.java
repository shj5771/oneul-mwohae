package com.oneulmwohae.daily;

import java.sql.Connection;
import java.sql.SQLWarning;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.job.builder.JobBuilder;
import org.springframework.batch.core.job.parameters.JobParameters;
import org.springframework.batch.core.job.parameters.JobParametersBuilder;
import org.springframework.batch.core.launch.JobOperator;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.step.Step;
import org.springframework.batch.core.step.builder.StepBuilder;
import org.springframework.batch.infrastructure.item.ExecutionContext;
import org.springframework.batch.infrastructure.item.ItemStreamReader;
import org.springframework.batch.infrastructure.item.ItemWriter;
import org.springframework.batch.infrastructure.item.database.AbstractPagingItemReader;
import org.springframework.batch.infrastructure.item.database.Order;
import org.springframework.batch.infrastructure.item.database.builder.JdbcCursorItemReaderBuilder;
import org.springframework.batch.infrastructure.item.database.builder.JdbcPagingItemReaderBuilder;
import org.springframework.batch.infrastructure.repeat.RepeatStatus;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

import com.oneulmwohae.IntegrationTest;

/**
 * "판매 중 상품 전부를 하루 한 번씩" 기록하는 배치를 네 가지 읽기 방식으로 돌려, 데이터가 바뀌는 상황에서 누락·중복과
 * 서비스 표의 VACUUM 이 어떻게 되는지 잰다. 평소 테스트에서는 돌지 않는다:
 * {@code DAILY_PROBE=200000 ./gradlew test --tests '*DailyReadProbe*' -i}
 * <ul>
 *   <li>재시작: 절반 기록 뒤 실패 → 그사이 판매 종료 1%·재판매 0.6%·신규 0.4% → 같은 파라미터로 재시작</li>
 *   <li>동시 변경: 실패 없이 도는 동안 같은 양의 변경을 100번에 나눠 넣고, 자주 갱신되는 서비스 표(조회수 100행)를
 *       초당 약 2천 번 갱신하며 2초마다 VACUUM VERBOSE 로 "죽었지만 아직 못 치우는 행"을 센다</li>
 * </ul>
 * 기준 = 배치 시작 시각에 판매 중(ACTIVE)이던 상품. 변경은 고정 시드라 네 방식이 같은 변경을 받는다.
 */
@IntegrationTest
@EnabledIfEnvironmentVariable(named = "DAILY_PROBE", matches = "\\d+")
class DailyReadProbe {

    private static final Logger log = LoggerFactory.getLogger(DailyReadProbe.class);
    private static final int CHUNK = 1000;
    private static final int BURSTS = 100;
    private static final int HOT_ROWS = 100;
    private static final Pattern VACUUM_TUPLES =
            Pattern.compile("tuples: (\\d+) removed, (\\d+) remain, (\\d+) are dead but not yet removable");

    enum Variant {
        CURSOR("커서 JdbcCursorItemReader"),
        OFFSET("OFFSET 페이징 (JpaPagingItemReader 방식)"),
        KEYSET("키셋 페이징 JdbcPagingItemReader"),
        FIXED("대상 ID 고정 + 키셋");

        final String label;

        Variant(String label) {
            this.label = label;
        }
    }

    @Autowired JobRepository jobRepository;
    @Autowired JobOperator jobOperator;
    @Autowired PlatformTransactionManager transactionManager;
    @Autowired DataSource dataSource;
    @Autowired JdbcTemplate jdbc;

    private final ExecutorService service = Executors.newSingleThreadExecutor();
    private long nextNew;

    @Test
    void 읽기_방식별_누락_중복과_VACUUM() throws Exception {
        int n = Integer.parseInt(System.getenv("DAILY_PROBE"));
        List<Variant> variants = Arrays.stream(System.getenv().getOrDefault("DAILY_VARIANTS", "CURSOR,OFFSET,KEYSET,FIXED")
                .split(",")).map(String::trim).map(Variant::valueOf).toList();
        jdbc.execute("CREATE TABLE IF NOT EXISTS probe_written (listing_id BIGINT NOT NULL)");
        jdbc.execute("CREATE TABLE IF NOT EXISTS probe_ref (listing_id BIGINT PRIMARY KEY)");

        List<String> lines = new ArrayList<>();
        for (Variant v : variants) {
            lines.add(restart(v, n, "판매 종료가 많을 때", n / 100, n * 6 / 1000));
        }
        for (Variant v : variants) {
            lines.add(restart(v, n, "재판매가 많을 때", n * 4 / 1000, n / 100));
        }
        for (Variant v : variants) {
            lines.add(concurrent(v, n));
        }
        log.info("[일일기록] 상품 {}건 (판매 중 90%), 청크·페이지 {}", n, CHUNK);
        lines.forEach(l -> log.info("[일일기록] {}", l));
        service.shutdownNow();
    }

    // ---- 시나리오 ----

    private String restart(Variant v, int n, String label, int expire, int revive) throws Exception {
        reset(n);
        LocalDate day = LocalDate.of(2026, 12, 1);
        JobParameters params = params("restart", v, day);
        long ref = refSize();
        AtomicLong written = new AtomicLong();
        AtomicLong failAt = new AtomicLong(ref / 2 / CHUNK * CHUNK);

        long t0 = System.nanoTime();
        JobExecution first = jobOperator.start(job(v, day, reader(v, day), writer(written, failAt)), params);
        check(first, BatchStatus.FAILED);
        // 실패와 재시작 사이에 수집이 한 번 돌았다고 본다
        Churn between = churn(new Random(7), expire, revive, n * 4 / 1000);
        JobExecution second = jobOperator.start(job(v, day, reader(v, day), writer(written, failAt)), params);
        check(second, BatchStatus.COMPLETED);
        double sec = (System.nanoTime() - t0) / 1e9;
        return "재시작(%s) | %-34s | %s | 사이 변경 %s | %.1fs".formatted(label, v.label, measure(), between, sec);
    }

    private String concurrent(Variant v, int n) throws Exception {
        reset(n);
        resetHot();
        LocalDate day = LocalDate.of(2026, 12, 2);
        long ref = refSize();
        Random rnd = new Random(11);
        Churn total = new Churn();
        long every = Math.max(1, ref / BURSTS);
        Runnable burst = () -> total.add(churn(rnd, n / 100 / BURSTS, n * 6 / 1000 / BURSTS, n * 4 / 1000 / BURSTS));

        Load load = new Load();
        long sizeBefore = hotSize();
        load.start();
        long t0 = System.nanoTime();
        JobExecution execution = jobOperator.start(
                job(v, day, new ChurningReader(reader(v, day), every, () -> onService(burst)), slow(writer(new AtomicLong(), new AtomicLong()))),
                params("concurrent", v, day));
        double sec = (System.nanoTime() - t0) / 1e9;
        load.stop();
        check(execution, BatchStatus.COMPLETED);
        long sizeAfter = hotSize();
        return "동시변경 | %-34s | %s | 도중 변경 %s | %.1fs | 서비스 표: 못 치운 죽은 행 최대 %,d (가장 오래 붙잡힌 xmin %,d 트랜잭션 전), 크기 %,dKB → %,dKB, PK 조회 p99 %,dµs, 전체 합계 쿼리 %.1fms → %.1fms, 갱신 %,d회(%,d/s)"
                .formatted(v.label, measure(), total, sec, load.maxNotRemovable.get(), load.maxXminAge.get(), sizeBefore >> 10, sizeAfter >> 10,
                        load.p99LookupMicros(), load.firstScanMs, load.lastScanMs, load.updates.get(),
                        Math.round(load.updates.get() / sec));
    }

    // ---- 배치 ----

    private Job job(Variant v, LocalDate day, ItemStreamReader<Long> reader, ItemWriter<Long> writer) {
        Step record = new StepBuilder("record", jobRepository)
                .<Long, Long>chunk(CHUNK)
                .reader(reader)
                .writer(writer)
                .transactionManager(transactionManager)
                .build();
        JobBuilder builder = new JobBuilder("dailyProbe" + v, jobRepository);
        if (v != Variant.FIXED) {
            return builder.start(record).build();
        }
        Step fix = new StepBuilder("fixTargets", jobRepository)
                .tasklet((contribution, context) -> {
                    ListingDailyJob.fixTargets(jdbc, day);
                    return RepeatStatus.FINISHED;
                }, transactionManager)
                .build();
        return builder.start(fix).next(record).build();
    }

    private ItemStreamReader<Long> reader(Variant v, LocalDate day) throws Exception {
        return switch (v) {
            // PostgreSQL 은 자동 커밋을 끄고 fetchSize 를 줘야 결과를 나눠 받는다(아니면 전부 메모리로). 그동안 트랜잭션이 열려 있다
            case CURSOR -> new JdbcCursorItemReaderBuilder<Long>()
                    .name("cursor")
                    .dataSource(dataSource)
                    .sql("SELECT id FROM listing WHERE status = 'ACTIVE' ORDER BY id")
                    .rowMapper((rs, i) -> rs.getLong(1))
                    .fetchSize(CHUNK)
                    .connectionAutoCommit(false)
                    .build();
            case OFFSET -> new OffsetReader(jdbc, CHUNK);
            case KEYSET -> {
                var reader = new JdbcPagingItemReaderBuilder<Long>()
                        .name("keyset")
                        .dataSource(dataSource)
                        .selectClause("id")
                        .fromClause("listing")
                        .whereClause("status = 'ACTIVE'")
                        .sortKeys(Map.of("id", Order.ASCENDING))
                        .rowMapper((rs, i) -> rs.getLong(1))
                        .pageSize(CHUNK)
                        .build();
                reader.afterPropertiesSet();
                yield reader;
            }
            case FIXED -> ListingDailyJob.targetReader(dataSource, day, CHUNK);
        };
    }

    /** 받은 ID를 그대로 적는다 (중복을 막지 않아야 중복이 보인다). failAt 건 기록 뒤 한 번 실패한다. */
    private ItemWriter<Long> writer(AtomicLong written, AtomicLong failAt) {
        return chunk -> {
            long fail = failAt.get();
            if (fail > 0 && written.get() + chunk.size() > fail) {
                failAt.set(0);
                throw new IllegalStateException("의도한 실패 (" + written.get() + "건 기록 뒤)");
            }
            jdbc.update("INSERT INTO probe_written (listing_id) SELECT unnest(?::bigint[])",
                    (Object) chunk.getItems().toArray(Long[]::new));
            written.addAndGet(chunk.size());
        };
    }

    /** 건당 처리 시간(가격 이력 조회·계산 등)을 가정해 청크마다 그만큼 기다린다. DAILY_PROCESS_MICROS, 기본 500µs */
    private ItemWriter<Long> slow(ItemWriter<Long> writer) {
        long micros = Long.parseLong(System.getenv().getOrDefault("DAILY_PROCESS_MICROS", "500"));
        return chunk -> {
            writer.write(chunk);
            LockSupport.parkNanos(chunk.size() * micros * 1_000);
        };
    }

    private static JobParameters params(String scenario, Variant v, LocalDate day) {
        return new JobParametersBuilder()
                .addString("run", scenario + "-" + v + "-" + System.nanoTime())
                .addString("day", day.toString())
                .toJobParameters();
    }

    private static void check(JobExecution execution, BatchStatus expected) {
        if (execution.getStatus() != expected) {
            throw new IllegalStateException("예상 " + expected + ", 실제 " + execution.getStatus() + " "
                    + execution.getAllFailureExceptions());
        }
    }

    /** JpaPagingItemReader 와 같은 방식: page × pageSize 를 OFFSET 으로. 재시작하면 읽은 건수로 페이지를 계산한다. */
    static class OffsetReader extends AbstractPagingItemReader<Long> {

        private final JdbcTemplate jdbc;

        OffsetReader(JdbcTemplate jdbc, int pageSize) {
            this.jdbc = jdbc;
            setName("offset");
            setPageSize(pageSize);
        }

        @Override
        protected void doReadPage() {
            if (results == null) {
                results = new CopyOnWriteArrayList<>();
            } else {
                results.clear();
            }
            results.addAll(jdbc.queryForList("SELECT id FROM listing WHERE status = 'ACTIVE' ORDER BY id LIMIT ? OFFSET ?",
                    Long.class, getPageSize(), (long) getPage() * getPageSize()));
        }
    }

    /** every 건 읽을 때마다 (다음 건을 읽기 전에) 서비스 쪽 변경을 넣고 끝날 때까지 기다린다. 상태 저장은 원래 리더에 맡긴다. */
    static class ChurningReader implements ItemStreamReader<Long> {

        private final ItemStreamReader<Long> delegate;
        private final long every;
        private final Runnable churn;
        private long count;

        ChurningReader(ItemStreamReader<Long> delegate, long every, Runnable churn) {
            this.delegate = delegate;
            this.every = every;
            this.churn = churn;
        }

        @Override
        public Long read() throws Exception {
            if (count > 0 && count % every == 0) {
                churn.run();
            }
            Long id = delegate.read();
            if (id != null) {
                count++;
            }
            return id;
        }

        @Override
        public void open(ExecutionContext context) {
            delegate.open(context);
        }

        @Override
        public void update(ExecutionContext context) {
            delegate.update(context);
        }

        @Override
        public void close() {
            delegate.close();
        }
    }

    // ---- 서비스 쪽 변경 ----

    /** 배치 트랜잭션과 섞이지 않게 다른 스레드(다른 커넥션, 자동 커밋)에서 돌린다. */
    private void onService(Runnable task) {
        try {
            service.submit(task).get();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** 무작위(고정 시드)로 판매 종료·재판매·신규 등록. 고른 후보 중 상태가 맞는 것만 바뀐다. */
    private Churn churn(Random rnd, int expire, int revive, int insert) {
        long maxId = jdbc.queryForObject("SELECT max(id) FROM listing", Long.class);
        int expired = flip(rnd, maxId, expire, 4, "ACTIVE", "EXPIRED");
        int revived = flip(rnd, maxId, revive, 40, "EXPIRED", "ACTIVE");
        int inserted = jdbc.update("""
                INSERT INTO listing (source, external_id, title, url, category, price, status, content_hash,
                                     first_seen_at, last_seen_at, updated_at)
                SELECT 'FRIP', 'N' || g, '새 상품 ' || g, 'https://example.com/n/' || g, 'TICKET', 10000, 'ACTIVE',
                       md5('n' || g), now(), now(), now()
                  FROM generate_series(?::bigint, ?::bigint) g""", nextNew + 1, nextNew + insert);
        nextNew += insert;
        return new Churn(expired, revived, inserted);
    }

    private int flip(Random rnd, long maxId, int count, int spread, String from, String to) {
        if (count <= 0) {
            return 0;
        }
        Long[] candidates = rnd.longs((long) count * spread, 1, maxId + 1).boxed().toArray(Long[]::new);
        return jdbc.update("""
                UPDATE listing SET status = ?, updated_at = now()
                 WHERE id IN (SELECT id FROM listing WHERE id = ANY(?) AND status = ?
                               ORDER BY array_position(?::bigint[], id) LIMIT ?)""",
                to, candidates, from, candidates, count);
    }

    static final class Churn {
        int expired;
        int revived;
        int inserted;

        Churn() {
        }

        Churn(int expired, int revived, int inserted) {
            this.expired = expired;
            this.revived = revived;
            this.inserted = inserted;
        }

        synchronized void add(Churn c) {
            expired += c.expired;
            revived += c.revived;
            inserted += c.inserted;
        }

        @Override
        public String toString() {
            return "종료 %,d·재판매 %,d·신규 %,d".formatted(expired, revived, inserted);
        }
    }

    // ---- 서비스 표 부하와 VACUUM 관찰 ----

    private void resetHot() {
        jdbc.execute("DROP TABLE IF EXISTS probe_hot");
        // 자동 VACUUM 을 끄고 Load 가 2초마다 직접 돌린다 (관찰 시점을 맞추려고)
        jdbc.execute("CREATE TABLE probe_hot (id INT PRIMARY KEY, views BIGINT NOT NULL) WITH (autovacuum_enabled = false)");
        jdbc.update("INSERT INTO probe_hot SELECT g, 0 FROM generate_series(1, ?) g", HOT_ROWS);
        jdbc.execute("VACUUM probe_hot");
    }

    private long hotSize() {
        return jdbc.queryForObject("SELECT pg_relation_size('probe_hot')", Long.class);
    }

    /** 조회수 갱신(초당 약 2천), PK 조회 지연 표본, 전체 합계 쿼리 시간, 2초마다 VACUUM VERBOSE. */
    private class Load {

        final AtomicBoolean running = new AtomicBoolean();
        final AtomicLong updates = new AtomicLong();
        final AtomicLong maxNotRemovable = new AtomicLong();
        final AtomicLong maxXminAge = new AtomicLong();
        final List<Long> lookupNanos = Collections.synchronizedList(new ArrayList<>());
        volatile double firstScanMs = -1;
        volatile double lastScanMs;
        final List<Thread> threads = new ArrayList<>();

        void start() {
            running.set(true);
            threads.add(Thread.ofPlatform().start(() -> {
                Random r = new Random(3);
                while (running.get()) {
                    jdbc.update("UPDATE probe_hot SET views = views + 1 WHERE id = ?", r.nextInt(HOT_ROWS) + 1);
                    updates.incrementAndGet();
                    LockSupport.parkNanos(400_000);
                }
            }));
            threads.add(Thread.ofPlatform().start(() -> {
                Random r = new Random(5);
                int i = 0;
                while (running.get()) {
                    long t = System.nanoTime();
                    jdbc.queryForObject("SELECT views FROM probe_hot WHERE id = ?", Long.class, r.nextInt(HOT_ROWS) + 1);
                    lookupNanos.add(System.nanoTime() - t);
                    if (i++ % 200 == 0) {
                        long s = System.nanoTime();
                        jdbc.queryForObject("SELECT sum(views) FROM probe_hot", Long.class);
                        double ms = (System.nanoTime() - s) / 1e6;
                        if (firstScanMs < 0) {
                            firstScanMs = ms;
                        }
                        lastScanMs = ms;
                    }
                    LockSupport.parkNanos(2_000_000);
                }
            }));
            threads.add(Thread.ofPlatform().start(() -> {
                try (Connection c = dataSource.getConnection()) {
                    c.setAutoCommit(true);
                    while (running.get()) {
                        try (Statement s = c.createStatement(); var rs = s.executeQuery(
                                "SELECT coalesce(max(age(backend_xmin)), 0) FROM pg_stat_activity WHERE pid <> pg_backend_pid()")) {
                            rs.next();
                            maxXminAge.accumulateAndGet(rs.getLong(1), Math::max);
                        }
                        vacuum(c);
                        LockSupport.parkNanos(2_000_000_000L);
                    }
                    vacuum(c);
                } catch (Exception e) {
                    log.warn("VACUUM 관찰 실패", e);
                }
            }));
        }

        private void vacuum(Connection c) throws Exception {
            try (Statement s = c.createStatement()) {
                s.execute("VACUUM (VERBOSE) probe_hot");
                for (SQLWarning w = s.getWarnings(); w != null; w = w.getNextWarning()) {
                    Matcher m = VACUUM_TUPLES.matcher(w.getMessage());
                    if (m.find()) {
                        maxNotRemovable.accumulateAndGet(Long.parseLong(m.group(3)), Math::max);
                    }
                }
            }
        }

        void stop() throws InterruptedException {
            running.set(false);
            for (Thread t : threads) {
                t.join();
            }
        }

        long p99LookupMicros() {
            List<Long> sorted;
            synchronized (lookupNanos) {
                sorted = new ArrayList<>(lookupNanos);
            }
            if (sorted.isEmpty()) {
                return -1;
            }
            Collections.sort(sorted);
            return sorted.get((int) Math.min(sorted.size() - 1, Math.ceil(sorted.size() * 0.99) - 1)) / 1000;
        }
    }

    // ---- 준비와 측정 ----

    private void reset(int n) {
        jdbc.execute("TRUNCATE price_snapshot, listing_seen, listing, collection_run, listing_daily, listing_daily_target, listing_daily_fix, "
                + "probe_written, probe_ref RESTART IDENTITY");
        jdbc.update("""
                INSERT INTO listing (source, external_id, title, url, category, price, status, content_hash,
                                     first_seen_at, last_seen_at, updated_at)
                SELECT 'FRIP', 'P' || g, '상품 ' || g, 'https://example.com/p/' || g, 'TICKET', 5000 + (g * 37 % 200) * 500,
                       CASE WHEN g % 10 = 0 THEN 'EXPIRED' ELSE 'ACTIVE' END, md5(g::text), now(), now(), now()
                  FROM generate_series(1, ?) g""", n);
        jdbc.execute("ANALYZE listing");
        jdbc.execute("INSERT INTO probe_ref SELECT id FROM listing WHERE status = 'ACTIVE'");
        nextNew = 0;
    }

    private long refSize() {
        return jdbc.queryForObject("SELECT count(*) FROM probe_ref", Long.class);
    }

    private String measure() {
        return jdbc.queryForObject("""
                WITH w AS (SELECT listing_id, count(*) c FROM probe_written GROUP BY listing_id)
                SELECT (SELECT count(*) FROM probe_ref),
                       (SELECT count(*) FROM probe_written),
                       (SELECT count(*) FROM w),
                       (SELECT count(*) FROM probe_ref r JOIN listing l ON l.id = r.listing_id
                         WHERE l.status = 'ACTIVE' AND NOT EXISTS (SELECT 1 FROM w WHERE w.listing_id = r.listing_id)),
                       (SELECT count(*) FROM probe_ref r JOIN listing l ON l.id = r.listing_id
                         WHERE l.status = 'EXPIRED' AND NOT EXISTS (SELECT 1 FROM w WHERE w.listing_id = r.listing_id)),
                       (SELECT count(*) FROM w WHERE NOT EXISTS (SELECT 1 FROM probe_ref r WHERE r.listing_id = w.listing_id))""",
                (rs, i) -> "기준 %,d | 기록 %,d (고유 %,d) | 그대로 판매 중인데 빠짐 %,d | 판매 종료로 빠짐 %,d | 중복 %,d | 기준 이후 상품 %,d"
                        .formatted(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4), rs.getLong(5),
                                rs.getLong(2) - rs.getLong(3), rs.getLong(6)));
    }
}
