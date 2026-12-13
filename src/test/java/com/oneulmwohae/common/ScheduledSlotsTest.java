package com.oneulmwohae.common;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.support.CronExpression;

import com.oneulmwohae.IntegrationTest;

/** 서버 여러 대가 같은 cron 으로 깨어나도 배치가 아닌 스케줄 작업은 회차마다 한 대만 돈다. */
@IntegrationTest
class ScheduledSlotsTest {

    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    private static final String HOURLY_15 = "0 15 * * * *";

    @Autowired JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        jdbc.execute("TRUNCATE scheduled_slot");
    }

    /** 블루그린 전환 중에는 서버 2대 × 색 2개 = 인스턴스 4개가 같은 순간에 깨어난다 */
    @Test
    void 인스턴스_네_개가_같은_회차에_동시에_깨어나면_한_개만_맡는다() throws Exception {
        Clock at = Clock.fixed(Instant.parse("2026-12-07T19:15:00.003Z"), SEOUL); // 한국 시간 04:15
        List<String> names = List.of("app-a-blue", "app-b-blue", "app-a-green", "app-b-green");
        int trials = 50;
        for (int t = 0; t < trials; t++) {
            setUp();
            CyclicBarrier barrier = new CyclicBarrier(names.size());
            ExecutorService pool = Executors.newFixedThreadPool(names.size());
            List<Future<Boolean>> results = new ArrayList<>();
            for (String name : names) {
                ScheduledSlots slots = new ScheduledSlots(jdbc, at, name);
                results.add(pool.submit(() -> {
                    barrier.await();
                    return slots.claim("matching", HOURLY_15, SEOUL);
                }));
            }
            int claimed = 0;
            for (Future<Boolean> f : results) if (f.get(10, TimeUnit.SECONDS)) claimed++;
            pool.shutdown();
            assertThat(claimed).isEqualTo(1);
        }
    }

    /**
     * 스케줄러 스레드가 하나라, 37분짜리 마이리얼트립 수집이 돌고 있던 서버는 04:15 매칭을 05:07 에야 시작한다.
     * 깨어난 시각(05:07)으로 회차를 정하면 다른 서버가 04:15 에 이미 한 매칭을 또 한다. 예정 시각(04:15)으로 정하면 건너뛴다.
     */
    @Test
    void 늦게_깨어난_서버도_예정_시각으로_회차를_계산해서_두_번_돌지_않는다() {
        ScheduledSlots onTime = new ScheduledSlots(jdbc, Clock.fixed(Instant.parse("2026-12-07T19:15:00Z"), SEOUL), "app-a");
        ScheduledSlots late = new ScheduledSlots(jdbc, Clock.fixed(Instant.parse("2026-12-07T20:07:30Z"), SEOUL), "app-b");

        assertThat(onTime.claim("matching", HOURLY_15, SEOUL)).isTrue();
        assertThat(late.claim("matching", HOURLY_15, SEOUL)).isFalse();

        ScheduledSlots nextHour = new ScheduledSlots(jdbc, Clock.fixed(Instant.parse("2026-12-07T20:15:00Z"), SEOUL), "app-b");
        assertThat(nextHour.claim("matching", HOURLY_15, SEOUL)).as("다음 회차는 새로 맡는다").isTrue();
    }

    @Test
    void 예정_시각보다_조금_일찍_깨어나도_그_회차로_본다() {
        CronExpression cron = CronExpression.parse(HOURLY_15);
        ZonedDateTime early = ZonedDateTime.of(2026, 12, 8, 4, 14, 59, 998_000_000, SEOUL);
        ZonedDateTime late = ZonedDateTime.of(2026, 12, 8, 4, 15, 0, 40_000_000, SEOUL);

        assertThat(ScheduledSlots.scheduledTime(cron, early))
                .isEqualTo(ScheduledSlots.scheduledTime(cron, late))
                .isEqualTo(ZonedDateTime.of(2026, 12, 8, 4, 15, 0, 0, SEOUL).toInstant());
    }

    @Test
    void 작업이_다르면_같은_시각이라도_각자_맡는다() {
        ScheduledSlots slots = new ScheduledSlots(jdbc, Clock.fixed(Instant.parse("2026-12-07T18:00:00Z"), SEOUL), "app-a");

        assertThat(slots.claim("collect:TOURAPI", "0 0 */3 * * *", SEOUL)).isTrue();
        assertThat(slots.claim("matching", "0 0 * * * *", SEOUL)).isTrue();
    }
}
