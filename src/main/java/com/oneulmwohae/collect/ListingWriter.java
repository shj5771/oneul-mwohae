package com.oneulmwohae.collect;

import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import com.oneulmwohae.listing.Listing;
import com.oneulmwohae.listing.ListingRepository;
import com.oneulmwohae.listing.PriceSnapshot;
import com.oneulmwohae.listing.PriceSnapshotRepository;
import com.oneulmwohae.listing.SourceType;

/**
 * 수집 결과를 멱등하게 반영한다. 한 번에({@link #write}) 또는 나눠서({@link #upsert} 여러 번 + {@link #finish}).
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
    private final PriceDropProperties priceDrop;
    private final Clock clock;

    public ListingWriter(ListingRepository listingRepository,
                         PriceSnapshotRepository snapshotRepository,
                         CollectionRunRepository runRepository,
                         CollectionProperties properties,
                         PriceDropProperties priceDrop,
                         Clock clock) {
        this.listingRepository = listingRepository;
        this.snapshotRepository = snapshotRepository;
        this.runRepository = runRepository;
        this.properties = properties;
        this.priceDrop = priceDrop;
        this.clock = clock;
    }

    /** 한 번에 받아 온 수집 결과 전체를 반영한다 (배치를 쓰지 않는 소스용). */
    @Transactional
    public CollectionRun write(SourceType source, Instant startedAt, List<CollectedListing> items) {
        Totals totals = upsert(source, items, null);
        return finish(source, startedAt, totals, null);
    }

    /**
     * 수집 결과 일부(또는 전부)를 상품·가격 이력에 반영한다. 여러 번 나눠 불러도 된다.
     *
     * @param seenSince 이 시각 이후 이미 반영된 상품은 건너뛴다 — 나눠서 저장할 때 같은 상품이 다른 검색에 또 나와도
     *                  먼저 나온 것을 쓰기 위해. 한 번에 저장하면 null
     */
    @Transactional
    public Totals upsert(SourceType source, List<CollectedListing> items, Instant seenSince) {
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
        int alreadySeen = 0;
        for (CollectedListing item : valid.values()) {
            Listing listing = existing.get(item.externalId());
            if (listing == null) {
                listing = listingRepository.save(Listing.create(source, item, now));
                snapshotRepository.save(PriceSnapshot.of(listing, now));
                created++;
                continue;
            }
            if (seenSince != null && !listing.getLastSeenAt().isBefore(seenSince)) {
                alreadySeen++;
                continue;
            }
            boolean priceChanged = listing.priceDiffers(item);
            Integer oldPrice = listing.getPrice();
            if (listing.refresh(item, now)) {
                updated++;
            }
            if (priceChanged) {
                // 기준가 = 직전 30일 스냅샷 최저가와 바로 전 가격 중 낮은 값
                // (30일 넘게 가격이 그대로였으면 기간 안에 스냅샷이 없으므로 바로 전 가격을 같이 본다)
                Integer lowest = min(snapshotRepository.lowestPriceSince(listing, now.minus(priceDrop.lookback())), oldPrice);
                listing.recordPriceChange(lowest, now);
                snapshotRepository.save(PriceSnapshot.of(listing, now));
            }
        }
        // 이미 반영된 상품은 건수에서 뺀다 — 한 번에 저장하던 때의 건수(수상한 수집 기준)와 같은 뜻을 유지
        return new Totals(items.size() - alreadySeen, skipped, created, updated);
    }

    /**
     * 수집을 끝까지 마친 뒤에만 부른다: 수상한 수집인지 판정하고, 이번에 안 보인 상품을 만료시키고, 결과를 기록한다.
     *
     * @param startedAt 이 수집이 처음 시작된 시각. 재시작했더라도 처음 시각이어야 한다
     *                  (재시작 시각을 주면 실패 전에 저장한 상품이 '안 보인 상품'으로 만료된다)
     */
    @Transactional
    public CollectionRun finish(SourceType source, Instant startedAt, Totals totals, Long jobExecutionId) {
        Instant now = clock.instant();
        listingRepository.clearPriceDropsBefore(source, now.minus(priceDrop.showFor()));

        int validCount = totals.fetched() - totals.skipped();
        Double baseline = runRepository.averageValidCountOfRecentSuccess(source.name(), properties.baselineRuns());
        Integer baselineCount = baseline == null ? null : (int) Math.round(baseline);
        String suspicion = suspicion(validCount, baseline);

        CollectionStatus status;
        int expired = 0;
        if (suspicion != null) {
            status = CollectionStatus.SUSPICIOUS;
        } else {
            status = CollectionStatus.SUCCESS;
            expired = listingRepository.expireNotSeenSince(source, startedAt, now);
        }

        return runRepository.save(CollectionRun.finished(source, status, startedAt, clock.instant(),
                totals.fetched(), totals.skipped(), totals.created(), totals.updated(), expired, baselineCount, suspicion)
                .ofJobExecution(jobExecutionId));
    }

    /** 도중에 실패한 수집을 기록한다. 실패 전까지 저장한 건수는 그대로 남긴다. */
    public CollectionRun recordFailure(SourceType source, Instant startedAt, Throwable cause, Totals saved, Long jobExecutionId) {
        return runRepository.save(CollectionRun.failed(source, startedAt, clock.instant(), cause, saved)
                .ofJobExecution(jobExecutionId));
    }

    /** 수집 건수. fetched 는 건너뛴 것(skipped)을 포함한다. */
    public record Totals(int fetched, int skipped, int created, int updated) {

        public static final Totals ZERO = new Totals(0, 0, 0, 0);

        public Totals plus(Totals o) {
            return new Totals(fetched + o.fetched, skipped + o.skipped, created + o.created, updated + o.updated);
        }
    }

    private static Integer min(Integer a, Integer b) {
        if (a == null) return b;
        if (b == null) return a;
        return Math.min(a, b);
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
