package com.oneulmwohae.collect;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import com.oneulmwohae.IntegrationTest;
import com.oneulmwohae.MutableClock;
import com.oneulmwohae.listing.Listing;
import com.oneulmwohae.listing.ListingRepository;
import com.oneulmwohae.listing.ListingStatus;
import com.oneulmwohae.listing.PriceSnapshotRepository;
import com.oneulmwohae.listing.SourceType;

@IntegrationTest
class CollectionServiceTest {

    @Autowired CollectionService collectionService;
    @Autowired ListingRepository listingRepository;
    @Autowired PriceSnapshotRepository snapshotRepository;
    @Autowired JdbcTemplate jdbc;
    @Autowired Clock clock;

    @BeforeEach
    void clean() {
        jdbc.execute("TRUNCATE price_snapshot, listing_seen, listing, collection_run RESTART IDENTITY");
    }

    @Test
    void 처음_수집하면_상품과_가격이력이_생긴다() {
        CollectionRun run = collect(item("A", 50_000, 100_000), item("B", 30_000, null));

        assertThat(run.getStatus()).isEqualTo(CollectionStatus.SUCCESS);
        assertThat(run.getCreatedCount()).isEqualTo(2);
        assertThat(listingRepository.count()).isEqualTo(2);
        assertThat(snapshotRepository.count()).isEqualTo(2);

        Listing a = find("A");
        assertThat(a.getLocation().getX()).isEqualTo(129.16);   // 경도
        assertThat(a.getLocation().getY()).isEqualTo(35.16);    // 위도
    }

    @Test
    void 같은_결과를_다시_수집해도_중복이나_변경이_없다() {
        collect(item("A", 50_000, 100_000));
        tick();
        CollectionRun second = collect(item("A", 50_000, 100_000));

        assertThat(second.getCreatedCount()).isZero();
        assertThat(second.getUpdatedCount()).isZero();
        assertThat(listingRepository.count()).isEqualTo(1);
        assertThat(snapshotRepository.count()).isEqualTo(1);
    }

    @Test
    void 변동_없는_상품은_상품_행을_쓰지_않고_확인_표시만_갱신한다() {
        collect(item("A", 50_000, 100_000));
        String rowBefore = jdbc.queryForObject("SELECT xmin::text FROM listing", String.class);
        java.sql.Timestamp seenBefore = jdbc.queryForObject("SELECT seen_at FROM listing_seen", java.sql.Timestamp.class);
        tick();
        collect(item("A", 50_000, 100_000));

        // xmin 은 그 행을 마지막으로 쓴 트랜잭션 — 그대로면 두 번째 수집이 상품 행을 쓰지 않은 것
        assertThat(jdbc.queryForObject("SELECT xmin::text FROM listing", String.class)).isEqualTo(rowBefore);
        assertThat(jdbc.queryForObject("SELECT seen_at FROM listing_seen", java.sql.Timestamp.class)).isAfter(seenBefore);
        assertThat(find("A").getStatus()).isEqualTo(ListingStatus.ACTIVE);
    }

    @Test
    void 가격이_바뀌면_가격이력이_한_줄_쌓인다() {
        collect(item("A", 50_000, 100_000));
        tick();
        CollectionRun second = collect(item("A", 40_000, 100_000));

        assertThat(second.getUpdatedCount()).isEqualTo(1);
        Listing a = find("A");
        assertThat(a.getPrice()).isEqualTo(40_000);
        assertThat(snapshotRepository.findByListingOrderByCapturedAtAsc(a))
                .extracting(s -> s.getPrice())
                .containsExactly(50_000, 40_000);
    }

    @Test
    void 이번_수집에서_빠진_상품은_만료되고_다시_나타나면_살아난다() {
        collect(item("A", 1, null), item("B", 1, null));
        tick();
        CollectionRun second = collect(item("A", 1, null));

        assertThat(second.getExpiredCount()).isEqualTo(1);
        assertThat(find("B").getStatus()).isEqualTo(ListingStatus.EXPIRED);

        tick();
        collect(item("A", 1, null), item("B", 1, null));
        assertThat(find("B").getStatus()).isEqualTo(ListingStatus.ACTIVE);
    }

    @Test
    void 수집량이_평소보다_급감하면_수상한_수집으로_보고_만료하지_않는다() {
        List<CollectedListing> hundred = items(100);
        collect(hundred);
        tick();
        collect(hundred);
        tick();

        // 파서가 깨져서 3건만 나왔다고 가정
        CollectionRun broken = collect(hundred.subList(0, 3));

        assertThat(broken.getStatus()).isEqualTo(CollectionStatus.SUSPICIOUS);
        assertThat(broken.getBaselineCount()).isEqualTo(100);
        assertThat(broken.getExpiredCount()).isZero();
        assertThat(listingRepository.findAll())
                .allMatch(l -> l.getStatus() == ListingStatus.ACTIVE);
    }

    @Test
    void 깨진_항목은_건너뛰고_나머지는_저장한다() {
        CollectionRun run = collect(
                item("A", 1, null),
                new CollectedListing("B", " ", "https://x", null, null, 1, null, null, null, null, null),
                new CollectedListing("C", "음수 가격", "https://x", null, null, -1, null, null, null, null, null));

        assertThat(run.getFetchedCount()).isEqualTo(3);
        assertThat(run.getSkippedCount()).isEqualTo(2);
        assertThat(listingRepository.count()).isEqualTo(1);
    }

    @Test
    void fetch가_실패하면_기존_데이터는_그대로_두고_실패를_기록한다() {
        collect(item("A", 1, null));
        tick();

        CollectionRun run = collectionService.collect(new FakeSource(() -> {
            throw new IllegalStateException("HTTP 503");
        }));

        assertThat(run.getStatus()).isEqualTo(CollectionStatus.FAILED);
        assertThat(run.getMessage()).contains("HTTP 503");
        assertThat(find("A").getStatus()).isEqualTo(ListingStatus.ACTIVE);
    }

    // --- helpers ---

    private CollectionRun collect(CollectedListing... items) {
        return collect(List.of(items));
    }

    private CollectionRun collect(List<CollectedListing> items) {
        return collectionService.collect(new FakeSource(() -> new ArrayList<>(items)));
    }

    private Listing find(String externalId) {
        return listingRepository.findBySourceAndExternalId(SourceType.FRIP, externalId).orElseThrow();
    }

    private void tick() {
        ((MutableClock) clock).advance(Duration.ofHours(3));
    }

    private static List<CollectedListing> items(int n) {
        return IntStream.range(0, n).mapToObj(i -> item("ID-" + i, 10_000, null)).toList();
    }

    private static CollectedListing item(String id, Integer price, Integer originalPrice) {
        return new CollectedListing(id, "해운대 요트투어 " + id, "https://example.com/" + id, null, "WATER",
                price, originalPrice, 35.16, 129.16, "부산 해운대구", null);
    }

    private record FakeSource(Fetcher fetcher) implements DealSource {
        @Override public SourceType type() { return SourceType.FRIP; }
        @Override public List<CollectedListing> fetch() throws Exception { return fetcher.fetch(); }
    }

    @FunctionalInterface
    private interface Fetcher {
        List<CollectedListing> fetch() throws Exception;
    }
}
