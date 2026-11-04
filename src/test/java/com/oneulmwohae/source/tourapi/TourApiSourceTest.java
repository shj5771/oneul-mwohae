package com.oneulmwohae.source.tourapi;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.oneulmwohae.MutableClock;
import com.oneulmwohae.collect.CollectedListing;

class TourApiSourceTest {

    // 2026-11-04 09:00 KST
    private final MutableClock clock = new MutableClock(Instant.parse("2026-11-04T00:00:00Z"));

    @Test
    void 레포츠는_좌표_주소_이미지를_공통형식으로_바꾼다() {
        TourApiSource source = source(List.of(28), false, op -> fixture("leisure.json"));

        List<CollectedListing> items = source.fetch();

        CollectedListing sup = items.stream().filter(i -> i.title().equals("광안리 SUP Zone")).findFirst().orElseThrow();
        assertThat(sup.externalId()).isEqualTo("2708019");
        assertThat(sup.category()).isEqualTo("LEISURE");
        assertThat(sup.latitude()).isEqualTo(35.1477386656);   // mapy
        assertThat(sup.longitude()).isEqualTo(129.1146732910); // mapx
        assertThat(sup.address()).isEqualTo("부산광역시 수영구 남천동");
        assertThat(sup.imageUrl()).isNull();                   // firstimage 가 빈 문자열
        assertThat(sup.price()).isNull();
        assertThat(sup.url()).startsWith("https://map.kakao.com/link/map/");
        assertThat(items).allMatch(CollectedListing::isValid);
    }

    @Test
    void 끝난_축제는_빼고_마감일은_종료일_다음날_0시_KST로() {
        TourApiSource source = source(List.of(), true, op -> fixture("festival.json"));

        List<CollectedListing> items = source.fetch();

        assertThat(items).extracting(CollectedListing::title)
                .containsExactlyInAnyOrder("게임문화축제", "광안리 M(Marvelous) 드론 라이트쇼", "부산불꽃축제")
                .doesNotContain("부산바다축제"); // 8/13 종료
        CollectedListing game = items.stream().filter(i -> i.title().equals("게임문화축제")).findFirst().orElseThrow();
        // 11/22 종료 → 11/23 00:00 KST = 11/22 15:00 UTC
        assertThat(game.saleEndsAt()).isEqualTo(Instant.parse("2026-11-22T15:00:00Z"));
        assertThat(game.category()).isEqualTo("FESTIVAL");
    }

    @Test
    void 축제는_오늘_날짜로_조회한다() {
        List<Map<String, String>> calls = new ArrayList<>();
        TourApiClient client = (op, params) -> {
            calls.add(params);
            return fixture("festival.json");
        };
        new TourApiSource(client, props(List.of(), true), clock).fetch();

        assertThat(calls.getFirst()).containsEntry("eventStartDate", "20261104").containsEntry("lDongRegnCd", "26");
    }

    @Test
    void totalCount_만큼_페이지를_넘겨서_가져온다() {
        List<String> pagesRequested = new ArrayList<>();
        TourApiClient client = (op, params) -> {
            String page = params.get("pageNo");
            pagesRequested.add(page);
            return switch (page) {
                case "1" -> page(5, "1", "2");
                case "2" -> page(5, "3", "4");
                default -> page(5, "5");
            };
        };
        List<CollectedListing> items = new TourApiSource(client, props(List.of(28), false), clock).fetch();

        assertThat(pagesRequested).containsExactly("1", "2", "3");
        assertThat(items).extracting(CollectedListing::externalId).containsExactly("1", "2", "3", "4", "5");
    }

    @Test
    void 결과가_0건이면_items가_빈_문자열로_와도_빈_목록() {
        String empty = """
                {"response":{"header":{"resultCode":"0000","resultMsg":"OK"},
                 "body":{"items":"","numOfRows":100,"pageNo":1,"totalCount":0}}}
                """;
        assertThat(TourApiPage.parse("op", empty).items()).isEmpty();
    }

    @Test
    void 결과가_1건이면_item이_객체로_와도_읽는다() {
        String single = """
                {"response":{"header":{"resultCode":"0000","resultMsg":"OK"},
                 "body":{"items":{"item":{"contentid":"9","title":"한 건"}},"totalCount":1}}}
                """;
        assertThat(TourApiPage.parse("op", single).items()).hasSize(1);
    }

    @Test
    void 키_오류처럼_XML로_오는_응답은_실패로_처리한다() {
        String xml = "<OpenAPI_ServiceResponse><cmmMsgHeader><errMsg>SERVICE ERROR</errMsg>"
                + "<returnAuthMsg>SERVICE_KEY_IS_NOT_REGISTERED_ERROR</returnAuthMsg></cmmMsgHeader></OpenAPI_ServiceResponse>";

        assertThatThrownBy(() -> TourApiPage.parse("areaBasedList2", xml))
                .isInstanceOf(TourApiException.class)
                .hasMessageContaining("SERVICE_KEY_IS_NOT_REGISTERED_ERROR");
    }

    @Test
    void 오류_코드가_오면_실패로_처리한다() {
        String error = """
                {"response":{"header":{"resultCode":"22","resultMsg":"LIMITED_NUMBER_OF_SERVICE_REQUESTS_EXCEEDS_ERROR"}}}
                """;
        assertThatThrownBy(() -> TourApiPage.parse("op", error))
                .hasMessageContaining("22").hasMessageContaining("EXCEEDS");
    }

    @Test
    void totalCount가_이상해도_페이지_상한에서_멈춘다() {
        TourApiClient client = (op, params) -> page(1_000_000, params.get("pageNo"));

        assertThatThrownBy(() -> new TourApiSource(client, props(List.of(28), false), clock).fetch())
                .hasMessageContaining("상한");
    }

    @Test
    void 네트워크_오류_메시지에_서비스키가_새지_않는다() {
        String secretKey = "SECRET-KEY-123";
        TourApiProperties props = new TourApiProperties(secretKey, "http://127.0.0.1:1/B551011/KorService2",
                "26", List.of(28), false, List.of(), 100, Duration.ofSeconds(2));

        assertThatThrownBy(() -> new HttpTourApiClient(props).get("areaBasedList2", Map.of()))
                .isInstanceOf(TourApiException.class)
                .satisfies(e -> assertThat(e.getMessage()).doesNotContain(secretKey).doesNotContain("serviceKey"));
    }

    // --- helpers ---

    private TourApiSource source(List<Integer> types, boolean festivals, java.util.function.Function<String, String> responder) {
        return new TourApiSource((op, params) -> responder.apply(op), props(types, festivals), clock);
    }

    private static TourApiProperties props(List<Integer> types, boolean festivals) {
        return new TourApiProperties("k", "http://unused", "26", types, festivals, List.of(), 100, Duration.ofSeconds(5));
    }

    private static String page(int total, String... ids) {
        StringBuilder items = new StringBuilder();
        for (String id : ids) {
            if (!items.isEmpty()) items.append(',');
            items.append("{\"contentid\":\"").append(id).append("\",\"title\":\"장소").append(id)
                    .append("\",\"mapx\":\"129.1\",\"mapy\":\"35.1\"}");
        }
        return "{\"response\":{\"header\":{\"resultCode\":\"0000\",\"resultMsg\":\"OK\"},"
                + "\"body\":{\"items\":{\"item\":[" + items + "]},\"totalCount\":" + total + "}}}";
    }

    private static String fixture(String name) {
        try (var in = TourApiSourceTest.class.getResourceAsStream("/tourapi/" + name)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
