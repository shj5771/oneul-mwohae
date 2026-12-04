package com.oneulmwohae.source.myrealtrip;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 마이리얼트립 파트너 MCP 서버.
 * 확인된 제약 (2026-11): 한 페이지에 최대 10개, 검색어+카테고리 조합 하나당 2페이지(20개)까지만 조회됨,
 * 짧은 시간에 5회쯤 호출하면 RATE_LIMITED(retryAfter 60초).
 */
@ConfigurationProperties(prefix = "oneulmwohae.myrealtrip")
public record MyRealTripProperties(
        String apiKey,
        String mcpUrl,
        /** 검색어. 예) 부산 */
        String query,
        /**
         * 마이리얼트립 카테고리 값 → 우리 카테고리. 검색어 하나로는 일부만 조회돼서 카테고리별로 나눠 검색한다.
         * 여기 없는 카테고리(여행용품, 스냅 등)는 수집하지 않는다.
         */
        Map<String, String> categories,
        /** 호출 사이 간격. 호출 제한(분당 약 5회)에 걸리지 않게 */
        Duration requestInterval,
        Duration timeout,
        int maxPagesPerSearch,
        int maxRateLimitRetries,
        /**
         * 호출 제한 응답의 retryAfter 를 이만큼까지만 기다린다. 더 길게 기다리라고 하면 그 실행은 실패로 끝내고 재시도 시각에 이어 간다.
         * 청크 하나의 최대 길이({@link #maxChunkDuration()})를 정해 두어야 '진행 기록이 끊긴 실행'을 죽은 것으로 판단할 수 있다.
         */
        Duration maxRetryAfter,
        /**
         * 검색 결과가 이 개수에 닿으면 잘린 것으로 보고, 같은 카테고리를 지역 검색어로 나눠 다시 검색한다.
         * 마이리얼트립은 20개에서 자른다.
         */
        int resultCap,
        /** 잘린 카테고리를 다시 검색할 정렬 순서. 정렬마다 앞쪽 20개가 달라서 합치면 더 많이 모인다 */
        List<String> sorts,
        /**
         * 잘린 카테고리를 나눠 검색할 지역. 검색할 때 기본 검색어를 앞에 붙인다(예: "부산 해운대").
         * 지역명만 단독으로 검색하면 비슷한 해외 상품까지 섞여 나온다 (2026-11-05 확인: 287개 중 부산 상품 18개).
         */
        List<String> areaQueries,
        /**
         * 수집(source-cron.MYREALTRIP) 뒤에 같은 날짜로 다시 실행해 보는 시각. 한국 시간 기준.
         * 수집이 실패했으면 이때 멈춘 곳부터 이어 가고, 성공했으면 아무 일도 없다.
         */
        String retryCron
) {
    public MyRealTripProperties {
        sorts = sorts == null ? List.of() : List.copyOf(sorts);
        areaQueries = areaQueries == null ? List.of() : List.copyOf(areaQueries);
        maxRetryAfter = maxRetryAfter == null ? Duration.ofSeconds(120) : maxRetryAfter;
    }

    /**
     * 청크(호출 한 번) 하나가 가장 오래 걸리는 시간. 이 동안은 배치의 진행 기록(last_updated)이 갱신되지 않는다.
     * 시도마다 호출 간격 + 연결·읽기 시간 제한, 시도 사이마다 호출 제한 대기.
     */
    public Duration maxChunkDuration() {
        Duration attempt = requestInterval.plus(timeout.multipliedBy(2));
        return attempt.multipliedBy(maxRateLimitRetries + 1L)
                .plus(maxRetryAfter.plusSeconds(1).multipliedBy(maxRateLimitRetries));
    }
}
