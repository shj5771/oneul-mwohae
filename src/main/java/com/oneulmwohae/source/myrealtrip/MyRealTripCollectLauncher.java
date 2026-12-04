package com.oneulmwohae.source.myrealtrip;

import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.job.parameters.JobParameters;
import org.springframework.batch.core.job.parameters.JobParametersBuilder;
import org.springframework.batch.core.launch.JobExecutionAlreadyRunningException;
import org.springframework.batch.core.launch.JobInstanceAlreadyCompleteException;
import org.springframework.batch.core.launch.JobOperator;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.step.StepExecution;

/**
 * 마이리얼트립 수집을 하루 단위로 실행한다. 같은 날짜로 다시 부르면
 * 실패했던 수집은 멈춘 곳부터 이어 가고, 이미 끝났거나 다른 곳에서 돌고 있는 수집은 아무것도 하지 않는다.
 *
 * <p>여러 인스턴스가 같은 DB 를 쓸 수 있다(배포 중 새 인스턴스와 옛 인스턴스가 겹치는 구간).
 * <ul>
 *   <li>같은 날짜를 동시에 시작하면 배치 메타데이터를 만드는 트랜잭션(SERIALIZABLE)이 하나만 통과시킨다.
 *       진 쪽은 직렬화 실패(SQLSTATE 40001)를 받는데, 이는 "다른 인스턴스가 시작했다"는 뜻이라 오류가 아니라 거절로 다룬다</li>
 *   <li>'도는 중'으로 남은 실행이 정말 죽었는지는 마지막 진행 기록(청크를 커밋할 때마다 배치가 남기는 last_updated)으로 판단한다.
 *       청크 하나가 가장 오래 걸리는 시간({@link MyRealTripProperties#maxChunkDuration()})보다 오래 기록이 없을 때만 죽은 것으로 본다</li>
 * </ul>
 */
public class MyRealTripCollectLauncher {

    private static final Logger log = LoggerFactory.getLogger(MyRealTripCollectLauncher.class);
    private static final ZoneId ZONE = ZoneId.of("Asia/Seoul");
    private static final String SERIALIZATION_FAILURE = "40001";

    private final JobOperator jobOperator;
    private final JobRepository jobRepository;
    private final Job job;
    private final Clock clock;
    private final Duration staleAfter;
    /** 배치가 last_updated 를 남길 때 쓰는 시계 (JVM 기본 시간대의 지금). 인스턴스끼리 시계가 맞는다고 가정한다 */
    private final Supplier<LocalDateTime> batchNow;

    public MyRealTripCollectLauncher(JobOperator jobOperator, JobRepository jobRepository, Job job, Clock clock,
                                     Duration staleAfter) {
        this(jobOperator, jobRepository, job, clock, staleAfter, LocalDateTime::now);
    }

    MyRealTripCollectLauncher(JobOperator jobOperator, JobRepository jobRepository, Job job, Clock clock,
                              Duration staleAfter, Supplier<LocalDateTime> batchNow) {
        this.jobOperator = jobOperator;
        this.jobRepository = jobRepository;
        this.job = job;
        this.clock = clock;
        this.staleAfter = staleAfter;
        this.batchNow = batchNow;
    }

    public LocalDate today() {
        return LocalDate.now(clock.withZone(ZONE));
    }

    /** 오늘(한국 시간) 수집을 시작하거나 이어 간다. */
    public JobExecution runToday() {
        return run(today());
    }

    /** @return 이번에 돈 실행. 그 날짜 수집이 이미 끝났거나 (이 인스턴스든 다른 인스턴스든) 돌고 있으면 null */
    public JobExecution run(LocalDate date) {
        JobParameters parameters = new JobParametersBuilder().addString("date", date.toString()).toJobParameters();
        try {
            JobExecution execution = jobOperator.start(job, parameters);
            log.info("마이리얼트립 수집 {} 실행 #{} 결과 {}", date, execution.getId(), execution.getStatus());
            return execution;
        } catch (JobInstanceAlreadyCompleteException e) {
            log.info("마이리얼트립 수집 {} 은 이미 끝났다", date);
            return null;
        } catch (JobExecutionAlreadyRunningException e) {
            log.info("마이리얼트립 수집 {} 이 아직 돌고 있다", date);
            return null;
        } catch (Exception e) {
            if (isSerializationFailure(e)) {
                log.info("마이리얼트립 수집 {} 을 다른 인스턴스가 같은 순간에 시작했다", date);
                return null;
            }
            throw new IllegalStateException("마이리얼트립 수집 " + date + " 을 시작하지 못함", e);
        }
    }

    /**
     * 수집 도중 프로세스가 죽으면(재배포·장애) 그 실행이 '도는 중'으로 남아서 다시 시작할 수 없다.
     * 그런 실행을 실패로 바꿔 이어서 할 수 있게 한다. 마지막 진행 기록이 최근이면 다른 인스턴스가 돌리는 중이므로 두다.
     *
     * @return 실패로 정리한 실행들의 수집 날짜
     */
    public List<LocalDate> recoverInterrupted() {
        LocalDateTime now = batchNow.get();
        List<LocalDate> recovered = new ArrayList<>();
        for (JobExecution execution : jobRepository.findRunningJobExecutions(job.getName())) {
            LocalDateTime lastProgress = lastProgress(execution);
            Duration silent = Duration.between(lastProgress, now);
            if (silent.compareTo(staleAfter) < 0) {
                log.info("마이리얼트립 수집 실행 #{} 은 {}초 전에 진행을 기록했다. 돌고 있는 실행으로 보고 두다 (기준 {}초)",
                        execution.getId(), silent.toSeconds(), staleAfter.toSeconds());
                continue;
            }
            jobOperator.recover(execution);
            log.warn("마이리얼트립 수집 실행 #{} 은 {}초 동안 진행이 없어 실패로 정리", execution.getId(), silent.toSeconds());
            recovered.add(LocalDate.parse(execution.getJobParameters().getString("date")));
        }
        return recovered;
    }

    /** 실행·스텝 기록 중 가장 최근 시각. 스텝은 청크를 커밋할 때마다 last_updated 를 남긴다. */
    private LocalDateTime lastProgress(JobExecution execution) {
        LocalDateTime last = firstNonNull(execution.getLastUpdated(), execution.getStartTime(), execution.getCreateTime());
        List<StepExecution> steps = new ArrayList<>(execution.getStepExecutions());
        if (steps.isEmpty()) {
            for (String step : List.of(MyRealTripCollectJob.FETCH_STEP, MyRealTripCollectJob.FINISH_STEP)) {
                StepExecution s = jobRepository.getLastStepExecution(execution.getJobInstance(), step);
                if (s != null && java.util.Objects.equals(execution.getId(), s.getJobExecutionId())) steps.add(s);
            }
        }
        for (StepExecution step : steps) {
            LocalDateTime t = firstNonNull(step.getLastUpdated(), step.getStartTime(), step.getCreateTime());
            if (t != null && (last == null || t.isAfter(last))) last = t;
        }
        return last == null ? LocalDateTime.MIN : last;
    }

    @SafeVarargs
    private static <T> T firstNonNull(T... values) {
        for (T v : values) {
            if (v != null) return v;
        }
        return null;
    }

    static boolean isSerializationFailure(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof SQLException sql && SERIALIZATION_FAILURE.equals(sql.getSQLState())) {
                return true;
            }
        }
        return false;
    }
}
