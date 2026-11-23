package com.oneulmwohae.source.myrealtrip;

import java.time.ZoneId;

import org.slf4j.MDC;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.scheduling.annotation.SchedulingConfigurer;
import org.springframework.scheduling.config.CronTask;
import org.springframework.scheduling.config.ScheduledTaskRegistrar;
import org.springframework.scheduling.support.CronTrigger;

import com.oneulmwohae.collect.CollectionProperties;
import com.oneulmwohae.collect.CollectionScheduler;
import com.oneulmwohae.listing.SourceType;

/**
 * 하루 한 번 수집하고, 뒤이어 몇 번 더 같은 날짜로 실행한다.
 * 수집이 실패했으면 그때 이어서 하고, 성공했으면 아무 일도 일어나지 않는다.
 */
public class MyRealTripCollectScheduler implements SchedulingConfigurer {

    private final MyRealTripCollectLauncher launcher;
    private final CollectionProperties collection;
    private final MyRealTripProperties properties;

    public MyRealTripCollectScheduler(MyRealTripCollectLauncher launcher, CollectionProperties collection,
                                      MyRealTripProperties properties) {
        this.launcher = launcher;
        this.collection = collection;
        this.properties = properties;
    }

    @Override
    public void configureTasks(ScheduledTaskRegistrar registrar) {
        ZoneId zone = ZoneId.of(CollectionScheduler.ZONE);
        registrar.addCronTask(new CronTask(this::collect, new CronTrigger(collection.cronFor(SourceType.MYREALTRIP), zone)));
        registrar.addCronTask(new CronTask(this::collect, new CronTrigger(properties.retryCron(), zone)));
    }

    /** 다른 시작 시 수집(CollectionScheduler)과 장소 매칭(EnrichmentJob) 사이에 돈다. */
    @EventListener(ApplicationReadyEvent.class)
    @Order(Ordered.HIGHEST_PRECEDENCE + 1)
    public void onStartup() {
        launcher.recoverInterrupted();
        if (collection.runOnStartup()) {
            collect();
        }
    }

    private void collect() {
        MDC.put("source", SourceType.MYREALTRIP.name());
        try {
            launcher.runToday();
        } finally {
            MDC.remove("source");
        }
    }
}
