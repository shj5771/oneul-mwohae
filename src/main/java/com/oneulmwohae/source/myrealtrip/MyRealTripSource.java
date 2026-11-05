package com.oneulmwohae.source.myrealtrip;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.oneulmwohae.collect.CollectedListing;
import com.oneulmwohae.collect.DealSource;
import com.oneulmwohae.listing.SourceType;

/**
 * 마이리얼트립 투어·티켓을 카테고리별로 검색해서 모은다.
 * 정가·할인율·좌표는 주지 않아서 판매가(시작가)만 저장한다. 할인은 가격 이력으로 직접 계산한다.
 */
public class MyRealTripSource implements DealSource {

    private static final Logger log = LoggerFactory.getLogger(MyRealTripSource.class);

    private final McpClient client;
    private final MyRealTripProperties properties;
    private final Sleeper sleeper;
    private final Clock clock;
    private boolean firstCall = true;

    public MyRealTripSource(McpClient client, MyRealTripProperties properties, Sleeper sleeper, Clock clock) {
        this.client = client;
        this.properties = properties;
        this.sleeper = sleeper;
        this.clock = clock;
    }

    @Override
    public SourceType type() {
        return SourceType.MYREALTRIP;
    }

    @Override
    public List<CollectedListing> fetch() throws InterruptedException {
        firstCall = true;
        LocalDate today = LocalDate.now(clock.withZone(ZoneId.of("Asia/Seoul")));
        // 여러 카테고리·검색어에 같은 상품이 나올 수 있다. 먼저 나온 것을 쓴다.
        Map<String, CollectedListing> byId = new LinkedHashMap<>();
        List<CollectedListing> unparsable = new ArrayList<>();
        int splitCategories = 0;
        int stillCapped = 0;

        for (Map.Entry<String, String> category : properties.categories().entrySet()) {
            String mrtCategory = category.getKey();
            String ourCategory = category.getValue();
            int found = search(properties.query(), null, mrtCategory, ourCategory, today, byId, unparsable);
            if (found < properties.resultCap()) {
                continue;
            }
            // 결과가 잘렸다. 정렬을 바꿔 보고, "부산 해운대"처럼 지역을 붙여서 나머지를 찾는다.
            // 지역명만 단독으로 검색하면 전 세계 상품이 섞여 나와서 반드시 기본 검색어를 앞에 붙인다.
            splitCategories++;
            int before = byId.size();
            for (String sort : properties.sorts()) {
                search(properties.query(), sort, mrtCategory, ourCategory, today, byId, unparsable);
            }
            for (String area : properties.areaQueries()) {
                String query = properties.query() + " " + area;
                if (search(query, null, mrtCategory, ourCategory, today, byId, unparsable) < properties.resultCap()) {
                    continue;
                }
                // 지역 검색도 잘렸다. 같은 지역을 정렬만 바꿔 한 번 더 나눈다.
                stillCapped++;
                for (String sort : properties.sorts()) {
                    search(query, sort, mrtCategory, ourCategory, today, byId, unparsable);
                }
            }
            log.info("마이리얼트립 {} 카테고리가 {}개에서 잘려 정렬·지역별로 다시 검색: {}개 추가",
                    mrtCategory, properties.resultCap(), byId.size() - before);
        }
        if (stillCapped > 0) {
            log.info("마이리얼트립 지역 검색 {}건도 {}개에서 잘려 정렬별로 한 번 더 나눔", stillCapped, properties.resultCap());
        }
        log.info("마이리얼트립 수집 {}개 (지역별로 나눈 카테고리 {}개)", byId.size(), splitCategories);
        List<CollectedListing> all = new ArrayList<>(byId.values());
        all.addAll(unparsable);
        return all;
    }

    /** 검색어+카테고리 하나를 빈 페이지가 나올 때까지 넘긴다. 이 검색이 돌려준 상품 수(중복 포함)를 반환한다. */
    private int search(String query, String sort, String mrtCategory, String ourCategory, LocalDate today,
                       Map<String, CollectedListing> byId, List<CollectedListing> unparsable) throws InterruptedException {
        int found = 0;
        for (int page = 1; page <= properties.maxPagesPerSearch(); page++) {
            Map<String, Object> args = new LinkedHashMap<>();
            args.put("query", query);
            args.put("category", mrtCategory);
            args.put("page", page);
            args.put("perPage", 10); // 더 크게 줘도 10개씩만 온다
            if (sort != null) {
                args.put("sort", sort);
            }
            TnaSearchPage result = TnaSearchPage.parse(call("searchTnas", args));
            if (result.items().isEmpty()) {
                break;
            }
            for (TnaSearchPage.TnaItem item : result.items()) {
                found++;
                CollectedListing listing = toListing(item, ourCategory, today);
                if (item.productId() == null) {
                    unparsable.add(listing); // 저장 단계에서 skipped 로 집계되게 그대로 넘긴다
                } else {
                    byId.putIfAbsent(item.productId(), listing);
                }
            }
        }
        return found;
    }

    /** 호출 간격을 지키고, 호출 제한에 걸리면 retryAfter 만큼 기다렸다 다시 시도한다. */
    private String call(String tool, Map<String, Object> args) throws InterruptedException {
        for (int attempt = 0; ; attempt++) {
            if (!firstCall) {
                sleeper.sleep(properties.requestInterval());
            }
            firstCall = false;
            try {
                return client.callTool(tool, args);
            } catch (RateLimitedException e) {
                if (attempt >= properties.maxRateLimitRetries()) {
                    throw e;
                }
                Duration wait = e.retryAfter().plusSeconds(1);
                log.info("마이리얼트립 호출 제한, {}초 대기 후 재시도", wait.toSeconds());
                sleeper.sleep(wait);
            }
        }
    }

    static CollectedListing toListing(TnaSearchPage.TnaItem item, String category, LocalDate today) {
        return new CollectedListing(
                item.productId(),
                item.title(),
                item.url(),
                item.imageUrl(),
                category,
                item.price(),
                null,
                null,
                null,
                null,
                TitleDeadline.parse(item.title(), today).orElse(null));
    }
}
