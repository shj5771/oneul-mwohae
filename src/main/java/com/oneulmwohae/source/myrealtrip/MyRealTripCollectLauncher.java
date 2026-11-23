package com.oneulmwohae.source.myrealtrip;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;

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

/**
 * 마이리얼트립 수집을 하루 단위로 실행한다. 같은 날짜로 다시 부르면
 * 실패했던 수집은 멈춘 곳부터 이어 가고, 이미 끝난 수집은 아무것도 하지 않는다.
 */
public class MyRealTripCollectLauncher {

    private static final Logger log = LoggerFactory.getLogger(MyRealTripCollectLauncher.class);
    private static final ZoneId ZONE = ZoneId.of("Asia/Seoul");

    private final JobOperator jobOperator;
    private final JobRepository jobRepository;
    private final Job job;
    private final Clock clock;

    public MyRealTripCollectLauncher(JobOperator jobOperator, JobRepository jobRepository, Job job, Clock clock) {
        this.jobOperator = jobOperator;
        this.jobRepository = jobRepository;
        this.job = job;
        this.clock = clock;
    }

    /** 오늘(한국 시간) 수집을 시작하거나 이어 간다. */
    public JobExecution runToday() {
        return run(LocalDate.now(clock.withZone(ZONE)));
    }

    /** @return 이번에 돈 실행. 그 날짜 수집이 이미 끝났거나 돌고 있으면 null */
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
            throw new IllegalStateException("마이리얼트립 수집 " + date + " 을 시작하지 못함", e);
        }
    }

    /**
     * 수집 도중 앱이 내려가면(재배포 등) 그 실행이 '도는 중'으로 남아서 다시 시작할 수 없다.
     * 앱이 뜰 때 이런 실행을 실패로 바꿔 이어서 할 수 있게 한다.
     * 앱이 한 대라서 뜨는 시점에 '도는 중'인 실행은 전부 죽은 실행이다 — 여러 대로 늘리면 이 가정이 깨진다.
     */
    public int recoverInterrupted() {
        int recovered = 0;
        for (JobExecution execution : jobRepository.findRunningJobExecutions(job.getName())) {
            jobOperator.recover(execution);
            log.warn("중단된 마이리얼트립 수집 실행 #{} 을 실패로 정리", execution.getId());
            recovered++;
        }
        return recovered;
    }
}
