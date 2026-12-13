package com.oneulmwohae.common;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.job.parameters.JobParametersBuilder;
import org.springframework.batch.core.launch.JobOperator;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.step.StepExecution;
import org.springframework.dao.OptimisticLockingFailureException;

/**
 * 프로세스가 죽어서(재배포·서버 장애) '도는 중'으로 남은 배치 실행을 찾아 실패로 정리한다. 정리해야 같은 날짜로 이어서 할 수 있다.
 *
 * <p>여러 인스턴스가 같은 DB 를 쓴다(서버 2대, 블루그린 전환 중에는 4개). 그래서 '도는 중'이라고 다 죽은 것이 아니다.
 * 죽었는지는 마지막 진행 기록으로 판단한다: 배치는 청크를 커밋할 때마다 스텝 기록의 last_updated 를 남기므로,
 * 청크 하나가 가장 오래 걸리는 시간({@code staleAfter})보다 오래 기록이 없을 때만 죽은 것으로 본다.
 *
 * <p>두 인스턴스가 같은 죽은 실행을 동시에 정리하려 하면 실행 기록의 version 때문에 한쪽만 성공한다.
 * 진 쪽의 낙관적 잠금 충돌은 "다른 인스턴스가 먼저 정리했다"는 뜻이라 오류로 다루지 않는다.
 */
public class StaleExecutionRecovery {

    private static final Logger log = LoggerFactory.getLogger(StaleExecutionRecovery.class);

    private final JobOperator jobOperator;
    private final JobRepository jobRepository;
    private final String jobName;
    private final String dateParameter;
    private final List<String> stepNames;
    private final Duration staleAfter;
    /** 배치가 last_updated 를 남길 때 쓰는 시계 (JVM 기본 시간대의 지금). 인스턴스끼리 시계가 맞는다고 가정한다 */
    private final Supplier<LocalDateTime> batchNow;

    /**
     * @param dateParameter 실행 날짜가 든 Job 파라미터 이름
     * @param stepNames     Job 의 스텝 이름들. 실행 기록에 스텝이 안 붙어 올 때 직접 찾는 데 쓴다
     */
    public StaleExecutionRecovery(JobOperator jobOperator, JobRepository jobRepository, String jobName,
                                  String dateParameter, List<String> stepNames, Duration staleAfter,
                                  Supplier<LocalDateTime> batchNow) {
        this.jobOperator = jobOperator;
        this.jobRepository = jobRepository;
        this.jobName = jobName;
        this.dateParameter = dateParameter;
        this.stepNames = List.copyOf(stepNames);
        this.staleAfter = staleAfter;
        this.batchNow = batchNow;
    }

    public Duration staleAfter() {
        return staleAfter;
    }

    /** @return 이번에 정리된(이 인스턴스든 같은 순간 다른 인스턴스든) 실행들의 날짜 */
    public List<LocalDate> recover() {
        LocalDateTime now = batchNow.get();
        List<LocalDate> recovered = new ArrayList<>();
        for (JobExecution execution : jobRepository.findRunningJobExecutions(jobName)) {
            Duration silent = Duration.between(lastProgress(execution), now);
            if (silent.compareTo(staleAfter) < 0) {
                log.info("{} 실행 #{} 은 {}초 전에 진행을 기록했다. 돌고 있는 실행으로 보고 둔다 (기준 {}초)",
                        jobName, execution.getId(), silent.toSeconds(), staleAfter.toSeconds());
                continue;
            }
            LocalDate date = LocalDate.parse(execution.getJobParameters().getString(dateParameter));
            try {
                jobOperator.recover(execution);
                log.warn("{} 실행 #{} 은 {}초 동안 진행이 없어 실패로 정리", jobName, execution.getId(), silent.toSeconds());
            } catch (OptimisticLockingFailureException e) {
                log.info("{} 실행 #{} 은 다른 인스턴스가 먼저 정리했다", jobName, execution.getId());
            }
            recovered.add(date);
        }
        return recovered;
    }

    /**
     * 그 날짜의 마지막 실행이 STOPPED 인가. 서버가 내려가면서 청크 경계에서 멈춘 실행({@link RunningBatches})이라
     * 진행 기록이 끊기길 기다릴 필요 없이 바로 이어 가면 된다.
     */
    public boolean stoppedOnShutdown(LocalDate date) {
        JobExecution last = jobRepository.getLastJobExecution(jobName,
                new JobParametersBuilder().addString(dateParameter, date.toString()).toJobParameters());
        return last != null && last.getStatus() == BatchStatus.STOPPED;
    }

    /** 실행·스텝 기록 중 가장 최근 시각. 스텝은 청크를 커밋할 때마다 last_updated 를 남긴다. */
    private LocalDateTime lastProgress(JobExecution execution) {
        LocalDateTime last = firstNonNull(execution.getLastUpdated(), execution.getStartTime(), execution.getCreateTime());
        List<StepExecution> steps = new ArrayList<>(execution.getStepExecutions());
        if (steps.isEmpty()) {
            for (String step : stepNames) {
                StepExecution s = jobRepository.getLastStepExecution(execution.getJobInstance(), step);
                if (s != null && Objects.equals(execution.getId(), s.getJobExecutionId())) steps.add(s);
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
}
