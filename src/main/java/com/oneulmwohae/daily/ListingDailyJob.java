package com.oneulmwohae.daily;

import java.sql.Date;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.LocalDate;
import java.util.Map;

import javax.sql.DataSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.batch.core.BatchStatus;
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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * 판매 중인 상품의 하루 기록(listing_daily)을 남기는 Job. 날짜가 Job 파라미터라 같은 날은 한 번만 성공한다.
 * <ol>
 *   <li>fixTargets — 그 시각 판매 중인 상품 ID를 작업 표에 한 번에 고정한다 (짧은 트랜잭션 하나). 그날 한 번만</li>
 *   <li>record — 고정한 목록을 ID 순서로 키셋 페이징해 기록한다. 청크마다 커밋, 실패하면 마지막 ID 다음부터 이어 간다</li>
 *   <li>verify — 고정한 대상 수·기록 수를 대사한다. 맞지 않으면 실패로 끝낸다</li>
 *   <li>cleanTargets — 그날까지의 작업 표를 지운다</li>
 * </ol>
 * 어느 커밋에서 프로세스가 죽어도 다시 돌리면 한 번에 끝난 결과와 같은지는 DailyCrashRerunProbe 가 커밋 경계마다 죽여 확인한다.
 * 상품 표를 직접 읽지 않는 이유: 도는 동안이나 실패 후 재시작 전에 판매 상태가 바뀌면 OFFSET·커서의 "몇 번째" 위치가 밀려
 * 누락·중복이 생기고, 그걸 피하려고 커서 하나로 끝까지 읽으면 긴 트랜잭션이 DB 전체의 VACUUM 을 막는다.
 * 실험: DailyReadProbe.
 */
@Component
public class ListingDailyJob {

    private static final Logger log = LoggerFactory.getLogger(ListingDailyJob.class);
    public static final String NAME = "listingDaily";
    static final String FIX_STEP = "fixTargets";
    static final String VERIFY_STEP = "verify";
    static final String RECORD_STEP = "record";
    static final String CLEAN_STEP = "cleanTargets";
    static final int CHUNK = 1000;

    private final JobRepository jobRepository;
    private final JobOperator jobOperator;
    private final PlatformTransactionManager transactionManager;
    private final DataSource dataSource;
    private final JdbcTemplate jdbc;
    private final Clock clock;

    public ListingDailyJob(JobRepository jobRepository, JobOperator jobOperator,
                           PlatformTransactionManager transactionManager, DataSource dataSource,
                           JdbcTemplate jdbc, Clock clock) {
        this.jobRepository = jobRepository;
        this.jobOperator = jobOperator;
        this.transactionManager = transactionManager;
        this.dataSource = dataSource;
        this.jdbc = jdbc;
        this.clock = clock;
    }

    /** 그 날짜 기록을 시작하거나 실패한 곳부터 이어 간다. @return 이번 실행. 이미 끝났거나 도는 중이면 null */
    public JobExecution run(LocalDate day) throws Exception {
        try {
            JobExecution execution = jobOperator.start(build(day), parameters(day));
            log.info("상품 일일 기록 {} 실행 #{} 결과 {}", day, execution.getId(), execution.getStatus());
            return execution;
        } catch (JobInstanceAlreadyCompleteException | JobExecutionAlreadyRunningException e) {
            log.info("상품 일일 기록 {} 은 이미 끝났거나 도는 중이다", day);
            return null;
        }
    }

    /**
     * 앱이 뜰 때 부른다. 이 앱은 서버 한 대에서 돌고 일일 기록은 이 프로세스만 돌린다. 그래서 뜨는 순간 '도는 중'(STARTING·STARTED)으로
     * 남아 있는 실행은 이전 프로세스가 죽으면서 남긴 것이다. 그대로 두면 그 날짜는 "이미 도는 중"으로 거절돼 영영 이어 가지 못한다
     * (거절은 INFO 로그 한 줄뿐이라 조용히 하루가 빠진다). 실패로 바꿔(recover) 이어 갈 수 있게 한다.
     *
     * <p>Spring Batch 6.0 은 JobInstance 와 첫 JobExecution 을 서로 다른 트랜잭션에서 만든다. 그 사이에 죽으면 실행이 하나도 없는
     * JobInstance 만 남고, 그 날짜로 시작할 때마다 IllegalStateException(Cannot find any job execution for job instance)이 난다.
     * 실행이 없으니 지워도 잃는 기록이 없다. (6.1 은 둘을 한 호출로 만든다)
     */
    public void recoverInterrupted() {
        for (JobExecution execution : jobRepository.findRunningJobExecutions(NAME)) {
            BatchStatus was = execution.getStatus();
            jobOperator.recover(execution);
            log.warn("상품 일일 기록 실행 #{}({}) 은 이전 프로세스가 끝내지 못했다. 실패로 정리해 이어 갈 수 있게 한다",
                    execution.getId(), was);
        }
        int orphans = jdbc.update("""
                DELETE FROM batch_job_instance i
                 WHERE i.job_name = ? AND NOT EXISTS
                       (SELECT 1 FROM batch_job_execution e WHERE e.job_instance_id = i.job_instance_id)""", NAME);
        if (orphans > 0) {
            log.warn("상품 일일 기록: 실행 기록 없이 남은 JobInstance {}개를 지웠다 (만드는 도중 프로세스가 죽음)", orphans);
        }
    }

    /** 그 날짜를 시작했는데 끝내지 못했으면 이어 간다. 시작한 적이 없으면 아무것도 안 한다(정해진 시각에 시작한다). */
    public JobExecution resumeIfUnfinished(LocalDate day) throws Exception {
        JobExecution last = jobRepository.getLastJobExecution(NAME, parameters(day));
        if (last == null || last.getStatus() == BatchStatus.COMPLETED) {
            return null;
        }
        log.info("상품 일일 기록 {} 은 끝나지 않았다({}). 이어 간다", day, last.getStatus());
        return run(day);
    }

    static JobParameters parameters(LocalDate day) {
        return new JobParametersBuilder().addString("day", day.toString()).toJobParameters();
    }

    Job build(LocalDate day) throws Exception {
        Step fix = new StepBuilder(FIX_STEP, jobRepository)
                .tasklet((contribution, context) -> {
                    int fixed = fixTargets(jdbc, day);
                    if (fixed < 0) {
                        log.info("상품 일일 기록 {} 대상은 이미 고정돼 있다 (고정한 뒤 스텝 완료를 적기 전에 멈췄던 실행)", day);
                    } else {
                        log.info("상품 일일 기록 {} 대상 {}건 고정", day, fixed);
                    }
                    return RepeatStatus.FINISHED;
                }, transactionManager)
                .build();
        Step record = new StepBuilder(RECORD_STEP, jobRepository)
                .<Long, Long>chunk(CHUNK)
                .reader(targetReader(dataSource, day, CHUNK))
                .writer(writer(day))
                .transactionManager(transactionManager)
                .build();
        Step verify = new StepBuilder(VERIFY_STEP, jobRepository)
                .tasklet((contribution, context) -> {
                    verify(jdbc, day);
                    return RepeatStatus.FINISHED;
                }, transactionManager)
                .build();
        Step clean = new StepBuilder(CLEAN_STEP, jobRepository)
                .tasklet((contribution, context) -> {
                    jdbc.update("DELETE FROM listing_daily_target WHERE day <= ?", Date.valueOf(day));
                    return RepeatStatus.FINISHED;
                }, transactionManager)
                .build();
        return new JobBuilder(NAME, jobRepository).start(fix).next(record).next(verify).next(clean).build();
    }

    /**
     * 지금 판매 중인 상품을 그날의 기록 대상으로 고정한다. 그날 이미 고정했으면 아무것도 하지 않는다.
     * 고정 표시(listing_daily_fix)와 대상은 한 트랜잭션이라, 표시가 있으면 대상도 그때 그대로 있다.
     *
     * @return 이번에 고정한 대상 수. 이미 고정돼 있었으면 -1
     */
    public static int fixTargets(JdbcTemplate jdbc, LocalDate day) {
        int claimed = jdbc.update("""
                INSERT INTO listing_daily_fix (day, fixed_at, target_count) VALUES (?, now(), 0)
                ON CONFLICT DO NOTHING""", Date.valueOf(day));
        if (claimed == 0) {
            return -1;
        }
        int fixed = jdbc.update("""
                INSERT INTO listing_daily_target (day, listing_id)
                SELECT ?, id FROM listing WHERE status = 'ACTIVE'""", Date.valueOf(day));
        jdbc.update("UPDATE listing_daily_fix SET target_count = ? WHERE day = ?", fixed, Date.valueOf(day));
        return fixed;
    }

    /**
     * 끝났다고 적기 전에 대사한다: 고정한 대상 수와 기록 수가 같고, 대상마다 기록이 있어야 한다.
     * 맞지 않으면 실패로 끝내고 대상 표를 지우지 않는다(무엇이 빠졌는지 다시 볼 수 있게).
     */
    static void verify(JdbcTemplate jdbc, LocalDate day) {
        Integer fixed = jdbc.queryForObject("SELECT target_count FROM listing_daily_fix WHERE day = ?", Integer.class,
                Date.valueOf(day));
        Integer recorded = jdbc.queryForObject("SELECT count(*) FROM listing_daily WHERE day = ?", Integer.class,
                Date.valueOf(day));
        Integer missing = jdbc.queryForObject("""
                SELECT count(*) FROM listing_daily_target t
                 WHERE t.day = ? AND NOT EXISTS
                       (SELECT 1 FROM listing_daily d WHERE d.day = t.day AND d.listing_id = t.listing_id)""",
                Integer.class, Date.valueOf(day));
        if (!java.util.Objects.equals(fixed, recorded) || missing == null || missing != 0) {
            throw new IllegalStateException("상품 일일 기록 %s 대사 불일치: 고정 %s건, 기록 %s건, 대상인데 기록 없음 %s건"
                    .formatted(day, fixed, recorded, missing));
        }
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
