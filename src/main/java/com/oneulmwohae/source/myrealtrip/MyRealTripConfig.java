package com.oneulmwohae.source.myrealtrip;

import java.time.Clock;
import java.time.Duration;

import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.launch.JobOperator;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.PlatformTransactionManager;

import com.oneulmwohae.collect.CollectionProperties;
import com.oneulmwohae.collect.ListingWriter;
import com.oneulmwohae.common.RunningBatches;

/** API 키가 설정돼 있을 때만 마이리얼트립 수집을 등록한다. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnExpression("!'${oneulmwohae.myrealtrip.api-key:}'.isBlank()")
public class MyRealTripConfig {

    static final Duration STALE_MARGIN = Duration.ofMinutes(1);

    @Bean
    Job myRealTripCollectJob(JobRepository jobRepository, PlatformTransactionManager transactionManager,
                             MyRealTripProperties properties, ListingWriter listingWriter, Clock clock,
                             RunningBatches runningBatches) {
        MyRealTripPageReader reader = new MyRealTripPageReader(new HttpMcpClient(properties), properties, Sleeper.REAL, clock);
        return new MyRealTripCollectJob(jobRepository, transactionManager, reader, listingWriter, clock).build(runningBatches);
    }

    @Bean
    MyRealTripCollectLauncher myRealTripCollectLauncher(JobOperator jobOperator, JobRepository jobRepository,
                                                        Job myRealTripCollectJob, Clock clock,
                                                        MyRealTripProperties properties) {
        // 청크 하나가 가장 오래 걸리는 시간 + 인스턴스 사이 시계 차이 여유
        Duration staleAfter = properties.maxChunkDuration().plus(STALE_MARGIN);
        return new MyRealTripCollectLauncher(jobOperator, jobRepository, myRealTripCollectJob, clock, staleAfter);
    }

    @Bean
    @ConditionalOnProperty(prefix = "oneulmwohae.collection", name = "enabled", havingValue = "true")
    MyRealTripCollectScheduler myRealTripCollectScheduler(MyRealTripCollectLauncher launcher,
                                                          CollectionProperties collection, MyRealTripProperties properties) {
        return new MyRealTripCollectScheduler(launcher, collection, properties);
    }
}
