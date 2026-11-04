package com.oneulmwohae.collect;

import org.slf4j.MDC;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.scheduling.annotation.SchedulingConfigurer;
import org.springframework.scheduling.config.ScheduledTaskRegistrar;
import org.springframework.stereotype.Component;

/**
 * 소스마다 자기 주기로 수집한다. 스케줄러 스레드가 하나라 수집은 한 번에 하나씩 돈다.
 * 한 소스가 실패해도 다른 소스에는 영향이 없다 (CollectionService 가 예외를 기록하고 끝낸다).
 */
@Component
@ConditionalOnProperty(prefix = "oneulmwohae.collection", name = "enabled", havingValue = "true")
public class CollectionScheduler implements SchedulingConfigurer {

    private final ObjectProvider<DealSource> sources;
    private final CollectionService collectionService;
    private final CollectionProperties properties;

    public CollectionScheduler(ObjectProvider<DealSource> sources, CollectionService collectionService,
                               CollectionProperties properties) {
        this.sources = sources;
        this.collectionService = collectionService;
        this.properties = properties;
    }

    @Override
    public void configureTasks(ScheduledTaskRegistrar registrar) {
        sources.orderedStream().forEach(source ->
                registrar.addCronTask(() -> collect(source), properties.cronFor(source.type())));
    }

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
