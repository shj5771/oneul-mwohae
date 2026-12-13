package com.oneulmwohae.daily;

import java.sql.Date;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import javax.sql.DataSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.job.builder.JobBuilder;
import org.springframework.batch.core.job.parameters.JobParameters;
import org.springframework.batch.core.job.parameters.JobParametersBuilder;
import org.springframework.batch.core.launch.JobExecutionAlreadyRunningException;
import org.springframework.batch.core.launch.JobInstanceAlreadyCompleteException;
import org.springframework.batch.core.launch.JobOperator;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.step.Step;
import org.springframework.batch.core.step.builder.StepBuilder;
import org.springframework.batch.infrastructure.item.ItemWriter;
import org.springframework.batch.infrastructure.item.database.JdbcPagingItemReader;
import org.springframework.batch.infrastructure.item.database.Order;
import org.springframework.batch.infrastructure.item.database.builder.JdbcPagingItemReaderBuilder;
import org.springframework.batch.infrastructure.repeat.RepeatStatus;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;

import com.oneulmwohae.common.BatchStartRace;
import com.oneulmwohae.common.RunningBatches;
import com.oneulmwohae.common.StaleExecutionRecovery;

/**
 * 판매 중인 상품의 하루 기록(listing_daily)을 남기는 Job. 날짜가 Job 파라미터라 같은 날은 한 번만 성공한다.
 * <ol>
 *   <li>fixTargets — 그 시각 판매 중인 상품 ID를 작업 표에 한 번에 고정한다 (짧은 트랜잭션 하나)</li>
 *   <li>record — 고정한 목록을 ID 순서로 키셋 페이징해 기록한다. 청크마다 커밋, 실패하면 마지막 ID 다음부터 이어 간다</li>
 *   <li>cleanTargets — 그날까지의 작업 표를 지운다</li>
 * </ol>
 * 상품 표를 직접 읽지 않는 이유: 도는 동안이나 실패 후 재시작 전에 판매 상태가 바뀌면 OFFSET·커서의 "몇 번째" 위치가 밀려
 * 누락·중복이 생기고, 그걸 피하려고 커서 하나로 끝까지 읽으면 긴 트랜잭션이 DB 전체의 VACUUM 을 막는다.
 * 실험: DailyReadProbe.
 *
 * <p>서버 2대(블루그린 전환 중에는 4개)가 같은 시각에 이 Job 을 부른다. 같은 날짜는 배치 실행 기록이 하나만 통과시키고,
 * 진 쪽은 아무것도 하지 않는다. 도는 중에 서버가 죽으면 남은 실행을 다른 서버가 {@link #recoverInterrupted()} 로 정리하고 이어 간다.
 * 배포로 내려가는 서버는 청크 경계에서 멈추고 STOPPED 를 남겨({@link RunningBatches}) 다른 서버가 기다리지 않고 이어 간다.
 */
@Component
public class ListingDailyJob {

    private static final Logger log = LoggerFactory.getLogger(ListingDailyJob.class);
    public static final String NAME = "listingDaily";
    static final String FIX_STEP = "fixTargets";
    static final String RECORD_STEP = "record";
    static final String CLEAN_STEP = "cleanTargets";
    static final int CHUNK = 1000;

    private final JobRepository jobRepository;
    private final JobOperator jobOperator;
    private final PlatformTransactionManager transactionManager;
    private final DataSource dataSource;
    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final StaleExecutionRecovery recovery;
    private final RunningBatches runningBatches;

    /**
     * @param staleAfter 진행 기록이 이보다 오래 없으면 죽은 실행으로 본다. 청크 하나(1,000건 INSERT 한 번)는 길어야 몇 초라
     *                   몇 분이면 충분하고, 인스턴스 사이 시계 차이 여유도 들어 있다
     */
    public ListingDailyJob(JobRepository jobRepository, JobOperator jobOperator,
                           PlatformTransactionManager transactionManager, DataSource dataSource,
                           JdbcTemplate jdbc, Clock clock, RunningBatches runningBatches,
                           @Value("${oneulmwohae.daily.stale-after:5m}") Duration staleAfter) {
        this.jobRepository = jobRepository;
        this.jobOperator = jobOperator;
        this.transactionManager = transactionManager;
        this.dataSource = dataSource;
        this.jdbc = jdbc;
        this.clock = clock;
        this.runningBatches = runningBatches;
        this.recovery = new StaleExecutionRecovery(jobOperator, jobRepository, NAME, "day",
                List.of(FIX_STEP, RECORD_STEP, CLEAN_STEP), staleAfter, LocalDateTime::now);
    }

    /**
     * 그 날짜 기록을 시작하거나 실패한 곳부터 이어 간다.
     *
     * @return 이번 실행. 이미 끝났거나, (이 인스턴스든 다른 인스턴스든) 도는 중이거나, 다른 인스턴스가 같은 순간에 시작했으면 null
     */
    public JobExecution run(LocalDate day) throws Exception {
        try {
            JobExecution execution = jobOperator.start(build(day), parameters(day));
            log.info("상품 일일 기록 {} 실행 #{} 결과 {}", day, execution.getId(), execution.getStatus());
            return execution;
        } catch (JobInstanceAlreadyCompleteException | JobExecutionAlreadyRunningException e) {
            log.info("상품 일일 기록 {} 은 이미 끝났거나 도는 중이다", day);
            return null;
        } catch (Exception e) {
            if (BatchStartRace.lostToAnotherInstance(e)) {
                log.info("상품 일일 기록 {} 을 다른 인스턴스가 같은 순간에 시작했다", day);
                return null;
            }
            throw e;
        }
    }

    /** 서버가 죽어 '도는 중'으로 남은 실행을 실패로 정리한다. @return 정리된 실행의 날짜 */
    public List<LocalDate> recoverInterrupted() {
        return recovery.recover();
    }

    /** 서버가 내려가면서 청크 경계에서 멈춘(STOPPED) 날짜인가. 그렇다면 기다리지 않고 바로 이어 간다 */
    public boolean stoppedOnShutdown(LocalDate day) {
        return recovery.stoppedOnShutdown(day);
    }

    static JobParameters parameters(LocalDate day) {
        return new JobParametersBuilder().addString("day", day.toString()).toJobParameters();
    }

    Job build(LocalDate day) throws Exception {
        Step fix = new StepBuilder(FIX_STEP, jobRepository)
                .tasklet((contribution, context) -> {
                    int fixed = fixTargets(jdbc, day);
                    log.info("상품 일일 기록 {} 대상 {}건 고정", day, fixed);
                    return RepeatStatus.FINISHED;
                }, transactionManager)
                .build();
        Step record = new StepBuilder(RECORD_STEP, jobRepository)
                .<Long, Long>chunk(CHUNK)
                .reader(targetReader(dataSource, day, CHUNK))
                .writer(writer(day))
                .transactionManager(transactionManager)
                .build();
        Step clean = new StepBuilder(CLEAN_STEP, jobRepository)
                .tasklet((contribution, context) -> {
                    jdbc.update("DELETE FROM listing_daily_target WHERE day <= ?", Date.valueOf(day));
                    return RepeatStatus.FINISHED;
                }, transactionManager)
                .build();
        return new JobBuilder(NAME, jobRepository).listener(runningBatches).start(fix).next(record).next(clean).build();
    }

    /** 지금 판매 중인 상품을 그날의 기록 대상으로 고정한다. 이미 고정했으면 그대로 둔다. */
    public static int fixTargets(JdbcTemplate jdbc, LocalDate day) {
        return jdbc.update("""
                INSERT INTO listing_daily_target (day, listing_id)
                SELECT ?, id FROM listing WHERE status = 'ACTIVE'
                ON CONFLICT DO NOTHING""", Date.valueOf(day));
    }

    /**
     * 고정한 목록을 ID 순서로 읽는다. 다음 페이지는 "마지막으로 읽은 ID 보다 큰 것"이라 목록이 바뀌지 않는 한 어긋나지 않고,
     * 재시작하면 실행 기록에 남은 마지막 ID(start.after) 다음부터 읽는다. 페이지마다 짧은 쿼리라 긴 트랜잭션이 없다.
     */
    public static JdbcPagingItemReader<Long> targetReader(DataSource dataSource, LocalDate day, int pageSize) throws Exception {
        JdbcPagingItemReader<Long> reader = new JdbcPagingItemReaderBuilder<Long>()
                .name("dailyTargets")
                .dataSource(dataSource)
                .selectClause("listing_id")
                .fromClause("listing_daily_target")
                .whereClause("day = :day")
                .parameterValues(Map.of("day", Date.valueOf(day)))
                .sortKeys(Map.of("listing_id", Order.ASCENDING))
                .rowMapper((rs, i) -> rs.getLong(1))
                .pageSize(pageSize)
                .build();
        reader.afterPropertiesSet();
        return reader;
    }

    private ItemWriter<Long> writer(LocalDate day) {
        // 대상으로 고정된 뒤 판매가 끝난 상품도 기록한다 (기준 시각에는 판매 중이었다). 값은 기록하는 시점의 값.
        // 같은 청크를 다시 쓰게 되더라도 하루 한 줄이 넘지 않게 충돌은 건너뛴다.
        return chunk -> jdbc.update("""
                INSERT INTO listing_daily (day, listing_id, price, deal_rate, recorded_at)
                SELECT ?, l.id, l.price, l.deal_rate, ? FROM listing l WHERE l.id = ANY(?)
                ON CONFLICT DO NOTHING""",
                Date.valueOf(day), Timestamp.from(clock.instant()), chunk.getItems().toArray(Long[]::new));
    }
}
