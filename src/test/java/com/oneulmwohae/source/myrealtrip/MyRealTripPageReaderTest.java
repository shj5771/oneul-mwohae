package com.oneulmwohae.source.myrealtrip;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.batch.infrastructure.item.ExecutionContext;

import com.oneulmwohae.collect.CollectedListing;

class MyRealTripPageReaderTest {

    private static final java.time.Clock CLOCK = java.time.Clock.fixed(java.time.Instant.parse("2026-11-04T00:00:00Z"), java.time.ZoneOffset.UTC);

    private final List<Duration> slept = new ArrayList<>();
    private final Sleeper fakeSleeper = slept::add;

    @Test
    void 위젯_응답에서_상품ID_이름_시작가_이미지_링크를_읽는다() {
        TnaSearchPage page = TnaSearchPage.parse(fixture("search-page.json"));

        assertThat(page.items()).hasSize(3);
        TnaSearchPage.TnaItem first = page.items().getFirst();
        assertThat(first.productId()).isEqualTo("3881177");
        assertThat(first.title()).isEqualTo("[부산] 스카이캡슐 · 감천문화마을 · 오륙도 스카이워크 투어 (부산 출발)");
        assertThat(first.price()).isEqualTo(63_500);
        assertThat(first.url()).isEqualTo("https://experiences.myrealtrip.com/products/3881177");
        assertThat(first.imageUrl()).startsWith("https://dry7pvlp22cox.cloudfront.net/");
    }

    @Test
    void 결과가_없는_페이지는_다른_형식으로_와도_빈_목록() {
        assertThat(TnaSearchPage.parse(fixture("search-empty.json")).items()).isEmpty();
    }

    @Test
    void 모르는_형식이면_실패로_처리한다() {
        assertThatThrownBy(() -> TnaSearchPage.parse("{\"somethingNew\": 1}"))
                .isInstanceOf(McpException.class).hasMessageContaining("알 수 없는");
    }

    @Test
    void 카테고리마다_빈_페이지가_나올_때까지_넘기고_중복은_먼저_나온_카테고리로() throws Exception {
        List<Map<String, Object>> calls = new ArrayList<>();
        McpClient client = (tool, args) -> {
            calls.add(args);
            String category = (String) args.get("category");
            int page = (int) args.get("page");
            if (category.equals("ticket")) {
                return page == 1 ? widget("1", "2") : page == 2 ? widget("3") : EMPTY;
            }
            return page == 1 ? widget("3", "4") : EMPTY; // 3 은 ticket 에도 있음
        };
        MyRealTripPageReader source = new MyRealTripPageReader(client, props(Map.of("ticket", "TICKET", "activity", "ACTIVITY")), fakeSleeper, CLOCK);

        List<CollectedListing> items = fetch(source);

        assertThat(items).extracting(CollectedListing::externalId).containsExactly("1", "2", "3", "4");
        assertThat(items).filteredOn(i -> i.externalId().equals("3")).extracting(CollectedListing::category).containsExactly("TICKET");
        assertThat(calls).hasSize(5); // ticket 1,2,3(빈) + activity 1,2(빈)
        assertThat(calls.getFirst()).containsEntry("query", "부산").containsEntry("perPage", 10);
        // 첫 호출 전에는 기다리지 않고, 그 뒤 호출마다 간격을 둔다
        assertThat(slept).hasSize(4).allMatch(d -> d.equals(Duration.ofSeconds(13)));
    }

    @Test
    void 결과가_상한에서_잘린_카테고리만_정렬과_지역으로_나눠_다시_검색한다() throws Exception {
        List<String> calls = new ArrayList<>();
        McpClient client = (tool, args) -> {
            String query = args.containsKey("sort") ? args.get("query") + "@" + args.get("sort") : (String) args.get("query");
            String category = (String) args.get("category");
            int page = (int) args.get("page");
            calls.add(query + ":" + category + ":" + page);
            if (page > 1) return EMPTY;
            return switch (query + ":" + category) {
                case "부산:ticket" -> widget("1", "2", "3");        // 상한(3)에 닿음 → 잘림
                case "부산@price_asc:ticket" -> widget("3", "7");   // 정렬을 바꾸면 다른 상품이 보인다
                case "부산 해운대:ticket" -> widget("2", "4", "8");  // 2 는 이미 있음. 상한에 닿음 → 정렬로 한 번 더
                case "부산 해운대@price_asc:ticket" -> widget("9");
                case "부산 기장:ticket" -> widget("5");
                case "해운대:ticket", "기장:ticket" -> widget("999"); // 지역명만 검색하면 해외 상품이 섞인다
                case "부산:class" -> widget("6");                   // 상한 미만 → 나누지 않음
                default -> EMPTY;
            };
        };
        MyRealTripPageReader source = new MyRealTripPageReader(client,
                props(Map.of("ticket", "TICKET", "class", "CLASS"), 3, List.of("해운대", "기장")), fakeSleeper, CLOCK);

        List<CollectedListing> items = fetch(source);

        assertThat(items).extracting(CollectedListing::externalId).containsExactlyInAnyOrder("1", "2", "3", "4", "5", "6", "7", "8", "9");
        assertThat(items).filteredOn(i -> i.externalId().equals("5")).extracting(CollectedListing::category).containsExactly("TICKET");
        assertThat(calls).anyMatch(c -> c.startsWith("부산 해운대:ticket")).anyMatch(c -> c.startsWith("부산@price_asc:ticket"))
                .anyMatch(c -> c.startsWith("부산 해운대@price_asc:ticket")).noneMatch(c -> c.startsWith("부산 기장@"))
                .noneMatch(c -> c.contains(":class") && !c.equals("부산:class:1") && !c.equals("부산:class:2"));
    }

    @Test
    void retryAfter가_상한보다_길면_기다리지_않고_실패한다() {
        // 청크 하나의 최대 길이가 정해져 있어야 다른 인스턴스가 '진행 기록이 끊긴 실행'을 죽은 것으로 판단할 수 있다
        McpClient client = (tool, args) -> { throw new RateLimitedException(Duration.ofSeconds(600)); };

        assertThatThrownBy(() -> fetch(new MyRealTripPageReader(client, props(Map.of("ticket", "TICKET")), fakeSleeper, CLOCK)))
                .isInstanceOf(RateLimitedException.class);
        assertThat(slept).noneMatch(d -> d.compareTo(Duration.ofSeconds(100)) > 0);
    }

    @Test
    void 청크_하나의_최대_길이는_시도마다_간격과_시간_제한_시도_사이마다_호출_제한_대기다() {
        MyRealTripProperties p = props(Map.of("ticket", "TICKET"), 20, List.of());
        // (13초 + 5초 × 2) × 4번 시도 + (120초 + 1초) × 3번 대기
        assertThat(p.maxChunkDuration()).isEqualTo(Duration.ofSeconds(23 * 4 + 121 * 3));
    }

    @Test
    void 호출_제한에_걸리면_retryAfter_만큼_기다렸다가_다시_시도한다() throws Exception {
        int[] count = {0};
        McpClient client = (tool, args) -> {
            count[0]++;
            if (count[0] == 1) throw new RateLimitedException(Duration.ofSeconds(60));
            return (int) args.get("page") == 1 ? widget("1") : EMPTY;
        };
        List<CollectedListing> items = fetch(new MyRealTripPageReader(client, props(Map.of("ticket", "TICKET")), fakeSleeper, CLOCK));

        assertThat(items).hasSize(1);
        assertThat(slept).contains(Duration.ofSeconds(61));
    }

    @Test
    void 호출_제한이_계속되면_포기하고_실패한다() {
        McpClient client = (tool, args) -> { throw new RateLimitedException(Duration.ofSeconds(60)); };

        assertThatThrownBy(() -> fetch(new MyRealTripPageReader(client, props(Map.of("ticket", "TICKET")), fakeSleeper, CLOCK)))
                .isInstanceOf(RateLimitedException.class);
    }

    @Test
    void 다시_시작하면_읽던_검색의_1쪽부터_이어서_읽는다() throws Exception {
        List<String> calls = new ArrayList<>();
        McpClient client = (tool, args) -> {
            calls.add(args.get("category") + ":" + args.get("page"));
            int page = (int) args.get("page");
            return page == 1 ? widget("1", "2") : page == 2 ? widget("3") : EMPTY;
        };
        MyRealTripProperties props = props(Map.of("ticket", "TICKET", "activity", "ACTIVITY"));

        // ticket 1쪽까지 읽고 위치를 저장한 뒤 멈춘다
        MyRealTripPageReader first = new MyRealTripPageReader(client, props, fakeSleeper, CLOCK);
        first.open(new ExecutionContext());
        first.read();
        ExecutionContext saved = new ExecutionContext();
        first.update(saved);

        // 새로 만든 리더는 끝난 검색은 건너뛰고, 읽던 검색(ticket)은 1쪽부터 다시 읽는다
        calls.clear();
        MyRealTripPageReader resumed = new MyRealTripPageReader(client, props, fakeSleeper, CLOCK);
        resumed.open(saved);
        while (resumed.read() != null) { }

        assertThat(calls).containsExactly("ticket:1", "ticket:2", "ticket:3", "activity:1", "activity:2", "activity:3");
    }

    @Test
    void 링크를_못_읽은_항목은_버리지_않고_넘겨서_저장_단계에서_건너뛴_수로_잡히게() throws Exception {
        String broken = "{\"widget\":{\"type\":\"ListView\",\"children\":[{\"type\":\"ListViewItem\",\"children\":"
                + "[{\"type\":\"Text\",\"value\":\"링크 없는 상품\"}]}]}}";
        McpClient client = (tool, args) -> (int) args.get("page") == 1 ? broken : EMPTY;

        List<CollectedListing> items = fetch(new MyRealTripPageReader(client, props(Map.of("ticket", "TICKET")), fakeSleeper, CLOCK));

        assertThat(items).hasSize(1);
        assertThat(items.getFirst().isValid()).isFalse();
    }

    @Test
    void MCP_응답에서_도구_결과_텍스트를_꺼낸다() {
        String json = "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"content\":[{\"type\":\"text\",\"text\":\"hello\"}]}}";
        String sse = "event: message\ndata: " + json + "\n\n";

        assertThat(HttpMcpClient.extractText("t", json)).isEqualTo("hello");
        assertThat(HttpMcpClient.extractText("t", sse)).isEqualTo("hello");
    }

    @Test
    void MCP_오류_응답을_구분한다() {
        assertThatThrownBy(() -> HttpMcpClient.extractText("t",
                "{\"error\":\"Rate limit exceeded\",\"code\":\"RATE_LIMITED\",\"retryAfter\":60}"))
                .isInstanceOf(RateLimitedException.class)
                .satisfies(e -> assertThat(((RateLimitedException) e).retryAfter()).isEqualTo(Duration.ofSeconds(60)));

        assertThatThrownBy(() -> HttpMcpClient.extractText("t",
                "{\"result\":{\"isError\":true,\"content\":[{\"type\":\"text\",\"text\":\"No CALENDAR\"}]}}"))
                .isInstanceOf(McpException.class).isNotInstanceOf(RateLimitedException.class)
                .hasMessageContaining("No CALENDAR");

        assertThatThrownBy(() -> HttpMcpClient.extractText("t",
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"error\":{\"code\":-32602,\"message\":\"Invalid params\"}}"))
                .hasMessageContaining("Invalid params");
    }

    // --- helpers ---

    /** 끝까지 읽어서 합친다. 같은 상품은 먼저 나온 것만 (저장 단계가 하는 일과 같다). */
    private static List<CollectedListing> fetch(MyRealTripPageReader reader) throws Exception {
        reader.open(new ExecutionContext());
        Map<String, CollectedListing> byId = new LinkedHashMap<>();
        List<CollectedListing> unparsable = new ArrayList<>();
        for (List<CollectedListing> page = reader.read(); page != null; page = reader.read()) {
            for (CollectedListing item : page) {
                if (item.externalId() == null) {
                    unparsable.add(item);
                } else {
                    byId.putIfAbsent(item.externalId(), item);
                }
            }
        }
        List<CollectedListing> all = new ArrayList<>(byId.values());
        all.addAll(unparsable);
        return all;
    }

    private static final String EMPTY = "{\"success\":true,\"pagination\":{\"totalCount\":0},\"products\":[]}";

    private static String widget(String... ids) {
        StringBuilder children = new StringBuilder();
        for (String id : ids) {
            if (!children.isEmpty()) children.append(',');
            children.append("""
                    {"type":"ListViewItem","children":[
                      {"type":"Image","src":"https://img/%1$s.jpg"},
                      {"type":"Text","value":"상품 %1$s","weight":"bold"},
                      {"type":"Text","value":"⭐ 4.5 (10)"},
                      {"type":"Text","value":"12,000원~"},
                      {"type":"Button","label":"예약하기","onClickAction":{"url":"https://experiences.myrealtrip.com/products/%1$s"}}
                    ]}""".formatted(id));
        }
        return "{\"widget\":{\"type\":\"ListView\",\"children\":[" + children + "]}}";
    }

    private static MyRealTripProperties props(Map<String, String> categories) {
        return props(categories, 20, List.of());
    }

    private static MyRealTripProperties props(Map<String, String> categories, int resultCap, List<String> areas) {
        // 순서를 고정하기 위해 LinkedHashMap 으로 (ticket 먼저)
        Map<String, String> ordered = new LinkedHashMap<>();
        if (categories.containsKey("ticket")) ordered.put("ticket", categories.get("ticket"));
        categories.forEach(ordered::putIfAbsent);
        return new MyRealTripProperties("k", "http://unused", "부산", ordered,
                Duration.ofSeconds(13), Duration.ofSeconds(5), 20, 3, Duration.ofSeconds(120), resultCap, List.of("price_asc"), areas, "0 30 5 * * *");
    }

    private static String fixture(String name) {
        try (var in = MyRealTripPageReaderTest.class.getResourceAsStream("/myrealtrip/" + name)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
