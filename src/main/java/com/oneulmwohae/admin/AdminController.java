package com.oneulmwohae.admin;

import java.util.List;
import java.util.Map;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import com.oneulmwohae.matching.MatchingProperties;

/**
 * 로컬 확인용 API. 인증이 없으므로 기본으로 꺼져 있고 oneulmwohae.admin.enabled=true 일 때만 뜬다.
 * 화면은 /admin (resources/admin/index.html). static 밑에 두면 꺼져 있어도 공개되므로 여기서 직접 내려준다.
 */
@RestController
@ConditionalOnProperty(prefix = "oneulmwohae.admin", name = "enabled", havingValue = "true")
public class AdminController {

    private final NamedParameterJdbcTemplate jdbc;
    private final MatchingProperties matching;

    public AdminController(NamedParameterJdbcTemplate jdbc, MatchingProperties matching) {
        this.jdbc = jdbc;
        this.matching = matching;
    }

    @GetMapping(value = "/admin", produces = "text/html;charset=UTF-8")
    public Resource page() {
        return new ClassPathResource("admin/index.html");
    }

    public record MatchRow(long listingId, String title, String category, String url, boolean inScope,
                           String bestPlace, Double bestScore, String secondPlace, Double secondScore,
                           String matchedPlace, Double matchScore) {
    }

    public record MatchReport(double minScore, double minMargin, List<MatchRow> rows) {
    }

    /** 매칭 대상 소스의 상품마다 1·2등 후보를 다시 계산해서 보여준다 (저장된 결과와 함께). */
    @GetMapping("/api/admin/matches")
    public MatchReport matches() {
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("sources", matching.sources().stream().map(Enum::name).toList())
                .addValue("categories", matching.categories());
        List<MatchRow> rows = jdbc.query("""
                WITH cand AS (
                    SELECT l.id AS listing_id, c.title, c.score, c.rank
                      FROM listing l
                      CROSS JOIN LATERAL (
                            SELECT p.title, s.score, row_number() OVER (ORDER BY s.score DESC, p.id) AS rank
                              FROM place p
                              CROSS JOIN LATERAL (SELECT greatest(
                                      word_similarity(p.match_key, match_name(l.title)),
                                      word_similarity(match_name(l.title), p.match_key))::float8 AS score) s
                             WHERE length(p.match_key) >= 2
                             ORDER BY s.score DESC, p.id
                             LIMIT 2) c
                     WHERE l.source IN (:sources) AND l.status = 'ACTIVE'
                )
                SELECT l.id, l.title, l.category, l.url,
                       (l.category IN (:categories)) AS in_scope,
                       c1.title AS best_place, c1.score AS best_score,
                       c2.title AS second_place, c2.score AS second_score,
                       mp.title AS matched_place, l.match_score
                  FROM listing l
                  LEFT JOIN place mp ON mp.id = l.place_id
                  LEFT JOIN cand c1 ON c1.listing_id = l.id AND c1.rank = 1
                  LEFT JOIN cand c2 ON c2.listing_id = l.id AND c2.rank = 2
                 WHERE l.source IN (:sources) AND l.status = 'ACTIVE'
                 ORDER BY in_scope DESC, c1.score DESC NULLS LAST
                """, params, (rs, i) -> new MatchRow(
                rs.getLong("id"), rs.getString("title"), rs.getString("category"), rs.getString("url"),
                rs.getBoolean("in_scope"),
                rs.getString("best_place"), rs.getObject("best_score", Double.class),
                rs.getString("second_place"), rs.getObject("second_score", Double.class),
                rs.getString("matched_place"), rs.getObject("match_score", Double.class)));
        return new MatchReport(matching.minScore(), matching.minMargin(), rows);
    }

    @GetMapping("/api/admin/runs")
    public List<Map<String, Object>> runs() {
        return jdbc.getJdbcTemplate().queryForList("""
                SELECT source, status, started_at, finished_at,
                       round(extract(epoch FROM finished_at - started_at))::int AS seconds,
                       fetched_count, skipped_count, created_count, updated_count, expired_count,
                       baseline_count, message
                  FROM collection_run ORDER BY id DESC LIMIT 50
                """);
    }

    @GetMapping("/api/admin/summary")
    public Map<String, Object> summary() {
        return jdbc.getJdbcTemplate().queryForMap("""
                SELECT count(*) FILTER (WHERE status = 'ACTIVE') AS active,
                       count(*) FILTER (WHERE status = 'ACTIVE' AND location IS NOT NULL) AS with_location,
                       count(*) FILTER (WHERE status = 'ACTIVE' AND sale_ends_at < now()) AS past_deadline,
                       count(*) FILTER (WHERE place_id IS NOT NULL) AS matched,
                       (SELECT count(*) FROM place) AS places
                  FROM listing
                """);
    }
}
