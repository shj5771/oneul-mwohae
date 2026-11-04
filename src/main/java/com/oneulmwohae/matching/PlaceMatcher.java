package com.oneulmwohae.matching;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * 위치가 없는 상품(마이리얼트립)을 TourAPI 장소와 이름으로 맞춰 위치를 붙인다.
 * 점수 = pg_trgm word_similarity 를 양방향으로 잰 값 중 큰 값. 이름은 DB 함수 match_name() 으로 정규화한다.
 */
@Component
public class PlaceMatcher {

    private final NamedParameterJdbcTemplate jdbc;
    private final MatchingProperties properties;
    private final Clock clock;

    public PlaceMatcher(NamedParameterJdbcTemplate jdbc, MatchingProperties properties, Clock clock) {
        this.jdbc = jdbc;
        this.properties = properties;
        this.clock = clock;
    }

    public record Result(int examined, int matched) {
    }

    record Candidate(long listingId, Long placeId, double score, int rank) {
    }

    /** 아직 비교하지 않았거나, 비교 뒤에 내용이 바뀐 상품만 다시 비교한다. */
    @Transactional
    public Result matchPending() {
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("sources", properties.sources().stream().map(Enum::name).toList())
                .addValue("categories", properties.categories());
        List<Candidate> rows = jdbc.query("""
                SELECT l.id AS listing_id, c.place_id, c.score, c.rank
                  FROM listing l
                  LEFT JOIN LATERAL (
                        SELECT p.id AS place_id, s.score,
                               row_number() OVER (ORDER BY s.score DESC, p.id) AS rank
                          FROM place p
                          CROSS JOIN LATERAL (SELECT greatest(
                                  word_similarity(p.match_key, match_name(l.title)),
                                  word_similarity(match_name(l.title), p.match_key)) AS score) s
                         WHERE length(p.match_key) >= 2
                         ORDER BY s.score DESC, p.id
                         LIMIT 2
                  ) c ON true
                 WHERE l.source IN (:sources)
                   AND l.category IN (:categories)
                   AND l.status = 'ACTIVE'
                   AND (l.matched_at IS NULL OR l.matched_at < l.updated_at)
                """, params, (rs, i) -> new Candidate(
                rs.getLong("listing_id"),
                rs.getObject("place_id", Long.class),
                rs.getDouble("score"),
                rs.getInt("rank")));

        Map<Long, List<Candidate>> byListing = rows.stream()
                .collect(Collectors.groupingBy(Candidate::listingId));
        OffsetDateTime now = OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);

        int matched = 0;
        for (Map.Entry<Long, List<Candidate>> e : byListing.entrySet()) {
            List<Candidate> top = e.getValue().stream()
                    .filter(c -> c.placeId() != null)
                    .sorted((a, b) -> Integer.compare(a.rank(), b.rank()))
                    .toList();
            Candidate best = top.isEmpty() ? null : top.get(0);
            double second = top.size() > 1 ? top.get(1).score() : 0;
            boolean accept = best != null
                    && best.score() >= properties.minScore()
                    && best.score() - second >= properties.minMargin();

            MapSqlParameterSource p = new MapSqlParameterSource()
                    .addValue("id", e.getKey())
                    .addValue("placeId", accept ? best.placeId() : null)
                    .addValue("score", best == null ? null : best.score())
                    .addValue("now", now);
            // 매칭되면 장소 좌표를 상품에 복사한다 (피드는 listing.location 인덱스만 보면 되게).
            // 소스가 직접 준 위치는 덮어쓰지 않는다 — 대상은 애초에 위치가 없는 소스뿐이지만 안전장치.
            jdbc.update("""
                    UPDATE listing l
                       SET place_id = :placeId,
                           match_score = :score,
                           matched_at = :now,
                           location = CASE
                               WHEN CAST(:placeId AS bigint) IS NOT NULL
                                   THEN (SELECT location FROM place WHERE id = :placeId)
                               WHEN l.place_id IS NOT NULL THEN NULL   -- 예전 매칭이 풀리면 그 위치도 지운다
                               ELSE l.location END
                     WHERE l.id = :id
                    """, p);
            if (accept) {
                matched++;
            }
        }
        return new Result(byListing.size(), matched);
    }
}
