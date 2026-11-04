package com.oneulmwohae.collect;

import org.slf4j.MDC;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** 등록된 모든 소스를 순서대로 수집한다. 한 소스가 실패해도 다음 소스는 그대로 돈다. */
@Component
@EnableScheduling
@ConditionalOnProperty(prefix = "oneulmwohae.collection", name = "enabled", havingValue = "true")
public class CollectionScheduler {

    private final ObjectProvider<DealSource> sources;
    private final CollectionService collectionService;
    private final CollectionProperties properties;

    public CollectionScheduler(ObjectProvider<DealSource> sources, CollectionService collectionService,
                               CollectionProperties properties) {
        this.sources = sources;
        this.collectionService = collectionService;
        this.properties = properties;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void collectOnStartup() {
        if (properties.runOnStartup()) {
            collectAll();
        }
    }

    @Scheduled(cron = "${oneulmwohae.collection.cron}")
    public void collectAll() {
        sources.orderedStream().forEach(source -> {
            MDC.put("source", source.type().name());
            try {
                collectionService.collect(source);
            } finally {
                MDC.remove("source");
            }
        });
    }
}
