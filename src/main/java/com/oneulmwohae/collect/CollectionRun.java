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
}
