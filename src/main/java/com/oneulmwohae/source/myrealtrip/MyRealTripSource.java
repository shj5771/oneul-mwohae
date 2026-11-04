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
        // 여러 카테고리에 같은 상품이 나올 수 있다. 먼저 나온 카테고리를 쓴다.
        Map<String, CollectedListing> byId = new LinkedHashMap<>();
        List<CollectedListing> unparsable = new ArrayList<>();

        for (Map.Entry<String, String> category : properties.categories().entrySet()) {
            for (int page = 1; page <= properties.maxPagesPerSearch(); page++) {
                Map<String, Object> args = new LinkedHashMap<>();
                args.put("query", properties.query());
                args.put("category", category.getKey());
                args.put("page", page);
                args.put("perPage", 10);
                TnaSearchPage result = TnaSearchPage.parse(call("searchTnas", args));
                if (result.items().isEmpty()) {
                    break;
                }
                for (TnaSearchPage.TnaItem item : result.items()) {
                    CollectedListing listing = toListing(item, category.getValue(), today);
                    if (item.productId() == null) {
                        unparsable.add(listing); // 저장 단계에서 skipped 로 집계되게 그대로 넘긴다
                    } else {
                        byId.putIfAbsent(item.productId(), listing);
                    }
                }
            }
        }
        List<CollectedListing> all = new ArrayList<>(byId.values());
        all.addAll(unparsable);
        return all;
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
