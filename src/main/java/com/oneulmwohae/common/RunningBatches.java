package com.oneulmwohae.common;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.launch.JobExecutionNotRunningException;
import org.springframework.batch.core.launch.JobOperator;
import org.springframework.batch.core.listener.JobExecutionListener;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationListener;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.stereotype.Component;

/**
 * 이 프로세스가 돌리고 있는 배치 실행을 기억했다가, 앱이 내려갈 때(SIGTERM — 배포에서 옛 색을 멈출 때) 멈추라고 표시한다.
 *
 * <p>멈추라는 표시({@link JobOperator#stop})는 DB 의 실행 상태를 STOPPING 으로 바꾸는 것뿐이다. 돌던 스텝은 청크를 커밋할 때
 * 그 상태를 읽고, 지금 청크까지만 커밋한 뒤 STOPPED 로 끝난다. STOPPED 는 "확실히 멈췄다"는 기록이라 다른 서버가
 * 죽었는지 판정할(진행 기록이 5분 끊기길 기다릴) 필요 없이 바로 이어 간다.
 *
 * <p>이게 없을 때: 스케줄 종료 대기(60초)가 끝날 때까지 배치가 안 끝나면 실행이 '도는 중'으로 남았다(좀비).
 * 다른 서버가 진행 기록이 끊긴 지 5분이 지나서야 정리하고 이어 갔다 ({@link StaleExecutionRecovery}).
 * 예고 없이 죽는 경우(정전·OOM·kill -9)는 이 표시를 남길 기회가 없으니 여전히 그쪽이 맡는다.
 *
 * <p>Job 마다 리스너로 붙여야 한다 (Spring Batch 6 은 리스너 빈을 Job 에 자동으로 붙이지 않는다).
 */
@Component
public class RunningBatches implements JobExecutionListener, ApplicationListener<ContextClosedEvent> {

    private static final Logger log = LoggerFactory.getLogger(RunningBatches.class);

    private final Set<Long> running = ConcurrentHashMap.newKeySet();
    private final JobOperator jobOperator;
    private final JobRepository jobRepository;
    private final ApplicationContext context;
    private final boolean stopOnShutdown;

    public RunningBatches(JobOperator jobOperator, JobRepository jobRepository, ApplicationContext context,
                          @Value("${oneulmwohae.batch.stop-on-shutdown:true}") boolean stopOnShutdown) {
        this.jobOperator = jobOperator;
        this.jobRepository = jobRepository;
        this.context = context;
        this.stopOnShutdown = stopOnShutdown;
    }

    @Override
    public void beforeJob(JobExecution jobExecution) {
        running.add(jobExecution.getId());
    }

    @Override
    public void afterJob(JobExecution jobExecution) {
        running.remove(jobExecution.getId());
    }

    /** 컨텍스트 종료는 스케줄러가 돌던 작업을 기다리기(await-termination) 전에 알려진다. 그래서 기다리는 동안 청크 경계에서 멈춘다 */
    @Override
    public void onApplicationEvent(ContextClosedEvent event) {
        if (event.getApplicationContext() != context) return;
        if (!stopOnShutdown) {
            if (!running.isEmpty()) log.info("내려가는 중: 배치 실행 {} 을 멈추라고 표시하지 않는다 (stop-on-shutdown=false)", running);
            return;
        }
        stopAll();
    }

    /** @return 멈추라고 표시한 실행 ID */
    public List<Long> stopAll() {
        List<Long> stopped = new ArrayList<>();
        for (Long id : List.copyOf(running)) {
            try {
                JobExecution execution = jobRepository.getJobExecution(id);
                if (execution == null) continue;
                jobOperator.stop(execution);
                stopped.add(id);
                log.warn("내려가는 중: 배치 실행 #{} ({}) 을 지금 청크까지만 하고 멈추라고 표시했다",
                        id, execution.getJobInstance().getJobName());
            } catch (JobExecutionNotRunningException e) {
                log.info("내려가는 중: 배치 실행 #{} 은 이미 끝났다", id);
            } catch (Exception e) {
                // 표시를 못 남겨도 진행 기록이 끊기면 다른 서버가 정리한다. 종료를 막지 않는다
                log.warn("내려가는 중: 배치 실행 #{} 을 멈추라고 표시하지 못했다", id, e);
            }
        }
        return stopped;
    }
}
