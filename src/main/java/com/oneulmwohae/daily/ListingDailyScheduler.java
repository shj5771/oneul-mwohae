package com.oneulmwohae.daily;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.oneulmwohae.collect.CollectionScheduler;

/** 하루 한 번 상품 일일 기록. 같은 날 다시 불리면 실패한 곳부터 이어 가고, 이미 끝났으면 아무것도 안 한다. */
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

    /**
     * 앱이 뜰 때: 이전 프로세스가 기록하다 죽었으면 정리하고, 오늘 기록이 끝나지 않았으면 이어 간다.
     * (어제 이전 날짜는 이어 가지 않는다. 그날 판매 중 목록을 고정하지 못했으면 지금 상태로 대신 채울 수 없다)
     */
    @EventListener(ApplicationReadyEvent.class)
    public void onStartup() {
        try {
            job.recoverInterrupted();
            job.resumeIfUnfinished(today());
        } catch (Exception e) {
            log.error("상품 일일 기록 시작 시 정리 실패", e);
        }
    }

    private LocalDate today() {
        return LocalDate.now(clock.withZone(ZoneId.of(CollectionScheduler.ZONE)));
    }

    @Scheduled(cron = "${oneulmwohae.daily.cron}", zone = CollectionScheduler.ZONE)
    public void run() {
        try {
            job.run(today());
        } catch (Exception e) {
            log.error("상품 일일 기록 실패", e);
        }
    }
}
