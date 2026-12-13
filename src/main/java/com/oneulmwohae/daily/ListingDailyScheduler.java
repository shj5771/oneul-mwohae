package com.oneulmwohae.daily;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.oneulmwohae.collect.CollectionScheduler;

/**
 * 하루 한 번 상품 일일 기록. 같은 날 다시 불리면 실패한 곳부터 이어 가고, 이미 끝났으면 아무것도 안 한다.
 * 서버 2대가 모두 같은 시각에 부르지만 실제로 도는 것은 하나다 ({@link ListingDailyJob#run}).
 */
@Component
@ConditionalOnProperty(prefix = "oneulmwohae.daily", name = "enabled", havingValue = "true")
public class ListingDailyScheduler {

    private static final Logger log = LoggerFactory.getLogger(ListingDailyScheduler.class);

    private final ListingDailyJob job;
    private final Clock clock;

    public ListingDailyScheduler(ListingDailyJob job, Clock clock) {
        this.job = job;
        this.clock = clock;
    }

    @Scheduled(cron = "${oneulmwohae.daily.cron}", zone = CollectionScheduler.ZONE)
    public void run() {
        try {
            job.recoverInterrupted();
            job.run(today());
        } catch (Exception e) {
            log.error("상품 일일 기록 실패", e);
        }
    }

    /**
     * 오늘 기록이 중간에 멈췄으면 다음 날을 기다리지 않고 이어 간다. 멈추는 방식은 두 가지다.
     * <ul>
     *   <li>배포로 내려간 서버가 청크 경계에서 멈춤(STOPPED) — 바로 이어 간다</li>
     *   <li>서버가 예고 없이 죽어 '도는 중'으로 남음 — 진행 기록이 끊긴 지 stale-after 가 지나야 정리하고 이어 간다</li>
     * </ul>
     */
    @Scheduled(fixedDelayString = "${oneulmwohae.daily.watch-interval:1m}",
            initialDelayString = "${oneulmwohae.daily.watch-interval:1m}")
    public void resumeInterrupted() {
        try {
            List<LocalDate> recovered = job.recoverInterrupted();
            if (recovered.contains(today()) || job.stoppedOnShutdown(today())) {
                job.run(today());
            }
        } catch (Exception e) {
            log.error("상품 일일 기록 이어 가기 실패", e);
        }
    }

    private LocalDate today() {
        return LocalDate.now(clock.withZone(ZoneId.of(CollectionScheduler.ZONE)));
    }
}
