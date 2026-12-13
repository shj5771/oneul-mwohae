package com.oneulmwohae.matching;

import java.time.ZoneId;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.oneulmwohae.collect.CollectionProperties;
import com.oneulmwohae.collect.CollectionScheduler;
import com.oneulmwohae.common.ScheduledSlots;

/** 장소 목록을 (오래됐으면) 새로 받고, 위치가 없는 상품을 매칭한다. 서버가 여러 대라 회차마다 한 대만 돈다 ({@link ScheduledSlots}). */
@Component
@ConditionalOnProperty(prefix = "oneulmwohae.matching", name = "enabled", havingValue = "true")
public class EnrichmentJob {

    private static final Logger log = LoggerFactory.getLogger(EnrichmentJob.class);

    private final ObjectProvider<PlaceCatalog> catalog;
    private final PlaceMatcher matcher;
    private final MatchingProperties properties;
    private final CollectionProperties collectionProperties;
    private final ScheduledSlots slots;

    public EnrichmentJob(ObjectProvider<PlaceCatalog> catalog, PlaceMatcher matcher,
                         MatchingProperties properties, CollectionProperties collectionProperties,
                         ScheduledSlots slots) {
        this.catalog = catalog;
        this.matcher = matcher;
        this.properties = properties;
        this.collectionProperties = collectionProperties;
        this.slots = slots;
    }

    @Scheduled(cron = "${oneulmwohae.matching.cron}", zone = CollectionScheduler.ZONE)
    public void scheduled() {
        if (slots.claim("matching", properties.cron(), ZoneId.of(CollectionScheduler.ZONE))) {
            run();
        }
    }

    public void run() {
        try {
            PlaceCatalog c = catalog.getIfAvailable();
            if (c != null && c.isStale(properties.catalogMaxAge())) {
                c.sync();
            }
            PlaceMatcher.Result r = matcher.matchPending();
            log.info("장소 매칭 대상 {}건 중 {}건 매칭", r.examined(), r.matched());
        } catch (RuntimeException e) {
            log.error("장소 매칭 실패", e);
        }
    }

    /** 시작 시 수집(CollectionScheduler)이 끝난 뒤에 돈다. 로컬 확인용(run-on-startup)이라 회차 없이 서버마다 돈다. */
    @EventListener(ApplicationReadyEvent.class)
    @Order(Ordered.LOWEST_PRECEDENCE)
    public void runOnStartup() {
        if (collectionProperties.runOnStartup()) {
            run();
        }
    }
}
