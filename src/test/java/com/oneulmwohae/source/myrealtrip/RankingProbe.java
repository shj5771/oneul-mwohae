package com.oneulmwohae.source.myrealtrip;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * 실제 마이리얼트립 검색 순위가 시간에 따라 얼마나 바뀌는지 재는 측정 도구. 평소 테스트에서는 돌지 않는다.
 *
 * <p>같은 검색 몇 개를 일정 간격으로 반복해서, 호출마다 "언제, 어떤 검색의 몇 쪽에, 어떤 상품이 어떤 순서로" 나왔는지를
 * probe-data/ranking.jsonl 에 한 줄씩 붙인다. 이 기록으로 두 가지를 잰다:
 * N분 뒤 1쪽·2쪽 사이를 넘나든 상품 수(재시작 때 누락), N시간 뒤 20개 안에서 빠진 상품 수(판매 중인데 만료).
 *
 * <pre>
 * MRT_PROBE_HOURS=24 ./gradlew test --tests '*RankingProbe'
 * </pre>
 * 키는 환경변수 MYREALTRIP_API_KEY 또는 .env 에서 읽는다. 호출 제한(분당 약 5회)을 운영 수집과 나눠 쓰므로
 * 운영 수집·재시도 시간대(기본 04:25~09:00, MRT_PROBE_QUIET 로 변경, none 이면 없음)에는 쉬고,
 * 호출 제한에 걸리면 그 회차를 바로 그만둔다.
 */
@EnabledIfEnvironmentVariable(named = "MRT_PROBE_HOURS", matches = "\\d+")
class RankingProbe {

    private static final Logger log = LoggerFactory.getLogger(RankingProbe.class);
    private static final ObjectMapper MAPPER = JsonMapper.builder().build();
    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    private static final Duration INTERVAL = Duration.ofSeconds(13);
    private static final Path OUT = Path.of("probe-data", "ranking.jsonl");

    record Search(String query, String category, String sort) {
    }

    /** 잘리는 큰 카테고리, 한 번에 다 읽히는 작은 카테고리, 정렬 검색, 지역 검색을 하나씩 */
    private static final List<Search> SEARCHES = List.of(
            new Search("부산", "ticket", null),
            new Search("부산", "activity", null),
            new Search("부산", "tour", null),
            new Search("부산", "class", null),
            new Search("부산", "kids", null),
            new Search("부산", "ticket", "price_asc"),
            new Search("부산", "ticket", "review_score_desc"),
            new Search("부산", "ticket", "selling_count_desc"),
            new Search("부산 해운대", "ticket", null));

    @Test
    void 순위_기록() throws Exception {
        Duration total = Duration.ofHours(Long.parseLong(System.getenv("MRT_PROBE_HOURS")));
        Duration every = Duration.ofMinutes(Long.parseLong(env("MRT_PROBE_EVERY_MIN", "30")));
        String quiet = env("MRT_PROBE_QUIET", "04:25-09:00");
        McpClient client = new HttpMcpClient(new MyRealTripProperties(apiKey(), "https://mcp-servers.myrealtrip.com/mcp",
                "부산", Map.of(), INTERVAL, Duration.ofSeconds(30), 2, 0, null, 20, List.of(), List.of(), null));
        Files.createDirectories(OUT.getParent());

        Instant end = Instant.now().plus(total);
        for (int round = 1; Instant.now().isBefore(end); round++) {
            Instant roundStart = Instant.now();
            if (isQuiet(quiet, LocalTime.now(SEOUL))) {
                log.info("{}회차: 운영 수집 시간대({})라 쉼", round, quiet);
            } else {
                int calls = round(client, round);
                log.info("{}회차: 호출 {}회 기록", round, calls);
            }
            Duration left = every.minus(Duration.between(roundStart, Instant.now()));
            if (left.isPositive()) {
                Thread.sleep(left);
            }
        }
    }

    private int round(McpClient client, int round) throws IOException, InterruptedException {
        int calls = 0;
        for (Search search : SEARCHES) {
            for (int page = 1; page <= 2; page++) {
                Thread.sleep(INTERVAL);
                Map<String, Object> args = new LinkedHashMap<>();
                args.put("query", search.query());
                args.put("category", search.category());
                args.put("page", page);
                args.put("perPage", 10);
                if (search.sort() != null) {
                    args.put("sort", search.sort());
                }
                List<TnaSearchPage.TnaItem> items;
                try {
                    items = TnaSearchPage.parse(client.callTool("searchTnas", args)).items();
                } catch (RateLimitedException e) {
                    log.warn("{}회차: 호출 제한에 걸려 이번 회차는 그만둠", round);
                    return calls;
                } catch (McpException e) {
                    log.warn("{}회차: {} — 이 검색은 건너뜀", round, e.getMessage());
                    break;
                }
                calls++;
                List<String> ids = new ArrayList<>();
                List<Integer> prices = new ArrayList<>();
                for (TnaSearchPage.TnaItem item : items) {
                    ids.add(item.productId());
                    prices.add(item.price());
                }
                Map<String, Object> line = new LinkedHashMap<>();
                line.put("at", Instant.now().toString());
                line.put("round", round);
                line.put("query", search.query());
                line.put("category", search.category());
                line.put("sort", search.sort());
                line.put("page", page);
                line.put("ids", ids);
                line.put("prices", prices);
                Files.writeString(OUT, MAPPER.writeValueAsString(line) + "\n",
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                if (items.size() < 10) {
                    break;
                }
            }
        }
        return calls;
    }

    static boolean isQuiet(String window, LocalTime now) {
        if (window.equals("none")) {
            return false;
        }
        String[] w = window.split("-");
        LocalTime from = LocalTime.parse(w[0]);
        LocalTime to = LocalTime.parse(w[1]);
        return from.isBefore(to) ? !now.isBefore(from) && now.isBefore(to) : !now.isBefore(from) || now.isBefore(to);
    }

    private static String apiKey() throws IOException {
        String key = System.getenv("MYREALTRIP_API_KEY");
        if ((key == null || key.isBlank()) && Files.exists(Path.of(".env"))) {
            key = Files.readAllLines(Path.of(".env")).stream()
                    .filter(l -> l.startsWith("MYREALTRIP_API_KEY="))
                    .map(l -> l.substring(l.indexOf('=') + 1).strip())
                    .findFirst().orElse(null);
        }
        if (key == null || key.isBlank()) {
            throw new IllegalStateException("MYREALTRIP_API_KEY 가 환경변수에도 .env 에도 없음");
        }
        return key;
    }

    private static String env(String name, String fallback) {
        String v = System.getenv(name);
        return v == null || v.isBlank() ? fallback : v;
    }
}
