package com.oneulmwohae.collect;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import com.oneulmwohae.IntegrationTest;
import com.oneulmwohae.MutableClock;
import com.oneulmwohae.feed.DealFeedService;
import com.oneulmwohae.feed.DealItem;
import com.oneulmwohae.feed.FeedRequest;
import com.oneulmwohae.feed.FeedSort;
import com.oneulmwohae.listing.SourceType;

/** 정가가 없는 소스의 '가격 인하' = 직전 30일 최저가보다 낮아졌을 때만. */
@IntegrationTest
class PriceDropTest {

    @Autowired ListingWriter writer;
    @Autowired DealFeedService feed;
    @Autowired JdbcTemplate jdbc;
    @Autowired Clock clock;

    @BeforeEach
    void clean() {
        jdbc.execute("TRUNCATE price_snapshot, listing_seen, listing, collection_run, place RESTART IDENTITY CASCADE");
    }

    @Test
    void 최근_최저가보다_내려가면_인하로_표시되고_할인순_상단에_온다() {
        collectAt(0, item("A", 25_000), item("B", 10_000));
        collectAt(1, item("A", 21_250), item("B", 10_000));   // A 15% 인하

        DealItem a = first();
        assertThat(a.title()).isEqualTo("상품 A");
        assertThat(a.dropRate()).isEqualTo(15);
        assertThat(a.dropReferencePrice()).isEqualTo(25_000);
        assertThat(a.dealRate()).isEqualTo(15);
        assertThat(a.discountRate()).isZero();                 // 판매처 할인율은 여전히 없음
    }

    @Test
    void 올렸다가_내린_가짜_할인은_인하로_보지_않는다() {
        collectAt(0, item("A", 20_000));
        collectAt(1, item("A", 25_000));                       // 할인 직전에 가격 인상
        collectAt(2, item("A", 21_000));                       // 직전 대비 16% '할인'처럼 보이지만

        assertThat(first().dropRate()).isZero();               // 30일 최저가 20,000원보다 비싸다
    }

    @Test
    void 다시_오르면_인하_표시가_사라진다() {
        collectAt(0, item("A", 20_000));
        collectAt(1, item("A", 15_000));
        assertThat(first().dropRate()).isEqualTo(25);

        collectAt(2, item("A", 18_000));                       // 최저가(15,000)보다 비쌈

        assertThat(first().dropRate()).isZero();
    }

    @Test
    void 기준가는_최근_30일만_본다() {
        collectAt(0, item("A", 10_000));
        collectAt(1, item("A", 30_000));                       // 이후 40일 동안 30,000원 유지
        collectAt(41, item("A", 27_000));                      // 40일 전 10,000원은 기준에서 빠짐

        DealItem a = first();
        assertThat(a.dropReferencePrice()).isEqualTo(30_000);
        assertThat(a.dropRate()).isEqualTo(10);
    }

    @Test
    void 인하_표시는_14일이_지나면_내린다() {
        collectAt(0, item("A", 20_000));
        collectAt(1, item("A", 15_000));
        collectAt(10, item("A", 15_000));
        assertThat(first().dropRate()).isEqualTo(25);          // 9일째: 유지

        collectAt(16, item("A", 15_000));                      // 15일째

        assertThat(first().dropRate()).isZero();
    }

    // --- helpers ---

    private int day = 0;

    /** 시작일 기준 d일째에 수집 */
    private void collectAt(int d, CollectedListing... items) {
        ((MutableClock) clock).advance(Duration.ofDays(d - day));
        day = d;
        writer.write(SourceType.MYREALTRIP, clock.instant(), List.of(items));
    }

    private DealItem first() {
        return feed.find(new FeedRequest(null, null, null, FeedSort.DISCOUNT, null, null, null, 1, null)).items().getFirst();
    }

    private static CollectedListing item(String id, int price) {
        return new CollectedListing(id, "상품 " + id, "https://example.com/" + id, null, "TICKET",
                price, null, null, null, null, null);
    }
}
