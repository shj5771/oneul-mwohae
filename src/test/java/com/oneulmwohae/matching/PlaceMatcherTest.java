package com.oneulmwohae.matching;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import com.oneulmwohae.IntegrationTest;
import com.oneulmwohae.MutableClock;
import com.oneulmwohae.collect.CollectedListing;
import com.oneulmwohae.collect.ListingWriter;
import com.oneulmwohae.feed.DealFeedService;
import com.oneulmwohae.feed.DealItem;
import com.oneulmwohae.feed.FeedRequest;
import com.oneulmwohae.feed.FeedSort;
import com.oneulmwohae.listing.SourceType;

@IntegrationTest
class PlaceMatcherTest {

    @Autowired PlaceMatcher matcher;
    @Autowired ListingWriter writer;
    @Autowired DealFeedService feed;
    @Autowired JdbcTemplate jdbc;
    @Autowired Clock clock;

    @BeforeEach
    void setUp() {
        jdbc.execute("TRUNCATE price_snapshot, listing_seen, listing, collection_run, place RESTART IDENTITY CASCADE");
        place("2815627", "롯데월드 어드벤처 부산", 35.1960, 129.2125);
        place("2496023", "키자니아 부산", 35.1690, 129.1300);
        place("3009050", "부산요트투어 고고요트", 35.1560, 129.1460);
        place("3065360", "부산 요트투어 요트야", 35.1570, 129.1470);
    }

    @Test
    void 매칭되면_장소_좌표가_붙어서_거리순_피드에_나온다() {
        collect(item("1", "[부산] 롯데월드 어드벤처 부산 (~26/12/06)", "TICKET"));

        PlaceMatcher.Result r = matcher.matchPending();

        assertThat(r.matched()).isEqualTo(1);
        List<DealItem> near = feed.find(new FeedRequest(35.1960, 129.2125, 1.0, FeedSort.DISTANCE,
                null, null, null, null, null)).items();
        assertThat(near).extracting(DealItem::title).containsExactly("[부산] 롯데월드 어드벤처 부산 (~26/12/06)");
    }

    @Test
    void 투어처럼_대상_카테고리가_아니면_비교하지_않는다() {
        collect(item("1", "롯데월드 어드벤처 부산 + 해동용궁사 투어", "TOUR"));

        assertThat(matcher.matchPending().examined()).isZero();
    }

    @Test
    void 비슷한_후보가_둘이면_붙이지_않는다() {
        // 상품명이 지점을 밝히지 않아 두 지점과 똑같이 겹친다 → 어느 쪽인지 모르므로 위치를 붙이지 않는다
        place("9000001", "아쿠아리움 해운대점", 35.159, 129.160);
        place("9000002", "아쿠아리움 광안리점", 35.153, 129.118);
        collect(item("1", "[부산] 아쿠아리움 입장권", "TICKET"));

        matcher.matchPending();

        assertThat(placeOf("1")).isNull();
    }

    @Test
    void 한_번_비교한_상품은_내용이_바뀌기_전까지_다시_비교하지_않는다() {
        collect(item("1", "[부산] 키자니아 부산점 예매권", "KIDS"));
        assertThat(matcher.matchPending().examined()).isEqualTo(1);

        tick();
        collect(item("1", "[부산] 키자니아 부산점 예매권", "KIDS")); // 같은 내용으로 다시 수집
        assertThat(matcher.matchPending().examined()).isZero();
    }

    @Test
    void 다시_수집돼도_매칭으로_얻은_위치는_유지되고_이름이_바뀌면_다시_비교한다() {
        collect(item("1", "[부산] 키자니아 부산점 예매권", "KIDS"));
        matcher.matchPending();
        assertThat(placeOf("1")).isEqualTo("2496023");

        tick();
        collect(item("1", "[부산] 키자니아 부산점 예매권", "KIDS", 9_000)); // 가격만 바뀜
        assertThat(hasLocation("1")).isTrue();

        tick();
        collect(item("1", "[부산] 전혀 다른 원데이 공방", "KIDS"));
        PlaceMatcher.Result r = matcher.matchPending();
        assertThat(r.examined()).isEqualTo(1);
        assertThat(placeOf("1")).isNull();
        assertThat(hasLocation("1")).isFalse(); // 예전 매칭의 위치도 지운다
    }

    // --- helpers ---

    private void collect(CollectedListing... items) {
        writer.write(SourceType.MYREALTRIP, clock.instant(), List.of(items));
    }

    private void tick() {
        ((MutableClock) clock).advance(Duration.ofHours(1));
    }

    private String placeOf(String productId) {
        return jdbc.queryForObject("""
                SELECT p.content_id FROM listing l LEFT JOIN place p ON p.id = l.place_id
                 WHERE l.source = 'MYREALTRIP' AND l.external_id = ?""", String.class, productId);
    }

    private boolean hasLocation(String productId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT location IS NOT NULL FROM listing WHERE source = 'MYREALTRIP' AND external_id = ?",
                Boolean.class, productId));
    }

    private void place(String contentId, String title, double lat, double lng) {
        jdbc.update("""
                INSERT INTO place (content_id, content_type, title, location, synced_at)
                VALUES (?, 12, ?, ST_SetSRID(ST_MakePoint(?, ?), 4326), ?)
                """, contentId, title, lng, lat, Timestamp.from(clock.instant()));
    }

    private static CollectedListing item(String id, String title, String category) {
        return item(id, title, category, 10_000);
    }

    private static CollectedListing item(String id, String title, String category, int price) {
        return new CollectedListing(id, title, "https://example.com/" + id, null, category,
                price, null, null, null, null, null);
    }
}
