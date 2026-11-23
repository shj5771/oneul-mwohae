package com.oneulmwohae.collect;

import java.time.Instant;

import com.oneulmwohae.listing.SourceType;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

@Entity
@Table(name = "collection_run")
public class CollectionRun {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private SourceType source;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private CollectionStatus status;

    @Column(nullable = false)
    private Instant startedAt;

    @Column(nullable = false)
    private Instant finishedAt;

    private int fetchedCount;
    private int skippedCount;
    private int createdCount;
    private int updatedCount;
    private int expiredCount;
    private Integer baselineCount;

    @Column(length = 1000)
    private String message;

    /** 배치로 돈 수집이면 그 실행(BATCH_JOB_EXECUTION) 번호 */
    private Long jobExecutionId;

    protected CollectionRun() {
    }

    static CollectionRun failed(SourceType source, Instant startedAt, Instant finishedAt, Throwable e) {
        CollectionRun r = new CollectionRun();
        r.source = source;
        r.status = CollectionStatus.FAILED;
        r.startedAt = startedAt;
        r.finishedAt = finishedAt;
        r.message = truncate(e.getClass().getSimpleName() + ": " + e.getMessage());
        return r;
    }

    /** 도중에 실패했지만 그 전까지 저장한 것이 있는 경우. */
    static CollectionRun failed(SourceType source, Instant startedAt, Instant finishedAt, Throwable e, ListingWriter.Totals saved) {
        CollectionRun r = failed(source, startedAt, finishedAt, e);
        r.fetchedCount = saved.fetched();
        r.skippedCount = saved.skipped();
        r.createdCount = saved.created();
        r.updatedCount = saved.updated();
        return r;
    }

    CollectionRun ofJobExecution(Long jobExecutionId) {
        this.jobExecutionId = jobExecutionId;
        return this;
    }

    static CollectionRun finished(SourceType source, CollectionStatus status, Instant startedAt, Instant finishedAt,
                                  int fetched, int skipped, int created, int updated, int expired,
                                  Integer baseline, String message) {
        CollectionRun r = new CollectionRun();
        r.source = source;
        r.status = status;
        r.startedAt = startedAt;
        r.finishedAt = finishedAt;
        r.fetchedCount = fetched;
        r.skippedCount = skipped;
        r.createdCount = created;
        r.updatedCount = updated;
        r.expiredCount = expired;
        r.baselineCount = baseline;
        r.message = truncate(message);
        return r;
    }

    private static String truncate(String s) {
        return s == null || s.length() <= 1000 ? s : s.substring(0, 1000);
    }

    public Long getId() { return id; }
    public SourceType getSource() { return source; }
    public CollectionStatus getStatus() { return status; }
    public int getFetchedCount() { return fetchedCount; }
    public int getSkippedCount() { return skippedCount; }
    public int getCreatedCount() { return createdCount; }
    public int getUpdatedCount() { return updatedCount; }
    public int getExpiredCount() { return expiredCount; }
    public Integer getBaselineCount() { return baselineCount; }
    public String getMessage() { return message; }
    public Long getJobExecutionId() { return jobExecutionId; }
}
