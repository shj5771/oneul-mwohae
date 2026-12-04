package com.oneulmwohae.source.myrealtrip;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.batch.infrastructure.item.ExecutionContext;
import org.springframework.batch.infrastructure.item.ItemStreamReader;

import com.oneulmwohae.collect.CollectedListing;

/**
 * 마이리얼트립 투어·티켓을 카테고리별로 검색해서, 호출 한 번에 한 페이지씩 돌려준다.
 * 정가·할인율·좌표는 주지 않아서 판매가(시작가)만 담는다. 할인은 가격 이력으로 직접 계산한다.
 *
 * <p>검색 계획은 미리 정해지지 않는다: 카테고리 검색이 상한에서 잘리면 정렬·지역 검색이 뒤따라 붙는다.
 * 그래서 "남은 검색 목록 + 지금 검색"을 진행 위치로 저장하고, 다시 시작하면 읽던 검색의 1쪽부터 이어 간다. 같은 상품이 여러 검색에 나오는 것은 저장 쪽에서 먼저 나온 것만 쓴다.
 */
public class MyRealTripPageReader implements ItemStreamReader<List<CollectedListing>> {

    private static final Logger log = LoggerFactory.getLogger(MyRealTripPageReader.class);

    private static final String PENDING = "mrt.pending";
    private static final String CURRENT = "mrt.current";
    private static final String PAGE = "mrt.page";
    private static final String FOUND = "mrt.found";

    /** CATEGORY: 카테고리 기본 검색. AREA: 잘린 카테고리를 지역으로 나눈 검색. SORTED: 정렬만 바꾼 재검색(더 나누지 않는다) */
    enum Kind { CATEGORY, AREA, SORTED }

    record Search(Kind kind, String query, String sort, String mrtCategory, String ourCategory) {

        String encode() {
            return String.join("\t", kind.name(), query, sort == null ? "" : sort, mrtCategory, ourCategory);
        }

        static Search decode(String line) {
            String[] f = line.split("\t", -1);
            return new Search(Kind.valueOf(f[0]), f[1], f[2].isEmpty() ? null : f[2], f[3], f[4]);
        }
    }

    private final McpClient client;
    private final MyRealTripProperties properties;
    private final Sleeper sleeper;
    private final Clock clock;

    private final Deque<Search> pending = new ArrayDeque<>();
    private Search current;
    private int page;
    private int found;
    private boolean firstCall = true;

    public MyRealTripPageReader(McpClient client, MyRealTripProperties properties, Sleeper sleeper, Clock clock) {
        this.client = client;
        this.properties = properties;
        this.sleeper = sleeper;
        this.clock = clock;
    }

    /** 저장된 진행 위치가 있으면 거기서, 없으면 처음부터. */
    @Override
    public void open(ExecutionContext context) {
        firstCall = true;
        pending.clear();
        current = null;
        if (!context.containsKey(PENDING)) {
            properties.categories().forEach((mrtCategory, ourCategory) ->
                    pending.add(new Search(Kind.CATEGORY, properties.query(), null, mrtCategory, ourCategory)));
            return;
        }
        context.getString(PENDING).lines().map(Search::decode).forEach(pending::add);
        String saved = context.getString(CURRENT);
        if (!saved.isEmpty()) {
            // 읽던 검색은 저장된 쪽이 아니라 1쪽부터 다시 읽는다. 그사이 순위가 바뀌면 뒤쪽에 있던 상품이
            // 이미 읽은 쪽으로 올라가 어느 쪽에서도 읽히지 않고, 마지막에 '안 보인 상품'으로 만료되기 때문이다
            current = Search.decode(saved);
            page = 1;
            found = 0;
            log.info("마이리얼트립 수집을 이어서 시작: {} {} 검색을 1쪽부터({}쪽까지 읽었음), 남은 검색 {}개",
                    current.query(), current.mrtCategory(), context.getInt(PAGE) - 1, pending.size());
        }
    }

    @Override
    public void update(ExecutionContext context) {
        context.putString(PENDING, pending.stream().map(Search::encode).collect(Collectors.joining("\n")));
        context.putString(CURRENT, current == null ? "" : current.encode());
        context.putInt(PAGE, page);
        context.putInt(FOUND, found);
    }

    /** 호출 한 번의 결과(빈 페이지 포함). 남은 검색이 없으면 null. */
    @Override
    public List<CollectedListing> read() throws InterruptedException {
        if (current == null) {
            current = pending.pollFirst();
            if (current == null) {
                return null;
            }
            page = 1;
            found = 0;
        }
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("query", current.query());
        args.put("category", current.mrtCategory());
        args.put("page", page);
        args.put("perPage", 10); // 더 크게 줘도 10개씩만 온다
        if (current.sort() != null) {
            args.put("sort", current.sort());
        }
        TnaSearchPage result = TnaSearchPage.parse(call("searchTnas", args));

        LocalDate today = LocalDate.now(clock.withZone(ZoneId.of("Asia/Seoul")));
        List<CollectedListing> items = new ArrayList<>();
        for (TnaSearchPage.TnaItem item : result.items()) {
            // 링크를 못 읽은 항목(productId 없음)도 그대로 넘긴다 — 저장 단계에서 skipped 로 집계되게
            items.add(toListing(item, current.ourCategory(), today));
        }
        found += items.size();
        if (items.isEmpty() || page >= properties.maxPagesPerSearch()) {
            finishSearch();
        } else {
            page++;
        }
        return items;
    }

    /**
     * 검색 하나가 끝났다. 결과가 상한에 닿았으면 잘린 것이므로, 나머지를 찾을 검색을 바로 다음 차례로 끼워 넣는다.
     * 카테고리 검색이 잘리면 정렬을 바꿔 보고 "부산 해운대"처럼 지역을 붙여서, 지역 검색도 잘리면 정렬만 바꿔 한 번 더.
     * 지역명만 단독으로 검색하면 전 세계 상품이 섞여 나와서 반드시 기본 검색어를 앞에 붙인다.
     */
    private void finishSearch() {
        Search done = current;
        current = null;
        if (found < properties.resultCap() || done.kind() == Kind.SORTED) {
            return;
        }
        List<Search> next = new ArrayList<>();
        for (String sort : properties.sorts()) {
            next.add(new Search(Kind.SORTED, done.query(), sort, done.mrtCategory(), done.ourCategory()));
        }
        if (done.kind() == Kind.CATEGORY) {
            for (String area : properties.areaQueries()) {
                next.add(new Search(Kind.AREA, properties.query() + " " + area, null, done.mrtCategory(), done.ourCategory()));
            }
        }
        for (Search s : next.reversed()) {
            pending.addFirst(s);
        }
        log.info("마이리얼트립 {} {} 검색이 {}개에서 잘려 검색 {}개 추가",
                done.query(), done.mrtCategory(), properties.resultCap(), next.size());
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
                if (e.retryAfter().compareTo(properties.maxRetryAfter()) > 0) {
                    // 청크 하나가 maxChunkDuration 을 넘기면 다른 인스턴스가 이 실행을 죽은 것으로 볼 수 있다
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
