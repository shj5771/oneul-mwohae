package com.oneulmwohae.source.myrealtrip;

import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;

import org.slf4j.MDC;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.scheduling.annotation.SchedulingConfigurer;
import org.springframework.scheduling.config.CronTask;
import org.springframework.scheduling.config.FixedDelayTask;
import org.springframework.scheduling.config.ScheduledTaskRegistrar;
import org.springframework.scheduling.support.CronTrigger;

import com.oneulmwohae.collect.CollectionProperties;
import com.oneulmwohae.collect.CollectionScheduler;
import com.oneulmwohae.listing.SourceType;

/**
 * 하루 한 번 수집하고, 뒤이어 몇 번 더 같은 날짜로 실행한다.
 * 수집이 실패했으면 그때 이어서 하고, 성공했으면 아무 일도 일어나지 않는다.
 * 진행 기록이 끊긴 실행(죽은 프로세스가 남긴 것)은 주기적으로 찾아 정리하고, 오늘 수집이면 바로 이어 간다.
 */
public class MyRealTripCollectScheduler implements SchedulingConfigurer {

    static final Duration WATCH_INTERVAL = Duration.ofMinutes(1);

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
        registrar.addFixedDelayTask(new FixedDelayTask(this::resumeInterrupted, WATCH_INTERVAL, WATCH_INTERVAL));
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
            launcher.recoverInterrupted();
            launcher.runToday();
        } finally {
            MDC.remove("source");
        }
    }

    /**
     * 시작할 때는 진행 기록이 아직 최근이라 정리하지 못한 실행(방금 죽은 프로세스의 것)을 기준 시간이 지난 뒤 정리한다.
     * 오늘 수집이었으면 재시도 시각을 기다리지 않고 바로 이어 간다. 배포로 내려간 서버가 청크 경계에서 멈춘(STOPPED)
     * 수집은 기준 시간을 기다리지 않고 바로 이어 간다.
     */
    void resumeInterrupted() {
        MDC.put("source", SourceType.MYREALTRIP.name());
        try {
            List<LocalDate> recovered = launcher.recoverInterrupted();
            if (recovered.contains(launcher.today()) || launcher.stoppedOnShutdownToday()) {
                launcher.runToday();
            }
        } finally {
            MDC.remove("source");
        }
    }
}
