package com.oneulmwohae.daily;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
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

    @Scheduled(cron = "${oneulmwohae.daily.cron}", zone = CollectionScheduler.ZONE)
    public void run() {
        try {
            job.run(LocalDate.now(clock.withZone(ZoneId.of(CollectionScheduler.ZONE))));
        } catch (Exception e) {
            log.error("상품 일일 기록 실패", e);
        }
    }
}
