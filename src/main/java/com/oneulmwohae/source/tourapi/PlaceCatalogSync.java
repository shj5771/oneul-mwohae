package com.oneulmwohae.source.tourapi;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import com.oneulmwohae.matching.PlaceCatalog;

import tools.jackson.databind.JsonNode;

/**
 * TourAPI 장소 목록을 place 테이블에 맞춘다. 장소 목록은 자주 바뀌지 않아서 하루 한 번이면 된다.
 * 호출 수: 부산 관광지 353 + 문화시설 125 + 레포츠 61 → 100건씩 7회.
 */
public class PlaceCatalogSync implements PlaceCatalog {

    private static final Logger log = LoggerFactory.getLogger(PlaceCatalogSync.class);

    private final TourApiClient client;
    private final TourApiProperties properties;
    private final NamedParameterJdbcTemplate jdbc;
    private final Clock clock;
    private final TransactionTemplate tx;

    public PlaceCatalogSync(TourApiClient client, TourApiProperties properties,
                            NamedParameterJdbcTemplate jdbc, Clock clock, TransactionTemplate tx) {
        this.client = client;
        this.properties = properties;
        this.jdbc = jdbc;
        this.clock = clock;
        this.tx = tx;
    }

    @Override
    public boolean isStale(Duration maxAge) {
        OffsetDateTime last = jdbc.getJdbcTemplate().queryForObject(
                "SELECT max(synced_at) FROM place", OffsetDateTime.class);
        return last == null || last.toInstant().isBefore(clock.instant().minus(maxAge));
    }

    /** 가져오기는 트랜잭션 밖, 저장만 트랜잭션 안. 호출이 하나라도 실패하면 기존 목록을 그대로 둔다. */
    @Override
    public int sync() {
        List<JsonNode> items = new ArrayList<>();
        List<Integer> types = new ArrayList<>();
        for (Integer type : properties.placeContentTypes()) {
            Map<String, String> params = new LinkedHashMap<>();
            params.put("lDongRegnCd", properties.regionCode());
            params.put("contentTypeId", type.toString());
            for (JsonNode item : TourApiPager.fetchAll(client, properties, "areaBasedList2", params)) {
                items.add(item);
                types.add(type);
            }
        }
        int n = tx.execute(status -> save(items, types, clock.instant()));
        log.info("장소 목록 동기화 {}건", n);
        return n;
    }

    private int save(List<JsonNode> items, List<Integer> types, Instant now) {
        OffsetDateTime syncedAt = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);
        MapSqlParameterSource[] batch = new MapSqlParameterSource[items.size()];
        for (int i = 0; i < items.size(); i++) {
            var listing = TourApiSource.toListing(items.get(i), null, null);
            batch[i] = new MapSqlParameterSource()
                    .addValue("contentId", listing.externalId())
                    .addValue("type", types.get(i))
                    .addValue("title", listing.title())
                    .addValue("lat", listing.latitude())
                    .addValue("lng", listing.longitude())
                    .addValue("address", listing.address())
                    .addValue("syncedAt", syncedAt);
        }
        jdbc.batchUpdate("""
                INSERT INTO place (content_id, content_type, title, location, address, synced_at)
                VALUES (:contentId, :type, :title,
                        CASE WHEN CAST(:lat AS float8) IS NULL THEN NULL
                             ELSE ST_SetSRID(ST_MakePoint(:lng, :lat), 4326) END,
                        :address, :syncedAt)
                ON CONFLICT (content_id) DO UPDATE
                   SET content_type = EXCLUDED.content_type, title = EXCLUDED.title,
                       location = EXCLUDED.location, address = EXCLUDED.address, synced_at = EXCLUDED.synced_at
                """, batch);
        return items.size();
    }
}
