package com.oneulmwohae.source.tourapi;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.oneulmwohae.collect.CollectedListing;
import com.oneulmwohae.collect.DealSource;
import com.oneulmwohae.listing.SourceType;

import tools.jackson.databind.JsonNode;

/**
 * 부산 레포츠·축제를 TourAPI 에서 가져온다. 가격 정보는 없고, 위치·기간 정보를 제공하는 소스다.
 * 상품 링크가 없어서 지도 링크로 대신한다.
 */
public class TourApiSource implements DealSource {

    static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final DateTimeFormatter YYYYMMDD = DateTimeFormatter.BASIC_ISO_DATE;
    /** 페이지 수 상한. totalCount 가 잘못 오더라도 무한 루프·호출 한도 소진을 막는다. */
    private static final int MAX_PAGES = 20;

    private final TourApiClient client;
    private final TourApiProperties properties;
    private final Clock clock;

    public TourApiSource(TourApiClient client, TourApiProperties properties, Clock clock) {
        this.client = client;
        this.properties = properties;
        this.clock = clock;
    }

    @Override
    public SourceType type() {
        return SourceType.TOURAPI;
    }

    @Override
    public List<CollectedListing> fetch() {
        List<CollectedListing> result = new ArrayList<>();
        for (Integer contentType : properties.contentTypes()) {
            Map<String, String> params = new LinkedHashMap<>();
            params.put("lDongRegnCd", properties.regionCode());
            params.put("contentTypeId", contentType.toString());
            params.put("arrange", "C"); // 수정일순: 페이지를 넘기는 사이 순서가 덜 흔들린다
            for (JsonNode item : fetchAll("areaBasedList2", params)) {
                result.add(toListing(item, categoryOf(contentType), null));
            }
        }
        if (properties.includeFestivals()) {
            LocalDate today = LocalDate.now(clock.withZone(KST));
            Map<String, String> params = new LinkedHashMap<>();
            params.put("lDongRegnCd", properties.regionCode());
            // 이 날짜 이후에 진행 중인 행사가 온다 (이미 시작해 진행 중인 행사 포함)
            params.put("eventStartDate", today.format(YYYYMMDD));
            for (JsonNode item : fetchAll("searchFestival2", params)) {
                LocalDate end = parseDate(item.path("eventenddate").asString(""));
                if (end != null && end.isBefore(today)) {
                    continue; // 끝난 행사
                }
                Instant endsAt = end == null ? null : end.plusDays(1).atStartOfDay(KST).toInstant();
                result.add(toListing(item, "FESTIVAL", endsAt));
            }
        }
        return result;
    }

    private List<JsonNode> fetchAll(String operation, Map<String, String> baseParams) {
        List<JsonNode> all = new ArrayList<>();
        for (int page = 1; page <= MAX_PAGES; page++) {
            Map<String, String> params = new LinkedHashMap<>(baseParams);
            params.put("numOfRows", Integer.toString(properties.pageSize()));
            params.put("pageNo", Integer.toString(page));
            TourApiPage result = TourApiPage.parse(operation, client.get(operation, params));
            all.addAll(result.items());
            if (result.items().isEmpty() || all.size() >= result.totalCount()) {
                return all;
            }
        }
        throw new TourApiException(operation + " 페이지 수가 상한(" + MAX_PAGES + ")을 넘음");
    }

    static CollectedListing toListing(JsonNode item, String category, Instant saleEndsAt) {
        String title = item.path("title").asString("").strip();
        Double lng = parseCoord(item.path("mapx").asString(""));
        Double lat = parseCoord(item.path("mapy").asString(""));
        if (lat == null || lng == null) {
            lat = null;
            lng = null;
        }
        String address = (item.path("addr1").asString("") + " " + item.path("addr2").asString("")).strip();
        String image = item.path("firstimage").asString("").strip();
        return new CollectedListing(
                item.path("contentid").asString(""),
                title,
                mapUrl(title, lat, lng),
                image.isEmpty() ? null : image,
                category,
                null,
                null,
                lat,
                lng,
                address.isEmpty() ? null : address,
                saleEndsAt);
    }

    static String mapUrl(String title, Double lat, Double lng) {
        String name = URLEncoder.encode(title, StandardCharsets.UTF_8).replace("+", "%20");
        if (lat != null && lng != null) {
            return "https://map.kakao.com/link/map/" + name + "," + lat + "," + lng;
        }
        return "https://map.kakao.com/link/search/" + name;
    }

    private static String categoryOf(int contentType) {
        return switch (contentType) {
            case 12 -> "SIGHT";
            case 14 -> "CULTURE";
            case 15 -> "FESTIVAL";
            case 28 -> "LEISURE";
            default -> "ETC";
        };
    }

    private static Double parseCoord(String s) {
        if (s == null || s.isBlank()) {
            return null;
        }
        try {
            double v = Double.parseDouble(s);
            return v == 0 ? null : v;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static LocalDate parseDate(String s) {
        if (s == null || s.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(s, YYYYMMDD);
        } catch (DateTimeParseException e) {
            return null;
        }
    }
}
