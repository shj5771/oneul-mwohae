package com.oneulmwohae.source.myrealtrip;

import java.time.Clock;
import java.time.Instant;
import java.util.List;

import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.job.builder.JobBuilder;
import org.springframework.batch.core.listener.JobExecutionListener;
import org.springframework.batch.core.listener.StepExecutionListener;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.step.Step;
import org.springframework.batch.core.step.StepExecution;
import org.springframework.batch.core.step.builder.StepBuilder;
import org.springframework.batch.core.step.tasklet.Tasklet;
import org.springframework.batch.infrastructure.item.Chunk;
import org.springframework.batch.infrastructure.item.ExecutionContext;
import org.springframework.batch.infrastructure.item.ItemStream;
import org.springframework.batch.infrastructure.item.ItemWriter;
import org.springframework.batch.infrastructure.repeat.RepeatStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.transaction.PlatformTransactionManager;

import com.oneulmwohae.collect.CollectedListing;
import com.oneulmwohae.collect.ListingWriter;
import com.oneulmwohae.collect.ListingWriter.Totals;
import com.oneulmwohae.listing.SourceType;

/**
 * 마이리얼트립 수집 Job. 호출 제한 때문에 한 번 도는 데 오래 걸려서, 도중에 실패해도 받은 것은 남기고 이어서 할 수 있게 나눴다.
 * <ol>
 *   <li>fetch — 호출 한 번(한 페이지)마다 저장하고 진행 위치를 커밋한다. 실패하면 다음 실행이 그 호출부터 이어 간다</li>
 *   <li>finish — fetch 가 끝까지 갔을 때만 돈다. 수상한 수집 판정과 만료는 전체를 봐야 맞기 때문</li>
 * </ol>
 * 호출과 호출 사이 대기가 청크 트랜잭션 안에서 일어난다(DB 커넥션 하나를 그동안 쥐고 있다).
 * 수집은 한 번에 하나만 돌고 그 사이 잡는 잠금이 없어서 받아들였다.
 */
public class MyRealTripCollectJob {

    private static final Logger log = LoggerFactory.getLogger(MyRealTripCollectJob.class);
    public static final String NAME = "myRealTripCollect";
    static final String FETCH_STEP = "fetch";
    static final String FINISH_STEP = "finish";
    /** 이 수집이 처음 시작된 시각(ms). 재시작해도 바뀌지 않는다 — 만료 기준 */
    private static final String STARTED_AT = "startedAt";

    private final JobRepository jobRepository;
    private final PlatformTransactionManager transactionManager;
    private final MyRealTripPageReader reader;
    private final ListingWriter listingWriter;
    private final Clock clock;

    public MyRealTripCollectJob(JobRepository jobRepository, PlatformTransactionManager transactionManager,
                                MyRealTripPageReader reader, ListingWriter listingWriter, Clock clock) {
        this.jobRepository = jobRepository;
        this.transactionManager = transactionManager;
        this.reader = reader;
        this.listingWriter = listingWriter;
        this.clock = clock;
    }

    public Job build() {
        return build(new JobExecutionListener[0]);
    }

    /** @param extra 함께 붙일 리스너 (예: 내려갈 때 멈추라고 표시하는 {@link com.oneulmwohae.common.RunningBatches}) */
    public Job build(JobExecutionListener... extra) {
        Step fetch = new StepBuilder(FETCH_STEP, jobRepository)
                .<List<CollectedListing>, List<CollectedListing>>chunk(1)
                .reader(reader)
                .writer(new PageWriter())
                .transactionManager(transactionManager)
                .build();
        Tasklet finish = (contribution, chunkContext) -> {
            JobExecution job = contribution.getStepExecution().getJobExecution();
            listingWriter.finish(SourceType.MYREALTRIP, startedAt(job), savedSoFar(job), job.getId());
            return RepeatStatus.FINISHED;
        };
        JobBuilder builder = new JobBuilder(NAME, jobRepository);
        builder.listener(new RunRecorder());
        for (JobExecutionListener l : extra) builder.listener(l);
        return builder
                .start(fetch)
                .next(new StepBuilder(FINISH_STEP, jobRepository).tasklet(finish, transactionManager).build())
                .build();
    }

    /** 실행 기록의 version 이 바뀌어 있으면(다른 인스턴스가 정리하고 넘겨받음) 청크 커밋이 낙관적 잠금 충돌로 롤백된다 */
    static boolean fencedOut(Throwable failure) {
        for (Throwable t = failure; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof OptimisticLockingFailureException) return true;
        }
        return false;
    }

    private static Instant startedAt(JobExecution job) {
        return Instant.ofEpochMilli(job.getExecutionContext().getLong(STARTED_AT));
    }

    /** fetch 스텝이 지금까지(이전 실행 포함) 저장한 건수. */
    private Totals savedSoFar(JobExecution job) {
        StepExecution fetch = jobRepository.getLastStepExecution(job.getJobInstance(), FETCH_STEP);
        return fetch == null ? Totals.ZERO : PageWriter.totalsIn(fetch.getExecutionContext());
    }

    /** 한 페이지를 저장하고, 누적 건수를 진행 위치와 함께 남긴다. */
    private class PageWriter implements ItemWriter<List<CollectedListing>>, ItemStream, StepExecutionListener {

        private Instant startedAt;
        private Totals totals = Totals.ZERO;

        @Override
        public void beforeStep(StepExecution stepExecution) {
            startedAt = startedAt(stepExecution.getJobExecution());
        }

        @Override
        public void open(ExecutionContext context) {
            totals = totalsIn(context);
        }

        @Override
        public void update(ExecutionContext context) {
            context.putInt("fetched", totals.fetched());
            context.putInt("skipped", totals.skipped());
            context.putInt("created", totals.created());
            context.putInt("updated", totals.updated());
        }

        @Override
        public void write(Chunk<? extends List<CollectedListing>> pages) {
            for (List<CollectedListing> page : pages) {
                totals = totals.plus(listingWriter.upsert(SourceType.MYREALTRIP, page, startedAt));
            }
        }

        static Totals totalsIn(ExecutionContext context) {
            return new Totals(context.getInt("fetched", 0), context.getInt("skipped", 0),
                    context.getInt("created", 0), context.getInt("updated", 0));
        }
    }

    /** 처음 시작 시각을 남기고, 실패하면 수집 기록(collection_run)에 실패를 남긴다. 성공 기록은 finish 스텝이 남긴다. */
    private class RunRecorder implements JobExecutionListener {

        @Override
        public void beforeJob(JobExecution job) {
            if (!job.getExecutionContext().containsKey(STARTED_AT)) {
                job.getExecutionContext().putLong(STARTED_AT, clock.millis());
                // 스텝 도중에 프로세스가 죽어도 남아 있도록 바로 저장한다
                jobRepository.updateExecutionContext(job);
            }
        }

        @Override
        public void afterJob(JobExecution job) {
            if (job.getStatus() == BatchStatus.COMPLETED) {
                return;
            }
            List<Throwable> failures = job.getAllFailureExceptions();
            if (failures.stream().anyMatch(MyRealTripCollectJob::fencedOut)) {
                // 이 실행은 다른 인스턴스가 죽은 것으로 보고 넘겨받았다. 마지막 청크는 롤백됐고 수집은 넘겨받은 쪽이 기록한다
                log.warn("마이리얼트립 수집 실행 #{} 은 다른 인스턴스가 넘겨받아 물러난다 (수집 기록을 남기지 않음)", job.getId());
                return;
            }
            Throwable cause = failures.isEmpty()
                    ? new IllegalStateException("수집이 " + job.getStatus() + " 상태로 끝남") : failures.getFirst();
            // 배치가 감싼 예외("Unable to process chunk") 말고 진짜 원인(호출 제한, HTTP 오류 등)을 남긴다
            while (cause.getCause() != null && cause.getCause() != cause) {
                cause = cause.getCause();
            }
            listingWriter.recordFailure(SourceType.MYREALTRIP, startedAt(job), cause, savedSoFar(job), job.getId());
        }
    }
}
