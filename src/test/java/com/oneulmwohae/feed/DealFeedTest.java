package com.oneulmwohae.feed;

import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

import com.oneulmwohae.IntegrationTest;

@IntegrationTest
class DealFeedTest {

    // 해운대 기준. 서면 약 9km, 경주 약 78km
    static final double HAEUNDAE_LAT = 35.1587, HAEUNDAE_LNG = 129.1604;
    static final double SEOMYEON_LAT = 35.1577, SEOMYEON_LNG = 129.0596;
    static final double GYEONGJU_LAT = 35.8562, GYEONGJU_LNG = 129.2247;

    @Autowired DealFeedService feedService;
    @Autowired JdbcTemplate jdbc;
    @Autowired MockMvc mvc;
    @Autowired Clock clock;

    @BeforeEach
    void clean() {
        jdbc.execute("TRUNCATE price_snapshot, listing_seen, listing, collection_run, place RESTART IDENTITY");
    }

    @Test
    void 할인율은_정가와_판매가로_DB가_계산하고_높은_순으로_나온다() {
        insert("반값", 50_000, 100_000);      // 50%
        insert("정가없음", 30_000, null);      // 0%
        insert("삼할", 70_000, 100_000);      // 30%
        insert("정가보다비쌈", 120_000, 100_000); // 0%

        FeedResponse res = feedService.find(request().build());

        assertThat(res.items()).extracting(DealItem::title).startsWith("반값", "삼할");
        assertThat(res.items()).extracting(DealItem::discountRate).containsExactly(50, 30, 0, 0);
    }

    @Test
    void 커서로_끝까지_넘기면_중복도_누락도_없다() {
        // 할인율이 같은 상품을 섞어서 동점 처리(id로 순서 고정)를 확인
        for (int i = 0; i < 7; i++) {
            insert("상품" + i, 100_000 - (i % 3) * 10_000, 100_000);
        }

        List<Long> seen = new ArrayList<>();
        String cursor = null;
        int pages = 0;
        do {
            FeedResponse res = feedService.find(request().cursor(cursor).size(3).build());
            res.items().forEach(it -> seen.add(it.id()));
            cursor = res.nextCursor();
            pages++;
        } while (cursor != null);

        assertThat(pages).isEqualTo(3);
        assertThat(seen).hasSize(7).doesNotHaveDuplicates();
    }

    @Test
    void 커서_도중에_새_상품이_들어와도_다음_페이지가_밀리지_않는다() {
        for (int i = 0; i < 4; i++) {
            insert("상품" + i, 50_000, 100_000);
        }
        FeedResponse first = feedService.find(request().size(2).build());

        insert("새로들어온반값", 50_000, 100_000); // OFFSET 방식이면 다음 페이지가 한 칸 밀린다

        FeedResponse second = feedService.find(request().size(2).cursor(first.nextCursor()).build());
        List<Long> firstIds = first.items().stream().map(DealItem::id).toList();
        assertThat(second.items()).extracting(DealItem::id).doesNotContainAnyElementsOf(firstIds);
    }

    @Test
    void 반경_안의_상품만_가까운_순으로_나온다() {
        insertAt("경주", GYEONGJU_LAT, GYEONGJU_LNG);
        insertAt("서면", SEOMYEON_LAT, SEOMYEON_LNG);
        insertAt("해운대", HAEUNDAE_LAT, HAEUNDAE_LNG);
        insert("위치없음", 10_000, 20_000);

        FeedResponse res = feedService.find(request()
                .at(HAEUNDAE_LAT, HAEUNDAE_LNG).radiusKm(20.0).sort(FeedSort.DISTANCE).build());

        assertThat(res.items()).extracting(DealItem::title).containsExactly("해운대", "서면");
        assertThat(res.items().get(1).distanceMeters()).isBetween(8_000, 10_500);
    }

    @Test
    void 거리순도_커서로_이어서_볼_수_있다() {
        insertAt("해운대", HAEUNDAE_LAT, HAEUNDAE_LNG);
        insertAt("서면", SEOMYEON_LAT, SEOMYEON_LNG);
        insertAt("경주", GYEONGJU_LAT, GYEONGJU_LNG);

        FeedResponse first = feedService.find(request()
                .at(HAEUNDAE_LAT, HAEUNDAE_LNG).sort(FeedSort.DISTANCE).size(2).build());
        FeedResponse second = feedService.find(request()
                .at(HAEUNDAE_LAT, HAEUNDAE_LNG).sort(FeedSort.DISTANCE).size(2).cursor(first.nextCursor()).build());

        assertThat(first.items()).extracting(DealItem::title).containsExactly("해운대", "서면");
        assertThat(second.items()).extracting(DealItem::title).containsExactly("경주");
        assertThat(second.nextCursor()).isNull();
    }

    @Test
    void 만료되었거나_판매기간이_지난_상품은_안_나온다() {
        Instant now = clock.instant();
        insert("정상", 1, 2);
        long expired = insert("만료", 1, 2);
        jdbc.update("UPDATE listing SET status = 'EXPIRED' WHERE id = ?", expired);
        long ended = insert("판매종료", 1, 2);
        jdbc.update("UPDATE listing SET sale_ends_at = ? WHERE id = ?", Timestamp.from(now.minusSeconds(1)), ended);

        assertThat(feedService.find(request().build()).items()).extracting(DealItem::title).containsExactly("정상");
    }

    @Test
    void 마감임박순은_마감일_있는_상품만_빠른_순으로() {
        Instant now = clock.instant();
        long late = insert("일주일뒤", 1, 2);
        long soon = insert("내일", 1, 2);
        insert("마감없음", 1, 2);
        jdbc.update("UPDATE listing SET sale_ends_at = ? WHERE id = ?", Timestamp.from(now.plus(Duration.ofDays(7))), late);
        jdbc.update("UPDATE listing SET sale_ends_at = ? WHERE id = ?", Timestamp.from(now.plus(Duration.ofDays(1))), soon);

        FeedResponse res = feedService.find(request().sort(FeedSort.ENDING_SOON).build());

        assertThat(res.items()).extracting(DealItem::title).containsExactly("내일", "일주일뒤");
    }

    @Test
    void 최소할인율과_카테고리로_거른다() {
        insert("반값", 50_000, 100_000);
        insert("일할", 90_000, 100_000);
        long theme = insert("반값테마파크", 50_000, 100_000);
        jdbc.update("UPDATE listing SET category = 'THEME_PARK' WHERE id = ?", theme);

        assertThat(feedService.find(request().minDiscount(40).build()).items())
                .extracting(DealItem::title).containsExactlyInAnyOrder("반값", "반값테마파크");
        assertThat(feedService.find(request().minDiscount(40).category("THEME_PARK").build()).items())
                .extracting(DealItem::title).containsExactly("반값테마파크");
    }

    @Test
    void API_정상_응답() throws Exception {
        insert("반값", 50_000, 100_000);

        mvc.perform(get("/api/deals").param("size", "10"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].title").value("반값"))
                .andExpect(jsonPath("$.items[0].discountRate").value(50))
                .andExpect(jsonPath("$.nextCursor").doesNotExist());
    }

    @Test
    void API_잘못된_요청은_400() throws Exception {
        mvc.perform(get("/api/deals").param("sort", "DISTANCE"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.details[0]").value(containsString("lat/lng")));

        mvc.perform(get("/api/deals").param("lat", "35.1"))
                .andExpect(status().isBadRequest());

        mvc.perform(get("/api/deals").param("size", "500"))
                .andExpect(status().isBadRequest());

        mvc.perform(get("/api/deals").param("cursor", "garbage!!"))
                .andExpect(status().isBadRequest());

        // 할인율순에서 받은 커서를 마감임박순에 쓰면 거절
        String discountCursor = FeedCursor.ofDiscount(50, 1).encode();
        mvc.perform(get("/api/deals").param("sort", "ENDING_SOON").param("cursor", discountCursor))
                .andExpect(status().isBadRequest());
    }

    @Test
    void 같은_장소_상품은_가장_싼_것_하나만_대표로_나오고_개수를_알려준다() {
        long kidsWorld = place("벡스코 상상체험 키즈월드");
        long aquarium = place("부산 아쿠아리움");
        long cheap = attach(insert("[부산] 키즈월드 (MRT)", 15_500, null), kidsWorld);
        attach(insert("[부산] 키즈월드 종일권", 18_000, null), kidsWorld);
        attach(insert("키즈월드 가격미정", null, null), kidsWorld);
        attach(insert("아쿠아리움 입장권", 21_500, null), aquarium);
        insert("장소 모르는 상품", 9_000, null);

        FeedResponse res = feedService.find(request().build());

        assertThat(res.items()).extracting(DealItem::title)
                .containsExactlyInAnyOrder("[부산] 키즈월드 (MRT)", "아쿠아리움 입장권", "장소 모르는 상품");
        DealItem rep = res.items().stream().filter(i -> i.id() == cheap).findFirst().orElseThrow();
        assertThat(rep.offerCount()).isEqualTo(3);
        assertThat(rep.placeId()).isEqualTo(kidsWorld);

        // 장소를 지정하면 묶지 않고 전부
        assertThat(feedService.find(request().placeId(kidsWorld).build()).items()).hasSize(3);
    }

    @Test
    void 대표는_필터를_통과한_상품_중에서_고른다() {
        long place = place("부산 아쿠아리움");
        attach(insert("정가 할인 입장권", 30_000, 60_000), place);   // 50%
        attach(insert("더 싼 할인없는 입장권", 20_000, null), place); // 0%

        FeedResponse res = feedService.find(request().minDiscount(30).build());

        // 더 싼 상품이 필터에서 빠졌으므로 남은 상품이 대표가 되어야 한다 (아예 사라지면 안 됨)
        assertThat(res.items()).extracting(DealItem::title).containsExactly("정가 할인 입장권");
        assertThat(res.items().getFirst().offerCount()).isEqualTo(1);
    }

    @Test
    void 대표가_만료되면_다음으로_싼_상품이_대표가_된다() {
        long place = place("부산 아쿠아리움");
        long cheapest = attach(insert("싼 것", 10_000, null), place);
        attach(insert("다음", 12_000, null), place);
        jdbc.update("UPDATE listing SET status = 'EXPIRED' WHERE id = ?", cheapest);

        assertThat(feedService.find(request().build()).items()).extracting(DealItem::title).containsExactly("다음");
    }

    // --- helpers ---

    private long place(String title) {
        return jdbc.queryForObject("""
                INSERT INTO place (content_id, content_type, title, location, synced_at)
                VALUES (?, 12, ?, ST_SetSRID(ST_MakePoint(129.13, 35.17), 4326), now()) RETURNING id
                """, Long.class, "c" + title.hashCode(), title);
    }

    private long attach(long listingId, long placeId) {
        jdbc.update("UPDATE listing SET place_id = ? WHERE id = ?", placeId, listingId);
        return listingId;
    }

    private long insert(String title, Integer price, Integer originalPrice) {
        return insertRow(title, price, originalPrice, null, null);
    }

    private long insertAt(String title, double lat, double lng) {
        return insertRow(title, 10_000, 20_000, lat, lng);
    }

    private long insertRow(String title, Integer price, Integer originalPrice, Double lat, Double lng) {
        Timestamp now = Timestamp.from(clock.instant());
        return jdbc.queryForObject("""
                INSERT INTO listing (source, external_id, title, url, category, price, original_price, location,
                                     status, content_hash, first_seen_at, last_seen_at, updated_at)
                VALUES ('FRIP', ?, ?, 'https://example.com', 'WATER', ?, ?,
                        CASE WHEN ?::float8 IS NULL THEN NULL ELSE ST_SetSRID(ST_MakePoint(?, ?), 4326) END,
                        'ACTIVE', 'x', ?, ?, ?)
                RETURNING id
                """, Long.class, title, title, price, originalPrice, lat, lng, lat, now, now, now);
    }

    private static Builder request() {
        return new Builder();
    }

    private static class Builder {
        Double lat, lng, radiusKm;
        FeedSort sort;
        Integer minDiscount, size;
        String cursor, category;
        Long placeId;

        Builder at(double lat, double lng) { this.lat = lat; this.lng = lng; return this; }
        Builder radiusKm(Double r) { this.radiusKm = r; return this; }
        Builder sort(FeedSort s) { this.sort = s; return this; }
        Builder minDiscount(Integer m) { this.minDiscount = m; return this; }
        Builder size(Integer s) { this.size = s; return this; }
        Builder cursor(String c) { this.cursor = c; return this; }
        Builder category(String c) { this.category = c; return this; }
        Builder placeId(Long p) { this.placeId = p; return this; }

        FeedRequest build() {
            return new FeedRequest(lat, lng, radiusKm, sort, category, minDiscount, cursor, size, placeId);
        }
    }
}
