package com.oneulmwohae.collect;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.job.builder.JobBuilder;
import org.springframework.batch.core.job.parameters.JobParametersBuilder;
import org.springframework.batch.core.launch.JobOperator;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.step.Step;
import org.springframework.batch.core.step.builder.StepBuilder;
import org.springframework.batch.infrastructure.item.ItemReader;
import org.springframework.batch.infrastructure.item.ItemWriter;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

import com.oneulmwohae.IntegrationTest;
import com.oneulmwohae.MutableClock;
import com.oneulmwohae.collect.ListingWriter.Totals;
import com.oneulmwohae.listing.SourceType;

/**
 * 수집 건수가 하루 138건에서 수십만~수백만 건이 되면 지금 저장 경로({@link ListingWriter})가 어디서 느려지는지 잰다.
 * 평소 테스트에서는 돌지 않는다: {@code SCALE_ITEMS=200000 SCALE_CHUNKS=1000 SCALE_DAYS=5 SCALE_VARIANT=seen ./gradlew test --tests '*ScaleProbe*'}
 * <p>SCALE_VARIANT: current(이전 방식) · noindex · ff80 · noindex-ff80 · seen(지금 운영 방식)
 *
 * <p>첫날은 전부 새 상품, 둘째 날은 10%가 가격 변동·1%가 새 상품·1%가 사라진다.
 */
@IntegrationTest
@EnabledIfEnvironmentVariable(named = "SCALE_ITEMS", matches = "\\d+")
class ScaleProbe {

    private static final Logger log = LoggerFactory.getLogger(ScaleProbe.class);
    private static final SourceType SOURCE = SourceType.FRIP;

    @Autowired JobRepository jobRepository;
    @Autowired JobOperator jobOperator;
    @Autowired PlatformTransactionManager transactionManager;
    @Autowired ListingWriter listingWriter;
    @Autowired JdbcTemplate jdbc;
    @Autowired MutableClock clock;

    @Test
    void 건수를_늘리면_어디서_느려지는가() throws Exception {
        int items = Integer.parseInt(System.getenv("SCALE_ITEMS"));
        String chunks = System.getenv().getOrDefault("SCALE_CHUNKS", "10,100,1000");
        for (String c : chunks.split(",")) {
            int chunk = Integer.parseInt(c.trim());
            jdbc.execute("TRUNCATE price_snapshot, listing_seen, listing, collection_run RESTART IDENTITY");

            String variant = System.getenv().getOrDefault("SCALE_VARIANT", "current");
            jdbc.execute("DROP INDEX IF EXISTS idx_listing_source_status_seen");
            jdbc.execute("DROP INDEX IF EXISTS idx_listing_source_status");
            if (variant.contains("noindex")) {
                // last_seen_at 을 인덱스에서 뺀다 → 인덱스에 든 컬럼이 안 바뀌므로 HOT 갱신이 가능해진다
                jdbc.execute("CREATE INDEX idx_listing_source_status ON listing (source, status)");
            } else {
                jdbc.execute("CREATE INDEX idx_listing_source_status_seen ON listing (source, status, last_seen_at)");
            }
            jdbc.execute("ALTER TABLE listing SET (fillfactor = " + (variant.contains("ff") ? variant.replaceAll(".*ff(\\d+).*", "$1") : "100") + ")");
            // seen: 지금 운영 방식(확인 표시를 listing_seen 에). 그 밖은 이전 방식(상품 행에 표시)에 튜닝을 얹은 비교군
            listingWriter.setSeenInTable(variant.contains("seen"));
            log.info("[규모] 방식 {}", variant);
            jdbc.execute("SELECT pg_stat_reset()");
            Db before = db();
            Phase day1 = run("day1", chunk, 0, items, 1);
            Db afterDay1 = db();
            log.info("[규모] 청크 {} 첫날 DB: {}", chunk, afterDay1.since(before));
            clock.advance(Duration.ofDays(1));
            Phase day2 = run("day2", chunk, 0, items, 2);
            Db afterDay2 = db();
            log.info("[규모] 청크 {} 둘째날 DB: {}", chunk, afterDay2.since(afterDay1));
            clock.advance(Duration.ofDays(1));
            if (System.getenv("SCALE_DAYS") != null) {
                Db prev = afterDay2;
                for (int d = 3; d <= Integer.parseInt(System.getenv("SCALE_DAYS")); d++) {
                    Phase p = run("day" + d, chunk, 0, items, 3);
                    Db now = db();
                    log.info("[규모] 청크 {} {}일째(가격 변동 없음) 저장 {}s ({}건/s) DB: {}", chunk, d, p.writeSec(), p.rate(), now.since(prev));
                    prev = now;
                    clock.advance(Duration.ofDays(1));
                }
            }
            jdbc.queryForList("""
                    SELECT c.relname, pg_size_pretty(pg_relation_size(c.oid)) size
                      FROM pg_class c WHERE c.relname = 'listing' OR c.oid IN
                           (SELECT indexrelid FROM pg_index WHERE indrelid = 'listing'::regclass)
                     ORDER BY pg_relation_size(c.oid) DESC""")
                    .forEach(r -> log.info("[규모] 크기 {}", r));

            listingWriter.setSeenInTable(true);
            log.info("[규모] 건수 {} 청크 {} | 첫날 저장 {}s ({}건/s) 마무리 {}s | 둘째날 저장 {}s ({}건/s) 마무리 {}s 만료 {} | 상품 {} 이력 {}",
                    items, chunk, day1.writeSec(), day1.rate(), day1.finishSec(), day2.writeSec(), day2.rate(), day2.finishSec(),
                    day2.expired,
                    jdbc.queryForObject("SELECT count(*) FROM listing", Long.class),
                    jdbc.queryForObject("SELECT count(*) FROM price_snapshot", Long.class));
        }
    }

    private Phase run(String name, int chunk, int from, int count, int day) throws Exception {
        Instant startedAt = clock.instant();
        clock.advance(Duration.ofSeconds(1));
        AtomicInteger next = new AtomicInteger(from);
        int total = count;
        // 둘째 날부터: 뒤쪽 1%는 사라지고 그만큼 새 번호가 들어온다
        int skipFrom = day >= 2 ? total - total / 100 : Integer.MAX_VALUE;
        ItemReader<CollectedListing> reader = () -> {
            int i = next.getAndIncrement();
            if (i >= from + total) {
                return null;
            }
            int id = i >= skipFrom ? i + total / 100 : i;
            return item(id, day);
        };
        Totals[] totals = {Totals.ZERO};
        ItemWriter<CollectedListing> writer = c -> {
            List<CollectedListing> list = new ArrayList<>(c.getItems());
            totals[0] = totals[0].plus(listingWriter.upsert(SOURCE, list, startedAt));
        };
        Step step = new StepBuilder("save", jobRepository)
                .<CollectedListing, CollectedListing>chunk(chunk)
                .reader(reader)
                .writer(writer)
                .transactionManager(transactionManager)
                .build();
        Job job = new JobBuilder("scaleProbe", jobRepository).start(step).build();

        long t0 = System.nanoTime();
        JobExecution execution = jobOperator.start(job, new JobParametersBuilder()
                .addString("run", name + "-" + chunk + "-" + System.nanoTime()).toJobParameters());
        long t1 = System.nanoTime();
        if (!execution.getAllFailureExceptions().isEmpty()) {
            throw new IllegalStateException(execution.getAllFailureExceptions().getFirst());
        }
        CollectionRun finished = listingWriter.finish(SOURCE, startedAt, totals[0], execution.getId());
        long t2 = System.nanoTime();
        return new Phase(total, t1 - t0, t2 - t1, finished.getExpiredCount());
    }

    private static CollectedListing item(int id, int day) {
        int base = 5_000 + (id * 37 % 200) * 500;
        // 둘째 날: 10개 중 1개는 가격이 10% 내려간다
        int price = day == 2 && id % 10 == 0 ? base * 9 / 10 : base;
        return new CollectedListing("S" + id, "상품 " + id + " 입장권", "https://example.com/p/" + id,
                "https://example.com/i/" + id + ".jpg", "TICKET", price, base + 2_000,
                35.05 + (id % 1000) / 5000.0, 128.95 + (id % 997) / 4000.0, "부산 어딘가 " + (id % 500), null);
    }

    private Db db() {
        // 통계는 조금 늦게 반영된다
        jdbc.execute("SELECT pg_stat_force_next_flush()");
        try {
            Thread.sleep(700);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return jdbc.queryForObject("""
                SELECT n_tup_ins, n_tup_upd, n_tup_hot_upd,
                       pg_table_size('listing') + coalesce(pg_table_size(to_regclass('listing_seen')), 0) t,
                       pg_indexes_size('listing') + coalesce(pg_indexes_size(to_regclass('listing_seen')), 0) i,
                       pg_wal_lsn_diff(pg_current_wal_lsn(), '0/0') wal
                  FROM pg_stat_user_tables WHERE relname = 'listing'""",
                (r, n) -> new Db(r.getLong(1), r.getLong(2), r.getLong(3), r.getLong(4), r.getLong(5), r.getLong(6)));
    }

    private record Db(long ins, long upd, long hot, long table, long indexes, long wal) {

        String since(Db b) {
            return "추가 %d 수정 %d (그중 HOT %d) | 테이블 %+dMB → %dMB, 인덱스 %+dMB → %dMB | WAL %dMB".formatted(
                    ins - b.ins, upd - b.upd, hot - b.hot, (table - b.table) >> 20, table >> 20,
                    (indexes - b.indexes) >> 20, indexes >> 20, (wal - b.wal) >> 20);
        }
    }

    private record Phase(int items, long writeNanos, long finishNanos, int expired) {

        String writeSec() {
            return "%.1f".formatted(writeNanos / 1e9);
        }

        String finishSec() {
            return "%.2f".formatted(finishNanos / 1e9);
        }

        long rate() {
            return Math.round(items / (writeNanos / 1e9));
        }
    }
}
