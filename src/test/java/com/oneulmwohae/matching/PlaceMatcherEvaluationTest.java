package com.oneulmwohae.matching;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import com.oneulmwohae.IntegrationTest;

/**
 * 직접 라벨링한 마이리얼트립 부산 상품 70개(2026-11-04 수집)로 매칭 품질을 잰다.
 * 라벨 = 상품이 실제로 이용되는 TourAPI 장소. 해당 장소가 목록에 없으면 빈칸(매칭되면 안 됨).
 * 매칭 규칙(정규화, min-score, min-margin)을 바꾸면 이 테스트로 다시 재고 README 수치를 고칠 것.
 */
@IntegrationTest
class PlaceMatcherEvaluationTest {

    @Autowired PlaceMatcher matcher;
    @Autowired JdbcTemplate jdbc;
    @Autowired Clock clock;

    @Test
    void 라벨_데이터로_정밀도와_재현율을_잰다() {
        jdbc.execute("TRUNCATE price_snapshot, listing_seen, listing, collection_run, place RESTART IDENTITY CASCADE");
        MatchingFixtures.loadPlaces(jdbc, clock.instant());
        List<MatchingFixtures.Label> labels = MatchingFixtures.labels();
        for (var l : labels) {
            MatchingFixtures.insertListing(jdbc, l.productId(), l.category(), l.title(), clock.instant());
        }

        matcher.matchPending();

        int tp = 0, fp = 0, fn = 0, tn = 0;
        List<String> mistakes = new ArrayList<>();
        for (var l : labels) {
            String actual = jdbc.queryForObject("""
                    SELECT p.content_id FROM listing li LEFT JOIN place p ON p.id = li.place_id
                     WHERE li.source = 'MYREALTRIP' AND li.external_id = ?
                    """, String.class, l.productId());
            String expected = l.expectedPlaceId();
            if (actual == null && expected == null) tn++;
            else if (actual != null && actual.equals(expected)) tp++;
            else {
                if (actual != null) fp++;          // 엉뚱한 장소를 붙임 (가장 나쁜 경우)
                if (expected != null) fn++;        // 붙여야 할 장소를 못 붙임
                mistakes.add("%s → 기대 %s, 실제 %s".formatted(l.title(), expected, actual));
            }
        }
        double precision = tp / (double) (tp + fp);
        double recall = tp / (double) (tp + fn);
        System.out.printf("[매칭 평가] 상품 %d, 정답 있음 %d | TP %d FP %d FN %d TN %d | 정밀도 %.3f 재현율 %.3f%n",
                labels.size(), labels.stream().filter(l -> l.expectedPlaceId() != null).count(),
                tp, fp, fn, tn, precision, recall);
        mistakes.forEach(m -> System.out.println("  틀림: " + m));

        // 현재 규칙의 기준선. 규칙을 고쳤을 때 이보다 나빠지면 실패한다.
        assertThat(precision).isGreaterThanOrEqualTo(0.95);
        assertThat(recall).isGreaterThanOrEqualTo(0.90);
    }
}
