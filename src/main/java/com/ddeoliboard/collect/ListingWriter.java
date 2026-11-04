package com.ddeoliboard.collect;

import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import com.ddeoliboard.listing.Listing;
import com.ddeoliboard.listing.ListingRepository;
import com.ddeoliboard.listing.PriceSnapshot;
import com.ddeoliboard.listing.PriceSnapshotRepository;
import com.ddeoliboard.listing.SourceType;

/**
 * 수집 결과를 멱등하게 반영한다.
 * <ul>
 *   <li>(source, external_id) 기준 upsert — 같은 결과를 두 번 넣어도 그대로</li>
 *   <li>가격이 바뀐 경우에만 price_snapshot 한 줄</li>
 *   <li>이번에 안 보인 상품은 만료. 단, 수집량이 급감했으면(파서 깨짐 의심) 만료를 건너뛴다</li>
 * </ul>
 */
@Component
public class ListingWriter {

    private final ListingRepository listingRepository;
    private final PriceSnapshotRepository snapshotRepository;
    private final CollectionRunRepository runRepository;
    private final CollectionProperties properties;
    private final Clock clock;

    public ListingWriter(ListingRepository listingRepository,
                         PriceSnapshotRepository snapshotRepository,
                         CollectionRunRepository runRepository,
                         CollectionProperties properties,
                         Clock clock) {
        this.listingRepository = listingRepository;
        this.snapshotRepository = snapshotRepository;
        this.runRepository = runRepository;
        this.properties = properties;
        this.clock = clock;
    }

    @Transactional
    public CollectionRun write(SourceType source, Instant startedAt, List<CollectedListing> items) {
        Instant now = clock.instant();

        // 유효하지 않은 항목과 같은 external_id 중복은 건너뛴다 (중복이면 마지막 것 사용).
        Map<String, CollectedListing> valid = new LinkedHashMap<>();
        for (CollectedListing item : items) {
            if (item != null && item.isValid()) {
                valid.put(item.externalId(), item);
            }
        }
        int skipped = items.size() - valid.size();

        Map<String, Listing> existing = listingRepository
                .findBySourceAndExternalIdIn(source, valid.keySet()).stream()
                .collect(Collectors.toMap(Listing::getExternalId, Function.identity()));

        int created = 0;
        int updated = 0;
        for (CollectedListing item : valid.values()) {
            Listing listing = existing.get(item.externalId());
            if (listing == null) {
                listing = listingRepository.save(Listing.create(source, item, now));
                snapshotRepository.save(PriceSnapshot.of(listing, now));
                created++;
                continue;
            }
            boolean priceChanged = listing.priceDiffers(item);
            if (listing.refresh(item, now)) {
                updated++;
            }
            if (priceChanged) {
                snapshotRepository.save(PriceSnapshot.of(listing, now));
            }
        }

        Double baseline = runRepository.averageValidCountOfRecentSuccess(source.name(), properties.baselineRuns());
        Integer baselineCount = baseline == null ? null : (int) Math.round(baseline);
        String suspicion = suspicion(valid.size(), baseline);

        CollectionStatus status;
        int expired = 0;
        if (suspicion != null) {
            status = CollectionStatus.SUSPICIOUS;
        } else {
            status = CollectionStatus.SUCCESS;
            expired = listingRepository.expireNotSeenSince(source, startedAt, now);
        }

        return runRepository.save(CollectionRun.finished(source, status, startedAt, clock.instant(),
                items.size(), skipped, created, updated, expired, baselineCount, suspicion));
    }

    /** 파서가 조용히 깨졌을 가능성이 있으면 이유를, 아니면 null. */
    private String suspicion(int validCount, Double baseline) {
        if (validCount == 0) {
            return "유효한 항목이 0건";
        }
        if (baseline != null && validCount < baseline * properties.minFetchRatio()) {
            return "유효 %d건 < 최근 평균 %.0f건 × %.2f".formatted(validCount, baseline, properties.minFetchRatio());
        }
        return null;
    }
}
