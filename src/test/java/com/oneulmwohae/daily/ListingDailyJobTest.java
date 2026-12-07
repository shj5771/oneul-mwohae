package com.oneulmwohae.daily;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Date;
import java.time.LocalDate;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import com.oneulmwohae.IntegrationTest;

@IntegrationTest
class ListingDailyJobTest {

    private static final int ITEMS = 2_500;

    @Autowired ListingDailyJob job;
    @Autowired JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        jdbc.execute("TRUNCATE price_snapshot, listing_seen, listing, collection_run, listing_daily, listing_daily_target RESTART IDENTITY");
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

    private List<Long> activeIds() {
        return jdbc.queryForList("SELECT id FROM listing WHERE status = 'ACTIVE' ORDER BY id", Long.class);
    }

    private List<Long> recorded(LocalDate day) {
        return jdbc.queryForList("SELECT listing_id FROM listing_daily WHERE day = ? ORDER BY listing_id", Long.class,
                Date.valueOf(day));
    }
}
