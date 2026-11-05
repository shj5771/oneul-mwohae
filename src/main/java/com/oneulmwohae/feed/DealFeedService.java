package com.oneulmwohae.feed;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import com.oneulmwohae.listing.SourceType;

/**
 * 할인 피드 조회. 조건 조합이 많고 PostGIS 함수를 써야 해서 JPA 대신 SQL을 직접 쓴다.
 * 사용자 입력은 전부 바인딩 파라미터로만 들어가고, SQL 문자열에 붙는 건 아래의 고정 조각뿐이다.
 */
@Service
public class DealFeedService {

    private static final String POINT = "ST_SetSRID(ST_MakePoint(:lng, :lat), 4326)::geography";
    private static final String DISTANCE = "ST_Distance(l.location::geography, " + POINT + ")";

    private final NamedParameterJdbcTemplate jdbc;
    private final Clock clock;

    public DealFeedService(NamedParameterJdbcTemplate jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    public FeedResponse find(FeedRequest req) {
        FeedSort sort = req.sortOrDefault();
        int size = req.sizeOrDefault();
        FeedCursor cursor = req.cursor() == null ? null : FeedCursor.decode(req.cursor(), sort);

        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("now", OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC))
                .addValue("limit", size + 1); // 한 건 더 읽어서 다음 페이지 유무 판단

        StringBuilder sql = new StringBuilder("""
                SELECT l.id, l.source, l.title, l.url, l.image_url, l.category,
                       l.price, l.original_price, l.discount_rate, l.drop_rate, l.drop_reference_price,
                       l.price_dropped_at, l.deal_rate, l.sale_ends_at, l.address,
                       p.title AS place_title, ST_Y(l.location) AS lat, ST_X(l.location) AS lng, l.place_id,
                """);
        String others = visible("o", req, params); // 대표 고르기와 개수 세기도 같은 조건으로
        sql.append("""
                       CASE WHEN l.place_id IS NULL THEN 1
                            ELSE (SELECT count(*) FROM listing o WHERE o.place_id = l.place_id AND %s) END AS offer_count,
                """.formatted(others));
        sql.append(req.hasPosition() ? DISTANCE : "NULL::float8").append(" AS distance_m\n");
        sql.append("""
                  FROM listing l
                  LEFT JOIN place p ON p.id = l.place_id
                 WHERE %s
                """.formatted(visible("l", req, params)));

        if (req.placeId() != null) {
            sql.append("   AND l.place_id = :placeId\n");
            params.addValue("placeId", req.placeId());
        } else {
            // 같은 장소 상품은 가장 싼 것(가격 없으면 맨 뒤, 같으면 id 작은 것) 하나만 대표로 보여준다
            sql.append("""
                       AND (l.place_id IS NULL OR NOT EXISTS (
                            SELECT 1 FROM listing o
                             WHERE o.place_id = l.place_id AND o.id <> l.id AND %s
                               AND (COALESCE(o.price, 2147483647), o.id) < (COALESCE(l.price, 2147483647), l.id)))
                    """.formatted(others));
        }

        if (req.hasPosition()) {
            params.addValue("lat", req.lat()).addValue("lng", req.lng());
        }
        if (req.radiusKm() != null) {
            sql.append("   AND ST_DWithin(l.location::geography, ").append(POINT).append(", :radiusM)\n");
            params.addValue("radiusM", req.radiusKm() * 1000);
        }

        switch (sort) {
            case DISCOUNT -> {
                if (cursor != null) {
                    sql.append("   AND (l.deal_rate, l.id) < (:cKey, :cId)\n");
                    params.addValue("cKey", cursor.discountKey());
                }
                sql.append(" ORDER BY l.deal_rate DESC, l.id DESC\n");
            }
            case ENDING_SOON -> {
                sql.append("   AND l.sale_ends_at IS NOT NULL\n");
                if (cursor != null) {
                    sql.append("   AND (l.sale_ends_at, l.id) > (:cKey, :cId)\n");
                    params.addValue("cKey", OffsetDateTime.ofInstant(cursor.endingKey(), ZoneOffset.UTC));
                }
                sql.append(" ORDER BY l.sale_ends_at ASC, l.id ASC\n");
            }
            case DISTANCE -> {
                sql.append("   AND l.location IS NOT NULL\n");
                if (cursor != null) {
                    sql.append("   AND (").append(DISTANCE).append(", l.id) > (:cKey, :cId)\n");
                    params.addValue("cKey", cursor.distanceKey());
                }
                sql.append(" ORDER BY distance_m ASC, l.id ASC\n");
            }
        }
        if (cursor != null) {
            params.addValue("cId", cursor.id());
        }
        sql.append(" LIMIT :limit");

        List<Row> rows = jdbc.query(sql.toString(), params, (rs, i) -> Row.from(rs));

        boolean hasNext = rows.size() > size;
        List<Row> page = hasNext ? rows.subList(0, size) : rows;
        String nextCursor = hasNext ? cursorOf(sort, page.getLast()).encode() : null;

        List<DealItem> items = new ArrayList<>(page.size());
        for (Row r : page) {
            items.add(r.item());
        }
        return new FeedResponse(items, nextCursor);
    }

    /**
     * 피드에 보일 수 있는 상품 조건. 대표 상품을 고를 때도 같은 조건을 써야
     * "카테고리=TICKET 인데 더 싼 CLASS 상품 때문에 대표가 사라지는" 일이 없다.
     * 반경은 같은 장소면 위치가 같아서 따로 넣지 않는다.
     */
    private static String visible(String a, FeedRequest req, MapSqlParameterSource params) {
        StringBuilder w = new StringBuilder();
        w.append(a).append(".status = 'ACTIVE' AND (").append(a).append(".sale_ends_at IS NULL OR ")
                .append(a).append(".sale_ends_at > :now)");
        if (req.category() != null && !req.category().isBlank()) {
            w.append(" AND ").append(a).append(".category = :category");
            params.addValue("category", req.category());
        }
        if (req.minDiscount() != null) {
            w.append(" AND ").append(a).append(".deal_rate >= :minDiscount");
            params.addValue("minDiscount", req.minDiscount());
        }
        return w.toString();
    }

    private static FeedCursor cursorOf(FeedSort sort, Row last) {
        return switch (sort) {
            case DISCOUNT -> FeedCursor.ofDiscount(last.item().dealRate(), last.item().id());
            case ENDING_SOON -> FeedCursor.ofEnding(last.item().saleEndsAt(), last.item().id());
            case DISTANCE -> FeedCursor.ofDistance(last.distanceExact(), last.item().id());
        };
    }

    private static Instant toInstant(OffsetDateTime t) {
        return t == null ? null : t.toInstant();
    }

    /** 커서에는 반올림 전 거리가 필요해서 응답 DTO와 따로 들고 있는다. */
    private record Row(DealItem item, Double distanceExact) {

        static Row from(ResultSet rs) throws SQLException {
            OffsetDateTime ends = rs.getObject("sale_ends_at", OffsetDateTime.class);
            Double distance = rs.getObject("distance_m", Double.class);
            DealItem item = new DealItem(
                    rs.getLong("id"),
                    SourceType.valueOf(rs.getString("source")),
                    rs.getString("title"),
                    rs.getString("url"),
                    rs.getString("image_url"),
                    rs.getString("category"),
                    rs.getObject("price", Integer.class),
                    rs.getObject("original_price", Integer.class),
                    rs.getInt("discount_rate"),
                    rs.getInt("drop_rate"),
                    rs.getObject("drop_reference_price", Integer.class),
                    toInstant(rs.getObject("price_dropped_at", OffsetDateTime.class)),
                    rs.getInt("deal_rate"),
                    ends == null ? null : ends.toInstant(),
                    rs.getString("address"),
                    distance == null ? null : (int) Math.round(distance),
                    rs.getString("place_title"),
                    rs.getObject("lat", Double.class),
                    rs.getObject("lng", Double.class),
                    rs.getObject("place_id", Long.class),
                    rs.getInt("offer_count"));
            return new Row(item, distance);
        }
    }
}
