package com.oneulmwohae.matching;

import java.time.Duration;
import java.util.Set;

import org.springframework.boot.context.properties.ConfigurationProperties;

import com.oneulmwohae.listing.SourceType;

/**
 * 위치가 없는 상품에 장소를 붙이는 규칙.
 * 1등 후보 점수가 minScore 이상이고 2등과의 차이가 minMargin 이상일 때만 붙인다 —
 * 잘못된 위치를 붙이는 것(거리순 피드에 엉뚱한 곳이 나옴)이 위치가 없는 것보다 나쁘다.
 */
@ConfigurationProperties(prefix = "oneulmwohae.matching")
public record MatchingProperties(
        boolean enabled,
        String cron,
        Set<SourceType> sources,
        /** 여러 장소를 도는 투어처럼 한 장소로 볼 수 없는 카테고리는 넣지 않는다 */
        Set<String> categories,
        double minScore,
        double minMargin,
        Duration catalogMaxAge
) {
}
