package com.ddeoliboard.collect;

import java.time.Clock;
import java.time.Instant;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 소스 하나를 수집한다. 네트워크 호출(fetch)은 트랜잭션 밖, 저장은 {@link ListingWriter} 의 트랜잭션 안.
 * 어떤 예외가 나도 여기서 CollectionRun 으로 기록하고 끝낸다 — 한 소스의 실패가 다른 소스로 번지지 않게.
 */
@Service
public class CollectionService {

    private static final Logger log = LoggerFactory.getLogger(CollectionService.class);

    private final ListingWriter writer;
    private final CollectionRunRepository runRepository;
    private final Clock clock;

    public CollectionService(ListingWriter writer, CollectionRunRepository runRepository, Clock clock) {
        this.writer = writer;
        this.runRepository = runRepository;
        this.clock = clock;
    }

    public CollectionRun collect(DealSource source) {
        Instant startedAt = clock.instant();
        List<CollectedListing> items;
        try {
            items = source.fetch();
        } catch (Exception e) {
            log.warn("fetch 실패 source={}", source.type(), e);
            return runRepository.save(CollectionRun.failed(source.type(), startedAt, clock.instant(), e));
        }

        try {
            CollectionRun run = writer.write(source.type(), startedAt, items);
            log.info("수집 완료 source={} status={} fetched={} created={} updated={} expired={}",
                    run.getSource(), run.getStatus(), run.getFetchedCount(),
                    run.getCreatedCount(), run.getUpdatedCount(), run.getExpiredCount());
            return run;
        } catch (RuntimeException e) {
            // 저장 트랜잭션은 롤백됨. 실패 기록은 별도 트랜잭션으로 남긴다.
            log.error("저장 실패 source={}", source.type(), e);
            return runRepository.save(CollectionRun.failed(source.type(), startedAt, clock.instant(), e));
        }
    }
}
