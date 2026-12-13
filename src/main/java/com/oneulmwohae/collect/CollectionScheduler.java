package com.oneulmwohae.collect;

import java.time.ZoneId;

import org.slf4j.MDC;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.scheduling.annotation.SchedulingConfigurer;
import org.springframework.scheduling.config.CronTask;
import org.springframework.scheduling.config.ScheduledTaskRegistrar;
import org.springframework.scheduling.support.CronTrigger;
import org.springframework.stereotype.Component;

import com.oneulmwohae.common.ScheduledSlots;

/**
 * 소스마다 자기 주기로 수집한다. 스케줄러 스레드가 하나라 수집은 한 번에 하나씩 돈다.
 * 한 소스가 실패해도 다른 소스에는 영향이 없다 (CollectionService 가 예외를 기록하고 끝낸다).
 * 서버가 여러 대라 회차마다 한 대만 수집한다 ({@link ScheduledSlots}).
 */
@Component
@ConditionalOnProperty(prefix = "oneulmwohae.collection", name = "enabled", havingValue = "true")
public class CollectionScheduler implements SchedulingConfigurer {

    /** 수집 주기(cron)는 한국 시간 기준. 서버 시간대(컨테이너는 보통 UTC)에 따라 수집 시각이 달라지지 않게 고정한다. */
    public static final String ZONE = "Asia/Seoul";

    private final ObjectProvider<DealSource> sources;
    private final CollectionService collectionService;
    private final CollectionProperties properties;
    private final ScheduledSlots slots;

    public CollectionScheduler(ObjectProvider<DealSource> sources, CollectionService collectionService,
                               CollectionProperties properties, ScheduledSlots slots) {
        this.sources = sources;
        this.collectionService = collectionService;
        this.properties = properties;
        this.slots = slots;
    }

    @Override
    public void configureTasks(ScheduledTaskRegistrar registrar) {
        sources.orderedStream().forEach(source -> {
            String cron = properties.cronFor(source.type());
            registrar.addCronTask(new CronTask(() -> {
                if (slots.claim("collect:" + source.type(), cron, ZoneId.of(ZONE))) {
                    collect(source);
                }
            }, new CronTrigger(cron, ZoneId.of(ZONE))));
        });
    }

    /** 로컬 확인용(run-on-startup). 회차가 없어서 서버마다 돈다 */
    @EventListener(ApplicationReadyEvent.class)
    @Order(Ordered.HIGHEST_PRECEDENCE)
    public void collectOnStartup() {
        if (properties.runOnStartup()) {
            sources.orderedStream().forEach(this::collect);
        }
    }

    private void collect(DealSource source) {
        MDC.put("source", source.type().name());
        try {
            collectionService.collect(source);
        } finally {
            MDC.remove("source");
        }
    }
}
