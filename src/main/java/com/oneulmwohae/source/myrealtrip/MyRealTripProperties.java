package com.oneulmwohae.source.myrealtrip;

import java.time.Duration;
import java.util.Map;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 마이리얼트립 파트너 MCP 서버.
 * 확인된 제약 (2026-11): 검색 한 번에 최대 10개, 검색어 하나당 약 14페이지(137개)까지만 조회됨,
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
        int maxRateLimitRetries
) {
}
